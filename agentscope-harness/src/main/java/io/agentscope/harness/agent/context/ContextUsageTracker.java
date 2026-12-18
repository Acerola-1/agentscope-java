/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent.context;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.DataBlockDeltaEvent;
import io.agentscope.core.event.DataBlockEndEvent;
import io.agentscope.core.event.DataBlockStartEvent;
import io.agentscope.core.event.HintBlockEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ThinkingBlockStartEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.journal.RecordedModels;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.context.ContextUsageFingerprint.Digest256;
import io.agentscope.harness.agent.context.ContextUsageFingerprint.ModelRouteIdentity;
import io.agentscope.harness.agent.context.ContextUsageFingerprint.OutputDigestAccumulator;
import io.agentscope.harness.agent.middleware.HarnessRuntimeMiddleware;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/**
 * Tracks single-call {@link ChatUsage} samples per scoped session/thread in a bounded in-memory
 * LRU store with generation guards to prevent stale concurrent overwrites.
 */
final class ContextUsageTracker {

    static final int DEFAULT_MAX_ENTRIES = 64;
    static final String METHOD_USAGE_REPLAY = "usage-replay-v1";
    static final String METHOD_USAGE_INPUT = "usage-input-v1";

    private static final String OBSERVATION_STACK_ATTR =
            "agentscope.harness.usage_observation_stack";
    private static final String CALL_SCOPED_SAMPLE_ATTR =
            "agentscope.harness.call_scoped_usage_sample";

    private final int maxEntries;
    private final Map<SampleKey, Slot> cache;
    private final Object cacheLock = new Object();

    ContextUsageTracker() {
        this(DEFAULT_MAX_ENTRIES);
    }

    ContextUsageTracker(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.cache =
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<SampleKey, Slot> eldest) {
                        return size() > ContextUsageTracker.this.maxEntries;
                    }
                };
    }

    record SampleKey(String agentId, String userId, String sessionId, String threadId) {
        static SampleKey from(Agent agent, RuntimeContext rc) {
            if (rc == null) {
                return null;
            }
            String sessionId = blankToNull(rc.getSessionId());
            String threadId = blankToNull(rc.getThreadId());
            if (sessionId == null
                    && (threadId == null || RuntimeContext.PRIMARY_THREAD_ID.equals(threadId))) {
                return null;
            }
            String agentId = agent == null ? null : blankToNull(agent.getAgentId());
            String userId = blankToNull(rc.getUserId());
            return new SampleKey(agentId, userId, sessionId, threadId);
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }
    }

    record UsageSample(
            ModelRouteIdentity modelRoute,
            Digest256 conditionDigest,
            Digest256 inputPrefixDigest,
            int inputPrefixCount,
            Digest256 outputDigest,
            long inputTokens,
            long outputTokens) {}

    record PrepareTicket(
            SampleKey key,
            Slot slot,
            long expectedGeneration,
            UsageSample sample,
            CallObservation observation) {}

    record PreparedCallRecord(
            String callId,
            PrepareTicket ticket,
            ModelRouteIdentity modelRoute,
            Digest256 conditionDigest,
            Digest256 inputPrefixDigest,
            int inputPrefixCount) {}

    static final class Slot {
        long generation;
        UsageSample sample;
    }

    private static final class CallScopedSampleHolder {
        UsageSample sample;
        long generation;
    }

    /** Optional per-call probe for verifying zero prefix re-pricing and serialization counts. */
    interface EstimationProbe {
        default void onMessagePriced() {}

        default void onToolSchemaSerialized() {}

        default void onDigestBytesScanned(long bytes) {}

        default void onEstimateResult(String countingMethod) {}
    }

    HarnessRuntimeMiddleware observer(ContextTokenEstimator estimator) {
        return new HarnessRuntimeMiddleware() {
            @Override
            public int order() {
                return Integer.MAX_VALUE;
            }

            @Override
            public Set<ExtensionPoint> activePoints() {
                return EnumSet.of(ExtensionPoint.ON_MODEL_CALL);
            }

            @Override
            public Flux<AgentEvent> onModelCall(
                    Agent agent,
                    RuntimeContext ctx,
                    ModelCallInput input,
                    Function<ModelCallInput, Flux<AgentEvent>> next) {
                return Flux.defer(
                        () -> {
                            if (!DefaultApproximateTokenEstimator.isDefault(estimator)
                                    || ctx == null
                                    || ctx.get(ModelInvocation.class) != null) {
                                return next.apply(input);
                            }
                            Model initialModel = input.model();
                            Model initialResolvedModel =
                                    agent instanceof ReActAgent react
                                            ? resolveReActModel(react, ctx, initialModel)
                                            : initialModel;
                            SampleKey key = SampleKey.from(agent, ctx);
                            String assistantName = agent == null ? null : agent.getName();
                            CallObservation obs =
                                    new CallObservation(
                                            key, assistantName, initialModel, initialResolvedModel);
                            ObservationStack.push(ctx, obs);
                            return next.apply(input)
                                    .doOnNext(obs::onEvent)
                                    .doOnError(ignored -> obs.markTerminatedFailed())
                                    .doOnCancel(obs::markTerminatedFailed)
                                    .doOnComplete(
                                            () -> obs.tryCommit(ContextUsageTracker.this, ctx))
                                    .doFinally(ignored -> ObservationStack.remove(ctx, obs));
                        });
            }
        };
    }

    private static Model resolveReActModel(ReActAgent react, RuntimeContext ctx, Model fallback) {
        try {
            Model resolved = react.getModel(ctx);
            return resolved != null ? resolved : fallback;
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    PrepareTicket snapshotForPrepare(Agent agent, RuntimeContext rc) {
        CallObservation obs = ObservationStack.peek(rc);
        if (rc != null && rc.get(ModelInvocation.class) != null) {
            return new PrepareTicket(null, null, 0L, null, obs);
        }
        SampleKey key = SampleKey.from(agent, rc);
        if (key != null) {
            synchronized (cacheLock) {
                Slot slot = cache.get(key);
                if (slot == null) {
                    return new PrepareTicket(key, null, 0L, null, obs);
                }
                return new PrepareTicket(key, slot, slot.generation, slot.sample, obs);
            }
        }
        if (rc != null) {
            CallScopedSampleHolder holder =
                    rc.get(CALL_SCOPED_SAMPLE_ATTR, CallScopedSampleHolder.class);
            if (holder != null) {
                synchronized (holder) {
                    return new PrepareTicket(null, null, holder.generation, holder.sample, obs);
                }
            }
        }
        return new PrepareTicket(null, null, 0L, null, obs);
    }

    ModelRouteIdentity resolveModelIdentity(CallObservation obs, Model effectiveModel) {
        if (effectiveModel == null) {
            return null;
        }
        if (effectiveModel instanceof RecordedModels.ManagedModel) {
            if (obs != null
                    && !obs.isPoisoned()
                    && obs.initialModel() == effectiveModel
                    && obs.initialResolvedModel() != null
                    && Objects.equals(
                            effectiveModel.getModelName(),
                            obs.initialResolvedModel().getModelName())) {
                return new ModelRouteIdentity(obs.initialResolvedModel());
            }
            return null;
        }
        return new ModelRouteIdentity(effectiveModel);
    }

    void markPrepared(
            RuntimeContext rc, ModelRequestPreparer.Purpose purpose, PreparedCallRecord record) {
        CallObservation obs =
                record != null && record.ticket() != null
                        ? record.ticket().observation()
                        : ObservationStack.peek(rc);
        if (obs == null) {
            return;
        }
        if (purpose != ModelRequestPreparer.Purpose.REASONING
                || (rc != null && rc.get(ModelInvocation.class) != null)) {
            obs.poison();
            return;
        }
        obs.attachPrepared(record);
    }

    void markNonReasoningOrInvalidPrepare(RuntimeContext rc, PrepareTicket ticket) {
        CallObservation obs = ticket != null ? ticket.observation() : ObservationStack.peek(rc);
        if (obs != null) {
            obs.poison();
        }
    }

    void putSampleForTest(Agent agent, RuntimeContext rc, UsageSample sample) {
        SampleKey key = SampleKey.from(agent, rc);
        if (key != null) {
            synchronized (cacheLock) {
                Slot slot = cache.get(key);
                if (slot == null) {
                    slot = new Slot();
                    cache.put(key, slot);
                }
                slot.sample = sample;
                slot.generation++;
            }
        } else if (rc != null) {
            CallScopedSampleHolder holder = getOrCreateCallScopedHolder(rc);
            synchronized (holder) {
                holder.sample = sample;
                holder.generation++;
            }
        }
    }

    int cacheSize() {
        synchronized (cacheLock) {
            return cache.size();
        }
    }

    boolean containsKey(SampleKey key) {
        synchronized (cacheLock) {
            return cache.containsKey(key);
        }
    }

    static boolean isValidUsage(ChatUsage usage) {
        if (usage == null) {
            return false;
        }
        return usage.getInputTokens() > 0
                && usage.getOutputTokens() >= 0
                && usage.getCachedTokens() >= 0
                && usage.getCacheCreationTokens() >= 0
                && usage.getReasoningTokens() >= 0
                && usage.getToolUsePromptTokens() >= 0;
    }

    private void commitSample(RuntimeContext rc, PreparedCallRecord record, UsageSample sample) {
        PrepareTicket ticket = record.ticket();
        SampleKey key = ticket != null ? ticket.key() : null;
        if (key != null) {
            synchronized (cacheLock) {
                Slot current = cache.get(key);
                if (ticket.slot() == null) {
                    if (current != null) {
                        return;
                    }
                    Slot created = new Slot();
                    created.generation = 1L;
                    created.sample = sample;
                    cache.put(key, created);
                } else {
                    if (current != ticket.slot()
                            || current.generation != ticket.expectedGeneration()) {
                        return;
                    }
                    current.sample = sample;
                    current.generation++;
                }
            }
            return;
        }
        if (rc != null) {
            CallScopedSampleHolder holder = getOrCreateCallScopedHolder(rc);
            synchronized (holder) {
                long expected = ticket != null ? ticket.expectedGeneration() : 0L;
                if (holder.generation != expected) {
                    return;
                }
                holder.sample = sample;
                holder.generation++;
            }
        }
    }

    private static CallScopedSampleHolder getOrCreateCallScopedHolder(RuntimeContext rc) {
        CallScopedSampleHolder existing =
                rc.get(CALL_SCOPED_SAMPLE_ATTR, CallScopedSampleHolder.class);
        if (existing != null) {
            return existing;
        }
        CallScopedSampleHolder created = new CallScopedSampleHolder();
        rc.put(CALL_SCOPED_SAMPLE_ATTR, created);
        return created;
    }

    static final class CallObservation {
        private final SampleKey key;
        private final Model initialModel;
        private final Model initialResolvedModel;
        private final OutputDigestAccumulator outputAcc;

        private boolean poisoned;
        private boolean terminatedFailed;
        private int preparedCount;
        private PreparedCallRecord prepared;
        private String startedReplyId;
        private int startCount;
        private ModelCallEndEvent endEvent;
        private int endCount;

        CallObservation(
                SampleKey key,
                String assistantName,
                Model initialModel,
                Model initialResolvedModel) {
            this.key = key;
            this.initialModel = initialModel;
            this.initialResolvedModel = initialResolvedModel;
            this.outputAcc = new OutputDigestAccumulator(assistantName);
        }

        Model initialModel() {
            return initialModel;
        }

        Model initialResolvedModel() {
            return initialResolvedModel;
        }

        synchronized boolean isPoisoned() {
            return poisoned;
        }

        synchronized void poison() {
            preparedCount++;
            poisoned = true;
        }

        synchronized void attachPrepared(PreparedCallRecord record) {
            preparedCount++;
            if (preparedCount > 1 || record == null || record.callId() == null) {
                poisoned = true;
                return;
            }
            this.prepared = record;
        }

        synchronized void markTerminatedFailed() {
            terminatedFailed = true;
        }

        synchronized void onEvent(AgentEvent event) {
            if (poisoned || terminatedFailed || event == null) {
                return;
            }
            if (event instanceof ModelCallStartEvent start) {
                startCount++;
                if (prepared == null
                        || startCount > 1
                        || endCount > 0
                        || !Objects.equals(start.getReplyId(), prepared.callId())) {
                    poisoned = true;
                    return;
                }
                startedReplyId = start.getReplyId();
                return;
            }
            if (event instanceof ModelCallEndEvent end) {
                endCount++;
                if (prepared == null
                        || startedReplyId == null
                        || endCount > 1
                        || !Objects.equals(end.getReplyId(), prepared.callId())) {
                    poisoned = true;
                    return;
                }
                endEvent = end;
                return;
            }

            if (isContentEvent(event)) {
                if (prepared == null
                        || startedReplyId == null
                        || endCount > 0
                        || !Objects.equals(replyIdOf(event), prepared.callId())) {
                    poisoned = true;
                    outputAcc.invalidate();
                    return;
                }
                if (event instanceof TextBlockStartEvent) {
                    outputAcc.onTextStart();
                } else if (event instanceof TextBlockDeltaEvent delta) {
                    outputAcc.onTextDelta(delta.getDelta());
                } else if (event instanceof TextBlockEndEvent) {
                    outputAcc.onTextEnd();
                } else if (event instanceof ToolCallStartEvent tcStart) {
                    outputAcc.onToolStart(tcStart.getToolCallId(), tcStart.getToolCallName());
                } else if (event instanceof ToolCallDeltaEvent tcDelta) {
                    outputAcc.onToolDelta(
                            tcDelta.getToolCallId(), tcDelta.getToolCallName(), tcDelta.getDelta());
                } else if (event instanceof ToolCallEndEvent tcEnd) {
                    outputAcc.onToolEnd(tcEnd.getToolCallId(), tcEnd.getToolCallName());
                } else {
                    // Thinking, server-tool results, DataBlock, and HintBlock invalidate replay
                    // digest, but input usage can still calibrate via usage-input-v1.
                    outputAcc.invalidate();
                }
            }
        }

        void tryCommit(ContextUsageTracker tracker, RuntimeContext rc) {
            PreparedCallRecord recordCopy;
            ModelCallEndEvent endCopy;
            synchronized (this) {
                if (poisoned
                        || terminatedFailed
                        || prepared == null
                        || preparedCount != 1
                        || startCount != 1
                        || endCount != 1
                        || endEvent == null
                        || !Objects.equals(startedReplyId, prepared.callId())
                        || !Objects.equals(endEvent.getReplyId(), prepared.callId())) {
                    return;
                }
                recordCopy = prepared;
                endCopy = endEvent;
            }
            ChatUsage usage = endCopy.getUsage();
            if (!isValidUsage(usage)) {
                return;
            }
            if (recordCopy.modelRoute() == null
                    || recordCopy.conditionDigest() == null
                    || recordCopy.inputPrefixDigest() == null) {
                return;
            }
            Digest256 outputDigest = null;
            if (usage.getReasoningTokens() == 0 && usage.getOutputTokens() > 0) {
                synchronized (this) {
                    outputDigest = outputAcc.finishDigest();
                }
            }
            UsageSample sample =
                    new UsageSample(
                            recordCopy.modelRoute(),
                            recordCopy.conditionDigest(),
                            recordCopy.inputPrefixDigest(),
                            recordCopy.inputPrefixCount(),
                            outputDigest,
                            usage.getInputTokens(),
                            usage.getOutputTokens());
            tracker.commitSample(rc, recordCopy, sample);
        }

        private static boolean isContentEvent(AgentEvent event) {
            return event instanceof TextBlockStartEvent
                    || event instanceof TextBlockDeltaEvent
                    || event instanceof TextBlockEndEvent
                    || event instanceof ThinkingBlockStartEvent
                    || event instanceof ThinkingBlockDeltaEvent
                    || event instanceof ThinkingBlockEndEvent
                    || event instanceof ToolCallStartEvent
                    || event instanceof ToolCallDeltaEvent
                    || event instanceof ToolCallEndEvent
                    || event instanceof ToolResultStartEvent
                    || event instanceof ToolResultTextDeltaEvent
                    || event instanceof ToolResultDataDeltaEvent
                    || event instanceof ToolResultEndEvent
                    || event instanceof DataBlockStartEvent
                    || event instanceof DataBlockDeltaEvent
                    || event instanceof DataBlockEndEvent
                    || event instanceof HintBlockEvent;
        }

        private static String replyIdOf(AgentEvent event) {
            if (event instanceof TextBlockStartEvent e) return e.getReplyId();
            if (event instanceof TextBlockDeltaEvent e) return e.getReplyId();
            if (event instanceof TextBlockEndEvent e) return e.getReplyId();
            if (event instanceof ThinkingBlockStartEvent e) return e.getReplyId();
            if (event instanceof ThinkingBlockDeltaEvent e) return e.getReplyId();
            if (event instanceof ThinkingBlockEndEvent e) return e.getReplyId();
            if (event instanceof ToolCallStartEvent e) return e.getReplyId();
            if (event instanceof ToolCallDeltaEvent e) return e.getReplyId();
            if (event instanceof ToolCallEndEvent e) return e.getReplyId();
            if (event instanceof ToolResultStartEvent e) return e.getReplyId();
            if (event instanceof ToolResultTextDeltaEvent e) return e.getReplyId();
            if (event instanceof ToolResultDataDeltaEvent e) return e.getReplyId();
            if (event instanceof ToolResultEndEvent e) return e.getReplyId();
            if (event instanceof DataBlockStartEvent e) return e.getReplyId();
            if (event instanceof DataBlockDeltaEvent e) return e.getReplyId();
            if (event instanceof DataBlockEndEvent e) return e.getReplyId();
            if (event instanceof HintBlockEvent e) return e.getReplyId();
            return null;
        }
    }

    private static final class ObservationStack {
        private static final Object LOCK = new Object();

        private ObservationStack() {}

        static void push(RuntimeContext rc, CallObservation obs) {
            if (rc == null) {
                return;
            }
            synchronized (LOCK) {
                Deque<CallObservation> stack = rc.get(OBSERVATION_STACK_ATTR, Deque.class);
                if (stack == null) {
                    stack = new ConcurrentLinkedDeque<>();
                    rc.put(OBSERVATION_STACK_ATTR, stack);
                }
                stack.push(obs);
            }
        }

        static CallObservation peek(RuntimeContext rc) {
            if (rc == null) {
                return null;
            }
            Deque<CallObservation> stack = rc.get(OBSERVATION_STACK_ATTR, Deque.class);
            return stack == null ? null : stack.peek();
        }

        static void remove(RuntimeContext rc, CallObservation obs) {
            if (rc == null) {
                return;
            }
            synchronized (LOCK) {
                Deque<CallObservation> stack = rc.get(OBSERVATION_STACK_ATTR, Deque.class);
                if (stack != null) {
                    stack.remove(obs);
                    if (stack.isEmpty()) {
                        rc.put(OBSERVATION_STACK_ATTR, null);
                    }
                }
            }
        }
    }
}
