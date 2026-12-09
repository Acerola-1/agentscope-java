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
package io.agentscope.durable.saa.chatclient;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.RunChange;
import io.agentscope.durable.DurableTypes.RunStatus;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.StepChange;
import io.agentscope.durable.DurableTypes.StepPhase;
import io.agentscope.durable.DurableTypes.StepStatus;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.saa.chatclient.ChatClientCheckpoint.PendingToolCall;
import io.agentscope.durable.saa.common.DurableToolRouter;
import io.agentscope.durable.saa.common.LocalToolRecovery;
import io.agentscope.durable.saa.common.SpringAiMessageEvents;
import io.agentscope.durable.saa.common.SpringAiMessages;
import io.agentscope.durable.saa.common.SpringAiToolEvents;
import io.agentscope.durable.saa.common.SpringAiToolResults;
import io.agentscope.durable.saa.common.ThinkingPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

/**
 * Per-invocation execution coordinator owning checkpoints, Run/Step transitions, tool dispatch,
 * HITL interactions, and crash recovery.
 */
final class DurableTurnExecution {
    private final HarnessContext context;
    private final DurableToolRouter router;
    private final ThinkingPolicy thinkingPolicy;
    private final ThreadKey thread;
    private final String turnId;
    private final List<SpringAiMessages.StoredMessage> messages;
    private final Map<String, ChatClientCheckpoint.MessageVersion> messageVersions;
    private final Set<String> appliedSignalIds;
    private final List<PendingToolCall> pendingToolCalls;
    private final Map<String, ToolCallback> callbackMap = new LinkedHashMap<>();
    private final AtomicLong commitSeq = new AtomicLong();
    private final AtomicLong eventSeq = new AtomicLong();
    private final AtomicLong stepSeq = new AtomicLong();
    private final AtomicReference<ChatResponse> lastModelResponse = new AtomicReference<>();

    private Map<String, Object> toolContext = Map.of();
    private String runId;
    private boolean runOpen;
    private int settledMessageCount;
    private int iteration;
    private String appliedInputMessageId;
    private String activeStepId;
    private StepPhase activeStepPhase;
    private String activeMessageId;
    private long activeAttempt;
    private long activeRevision;

    DurableTurnExecution(
            HarnessContext context,
            DurableToolRouter router,
            ThinkingPolicy thinkingPolicy,
            ChatClientCheckpoint checkpoint) {
        this.context = Objects.requireNonNull(context, "context");
        this.router = Objects.requireNonNull(router, "router");
        this.thinkingPolicy = Objects.requireNonNull(thinkingPolicy, "thinkingPolicy");
        this.thread = context.lease().thread();
        this.turnId = context.lease().turnId();
        this.messages = new ArrayList<>(checkpoint.messages());
        var existingState = checkpoint.turnState();
        if (existingState != null && turnId.equals(existingState.turnId())) {
            this.settledMessageCount = existingState.settledMessageCount();
            this.iteration = existingState.iteration();
            this.appliedInputMessageId = existingState.appliedInputMessageId();
            this.appliedSignalIds = new LinkedHashSet<>(existingState.appliedSignalIds());
            this.messageVersions = new LinkedHashMap<>(existingState.messageVersions());
            this.pendingToolCalls = new ArrayList<>(existingState.pendingToolCalls());
        } else {
            this.settledMessageCount = checkpoint.messages().size();
            this.iteration = 0;
            this.appliedInputMessageId = null;
            this.appliedSignalIds = new LinkedHashSet<>();
            this.messageVersions = new LinkedHashMap<>();
            this.pendingToolCalls = new ArrayList<>();
        }
    }

    HarnessContext context() {
        return context;
    }

    DurableToolRouter router() {
        return router;
    }

    ThinkingPolicy thinkingPolicy() {
        return thinkingPolicy;
    }

    String turnId() {
        return turnId;
    }

    String runId() {
        return runId;
    }

    boolean isRunOpen() {
        return runOpen;
    }

    void bindRunId(String runId) {
        this.runId = DurableJson.text(runId, "runId");
    }

    void setCallbacks(Collection<ToolCallback> callbacks) {
        callbackMap.clear();
        for (ToolCallback cb : callbacks) {
            if (cb != null && cb.getToolDefinition() != null) {
                callbackMap.put(cb.getToolDefinition().name(), cb);
            }
        }
    }

    void setToolContext(Map<String, Object> toolContext) {
        this.toolContext = toolContext == null ? Map.of() : Map.copyOf(toolContext);
    }

    int iteration() {
        return iteration;
    }

    String activeStepId() {
        return activeStepId;
    }

    String activeMessageId() {
        return activeMessageId;
    }

    long activeAttempt() {
        return activeAttempt;
    }

    long activeRevision() {
        return activeRevision;
    }

    List<Message> decodedMessages() {
        return messages.stream().map(SpringAiMessages::decode).toList();
    }

    boolean hasPendingToolCalls() {
        return !pendingToolCalls.isEmpty();
    }

    boolean applyInitialInputIfNeeded(JsonNode input, String inputMessageId) {
        if (Objects.equals(appliedInputMessageId, inputMessageId)) {
            return false;
        }
        UserMessage userMessage = SpringAiMessages.fromDurableInput(input);
        messages.add(SpringAiMessages.encode(userMessage, inputMessageId));
        appliedInputMessageId = inputMessageId;
        return true;
    }

    List<String> consumeSteerAndInjectSignals() {
        var pending = context.pendingInputs();
        var consumed = new ArrayList<String>();
        for (var signal : pending.signals()) {
            String key = signal.key();
            if (!"input:steer".equals(key) && !"input:inject".equals(key)) {
                continue;
            }
            if (!appliedSignalIds.add(signal.id())) {
                consumed.add(signal.id());
                continue;
            }
            UserMessage extra = SpringAiMessages.fromDurableInput(signal.value());
            messages.add(SpringAiMessages.encode(extra, signal.messageId()));
            consumed.add(signal.id());
        }
        return consumed;
    }

    boolean hasPendingSteerOrInject() {
        for (var signal : context.pendingInputs().signals()) {
            String key = signal.key();
            if ("input:steer".equals(key) || "input:inject".equals(key)) {
                return true;
            }
        }
        return false;
    }

    void incrementIteration() {
        this.iteration++;
    }

    String prepareReasoningMessage() {
        String messageId = SpringAiMessageEvents.messageId(turnId, iteration);
        var prev = messageVersions.get(messageId);
        long attempt = prev == null ? 1 : Math.addExact(prev.attempt(), 1);
        long revision = 0;
        messageVersions.put(
                messageId, new ChatClientCheckpoint.MessageVersion(attempt, revision, null));
        this.activeMessageId = messageId;
        this.activeAttempt = attempt;
        this.activeRevision = revision;
        return messageId;
    }

    String openNextStepId(StepPhase phase) {
        long index = stepSeq.incrementAndGet();
        this.activeStepId =
                "step:" + DurableJson.hash(List.of(runId, context.lease().epoch(), index));
        this.activeStepPhase = phase;
        return this.activeStepId;
    }

    void clearActiveStep() {
        this.activeStepId = null;
        this.activeStepPhase = null;
    }

    String nextCommitId(String purpose) {
        long seq = commitSeq.incrementAndGet();
        return "commit:" + DurableJson.hash(List.of(turnId, context.lease().epoch(), purpose, seq));
    }

    String nextEventId(String suffix) {
        long seq = eventSeq.incrementAndGet();
        return "evt:" + DurableJson.hash(List.of(turnId, context.lease().epoch(), suffix, seq));
    }

    void recordModelResponse(ChatResponse response) {
        if (response != null) {
            lastModelResponse.set(response);
        }
    }

    void clearLastModelResponse() {
        lastModelResponse.set(null);
    }

    AssistantMessage extractLastAssistantMessage() {
        ChatResponse response = lastModelResponse.get();
        if (response == null || response.getResult() == null) {
            return AssistantMessage.builder().content("").build();
        }
        AssistantMessage output = response.getResult().getOutput();
        return output != null ? output : AssistantMessage.builder().content("").build();
    }

    void appendAssistantMessage(AssistantMessage assistant, String messageId) {
        messages.add(SpringAiMessages.encode(assistant, messageId));
    }

    ChatClientCheckpoint checkpoint(boolean settled) {
        ChatClientCheckpoint.TurnState state =
                settled
                        ? null
                        : new ChatClientCheckpoint.TurnState(
                                turnId,
                                settledMessageCount,
                                iteration,
                                appliedInputMessageId,
                                List.copyOf(appliedSignalIds),
                                Map.copyOf(messageVersions),
                                List.copyOf(pendingToolCalls));
        return new ChatClientCheckpoint(
                ChatClientCheckpoint.FORMAT,
                thread.session().sessionId(),
                thread.threadId(),
                thread.session().namespace(),
                List.copyOf(messages),
                state);
    }

    void commitRunStartAndInitialCheckpoint(List<String> consumedSignals) {
        if (runId == null) {
            runId = context.plannedRunId();
        }
        prepareReasoningMessage();
        String stepId = openNextStepId(StepPhase.REASONING);
        var runChange = new RunChange(runId, RunStatus.RUNNING, null, null, true);
        var stepChange =
                new StepChange(runId, stepId, StepStatus.RUNNING, StepPhase.REASONING, null, null);
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId("start"),
                                rev,
                                checkpoint(false).toJson(),
                                List.of(),
                                List.of(),
                                consumedSignals,
                                List.of(),
                                TurnStatus.RUNNING,
                                null,
                                null,
                                null,
                                null,
                                runChange,
                                List.of(stepChange)),
                true);
        runOpen = true;
    }

    /**
     * Persists the model's tool-call response atomically before any tool runs, then either yields
     * into {@code WAITING} for HITL/Hands tools or executes local tools sequentially.
     */
    boolean handleModelToolCalls(AssistantMessage assistant) {
        String messageId =
                activeMessageId != null
                        ? activeMessageId
                        : SpringAiMessageEvents.messageId(turnId, iteration);
        appendAssistantMessage(assistant, messageId);

        pendingToolCalls.clear();
        var events = new ArrayList<EventInput>();
        events.add(
                SpringAiMessageEvents.messageCompleted(
                        nextEventId("completed"),
                        runId,
                        activeStepId,
                        messageId,
                        Math.max(1, activeAttempt),
                        activeRevision,
                        assistant,
                        thinkingPolicy.save()));

        var externalDispatches = new ArrayList<DurableTypes.ToolCall>();
        String firstInteractionId = null;
        boolean hasExternalPending = false;
        RunStepRef origin = new RunStepRef(runId, activeStepId);

        for (var tc : assistant.getToolCalls()) {
            ToolCallback cb = callbackMap.get(tc.name());
            JsonNode args = DurableToolRouter.parseArguments(tc.arguments());
            boolean returnDirect =
                    cb != null
                            && cb.getToolMetadata() != null
                            && cb.getToolMetadata().returnDirect();
            boolean external = router.isExternal(tc.name());
            boolean needsApproval = router.requiresConfirmation(tc, cb);

            String routeKind =
                    external ? PendingToolCall.ROUTE_EXTERNAL_HANDS : PendingToolCall.ROUTE_LOCAL;
            String executor = external ? router.executor(tc.name()) : null;
            var binding = external ? router.binding(tc.name()) : null;
            String bindingDigest = binding == null ? null : binding.digest();
            String replayPolicy = external ? null : router.replayPolicy(tc.name()).name();
            String interactionId =
                    needsApproval ? "int:" + DurableJson.hash(List.of(turnId, tc.id())) : null;
            String initialState =
                    needsApproval
                            ? PendingToolCall.STATE_AWAITING_APPROVAL
                            : (external
                                    ? PendingToolCall.STATE_EXTERNAL_PENDING
                                    : PendingToolCall.STATE_LOCAL_PENDING);

            var ptc =
                    new PendingToolCall(
                            tc.id(),
                            tc.name(),
                            args,
                            routeKind,
                            executor,
                            bindingDigest,
                            interactionId,
                            replayPolicy,
                            initialState,
                            null,
                            null,
                            returnDirect);
            pendingToolCalls.add(ptc);

            events.add(
                    SpringAiToolEvents.toolRequested(
                            nextEventId("tool-req"),
                            runId,
                            activeStepId,
                            tc.id(),
                            tc.name(),
                            args,
                            messageId));
            if (needsApproval) {
                if (firstInteractionId == null) {
                    firstInteractionId = interactionId;
                }
                events.add(
                        SpringAiToolEvents.toolWaiting(
                                nextEventId("tool-wait"),
                                runId,
                                activeStepId,
                                tc.id(),
                                "confirmation"));
                events.add(
                        SpringAiToolEvents.interactionRequested(
                                nextEventId("int-req"),
                                runId,
                                activeStepId,
                                interactionId,
                                turnId,
                                tc.name(),
                                args));
            } else if (external) {
                hasExternalPending = true;
                externalDispatches.add(router.toDurableToolCall(tc, origin));
            }
        }

        var steps = new ArrayList<StepChange>();
        if (activeStepId != null) {
            steps.add(
                    new StepChange(
                            runId,
                            activeStepId,
                            StepStatus.COMPLETED,
                            StepPhase.REASONING,
                            null,
                            null));
        }
        clearActiveStep();

        if (firstInteractionId != null || hasExternalPending) {
            WaitCondition wait =
                    firstInteractionId != null
                            ? new WaitCondition("interaction:" + firstInteractionId, 0)
                            : null;
            String reason =
                    firstInteractionId != null
                            ? "awaiting_confirmation"
                            : "awaiting_external_tools";
            var runChange = new RunChange(runId, RunStatus.STOPPED, "waiting", reason);
            commitRefreshingRevision(
                    rev ->
                            new Commit(
                                    nextCommitId("wait-tools"),
                                    rev,
                                    checkpoint(false).toJson(),
                                    externalDispatches,
                                    List.of(),
                                    List.of(),
                                    events,
                                    TurnStatus.WAITING,
                                    wait,
                                    null,
                                    null,
                                    null,
                                    runChange,
                                    steps),
                    true);
            runOpen = false;
            throw new DurableYieldException(
                    firstInteractionId != null
                            ? DurableYieldException.Reason.WAITING_APPROVAL
                            : DurableYieldException.Reason.WAITING_HANDS,
                    reason);
        }

        // All calls are immediately executable locally: transition atomically into ACTING step.
        String actingStep = openNextStepId(StepPhase.ACTING);
        steps.add(
                new StepChange(
                        runId, actingStep, StepStatus.RUNNING, StepPhase.ACTING, null, null));
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId("enter-acting"),
                                rev,
                                checkpoint(false).toJson(),
                                List.of(),
                                List.of(),
                                List.of(),
                                events,
                                TurnStatus.RUNNING,
                                null,
                                null,
                                null,
                                null,
                                null,
                                steps),
                true);

        return finishPendingLocalToolsAndPrepareNextStep(List.of(), List.of(), List.of());
    }

    /**
     * Reconciles any HITL approvals, Hands external tools, and interrupted local tools on wakeup.
     *
     * @return {@code true} if execution parked or yielded before calling the model; {@code false} if
     *     all tools are now complete and caller should proceed into the next LLM reasoning round.
     */
    boolean resumePendingToolsIfNeeded() {
        var frame = context.frame();
        var execByCallId = new LinkedHashMap<String, ToolExecution>();
        for (ToolExecution exec : frame.tools()) {
            execByCallId.put(exec.request().call().callId(), exec);
        }

        var events = new ArrayList<EventInput>();
        var consumedSignals = new ArrayList<String>();
        var externalDispatches = new ArrayList<DurableTypes.ToolCall>();
        var appliedResults = new ArrayList<AppliedResult>();

        String firstUnresolvedInteraction = null;
        boolean stillWaitingApproval = false;
        boolean stillWaitingExternal = false;
        boolean stateChanged = false;

        // 1. HITL confirmations
        for (int i = 0; i < pendingToolCalls.size(); i++) {
            PendingToolCall ptc = pendingToolCalls.get(i);
            if (!PendingToolCall.STATE_AWAITING_APPROVAL.equals(ptc.state())) {
                continue;
            }
            Signal sig = findSignalByKey(frame.signals(), "interaction:" + ptc.interactionId());
            if (sig == null) {
                stillWaitingApproval = true;
                if (firstUnresolvedInteraction == null) {
                    firstUnresolvedInteraction = ptc.interactionId();
                }
                continue;
            }
            if (!sig.value().isBoolean()) {
                throw new DurableException(
                        DurableException.Code.INVALID, "Confirmation response must be a boolean");
            }
            boolean approved = sig.value().asBoolean();
            stateChanged = true;
            if (appliedSignalIds.add(sig.id())) {
                consumedSignals.add(sig.id());
            } else {
                consumedSignals.add(sig.id());
            }
            // Note: runId/stepId attached dynamically right when committing below.
            events.add(
                    SpringAiToolEvents.interactionResolved(
                            nextEventId("int-res"),
                            null,
                            null,
                            ptc.interactionId(),
                            turnId,
                            "resolved",
                            ptc.name(),
                            ptc.arguments()));
            if (approved) {
                if (PendingToolCall.ROUTE_EXTERNAL_HANDS.equals(ptc.routeKind())) {
                    pendingToolCalls.set(i, ptc.withState(PendingToolCall.STATE_EXTERNAL_PENDING));
                    externalDispatches.add(router.toDurableToolCall(toSpringToolCall(ptc), null));
                    stillWaitingExternal = true;
                } else {
                    pendingToolCalls.set(i, ptc.withState(PendingToolCall.STATE_LOCAL_PENDING));
                }
            } else {
                var denied =
                        SpringAiToolResults.deniedResponse(
                                ptc.callId(), ptc.name(), "Tool execution denied by user");
                pendingToolCalls.set(i, ptc.withCompleted("DENIED", denied.responseData()));
                events.add(
                        SpringAiToolEvents.toolOutcome(
                                nextEventId("tool-denied"),
                                null,
                                null,
                                ptc.callId(),
                                "DENIED",
                                SpringAiToolResults.toPublicContent(denied.responseData()),
                                true,
                                null));
            }
        }

        // 2. External Hands tools
        for (int i = 0; i < pendingToolCalls.size(); i++) {
            PendingToolCall ptc = pendingToolCalls.get(i);
            if (!PendingToolCall.STATE_EXTERNAL_PENDING.equals(ptc.state())) {
                continue;
            }
            ToolExecution exec = execByCallId.get(ptc.callId());
            if (exec == null || !exec.result().state().terminal()) {
                stillWaitingExternal = true;
                continue;
            }
            var response =
                    SpringAiToolResults.toToolResponse(ptc.callId(), ptc.name(), exec.result());
            pendingToolCalls.set(
                    i, ptc.withCompleted(exec.result().state().name(), response.responseData()));
            stateChanged = true;
            if (!exec.applied()) {
                appliedResults.add(new AppliedResult(exec.request().executionId(), null));
            }
        }

        // 3. Interrupted local tools (LOCAL_DISPATCHED)
        var uncertainNeverIndices = new ArrayList<Integer>();
        var uncertainCallIds = new LinkedHashSet<String>();
        var uncertainNames = new LinkedHashMap<String, String>();
        for (int i = 0; i < pendingToolCalls.size(); i++) {
            PendingToolCall ptc = pendingToolCalls.get(i);
            if (!PendingToolCall.STATE_LOCAL_DISPATCHED.equals(ptc.state())) {
                continue;
            }
            if (LocalToolRecovery.Replay.SAFE.name().equals(ptc.replayPolicy())) {
                pendingToolCalls.set(i, ptc.withState(PendingToolCall.STATE_LOCAL_PENDING));
                stateChanged = true;
            } else {
                uncertainNeverIndices.add(i);
                uncertainCallIds.add(ptc.callId());
                uncertainNames.put(ptc.callId(), ptc.name());
            }
        }

        if (!uncertainNeverIndices.isEmpty()) {
            var matched =
                    findValidReconciliation(frame.signals(), uncertainCallIds, uncertainNames);
            if (matched == null) {
                var sortedIds = uncertainCallIds.stream().sorted().toList();
                var wait =
                        new WaitCondition(WaitCondition.NATIVE_TOOL_RECONCILIATION, 0, sortedIds);
                if (!wait.equals(frame.turn().waiting()) || stateChanged) {
                    for (int idx : uncertainNeverIndices) {
                        PendingToolCall ptc = pendingToolCalls.get(idx);
                        events.add(
                                SpringAiToolEvents.toolUnknown(
                                        nextEventId("tool-unknown"),
                                        null,
                                        null,
                                        ptc.callId(),
                                        "interrupted_local_tool"));
                    }
                    commitRecoveryParked(
                            events,
                            externalDispatches,
                            appliedResults,
                            consumedSignals,
                            wait,
                            "awaiting_native_reconciliation");
                }
                return true;
            }
            appliedSignalIds.add(matched.signal().id());
            consumedSignals.add(matched.signal().id());
            var outcomeByCall = new LinkedHashMap<String, LocalToolRecovery.Outcome>();
            for (var outcome : matched.reconciliation().outcomes()) {
                outcomeByCall.put(outcome.callId(), outcome);
            }
            for (int idx : uncertainNeverIndices) {
                PendingToolCall ptc = pendingToolCalls.get(idx);
                var outcome = outcomeByCall.get(ptc.callId());
                pendingToolCalls.set(
                        idx, ptc.withCompleted(outcome.status(), outcome.responseData()));
                events.add(
                        SpringAiToolEvents.toolOutcome(
                                nextEventId("tool-reconciled"),
                                null,
                                null,
                                ptc.callId(),
                                outcome.status(),
                                SpringAiToolResults.toPublicContent(outcome.responseData()),
                                true,
                                null));
            }
            stateChanged = true;
        }

        // If still waiting for HITL or Hands, flush any partial progress & stay WAITING.
        if (stillWaitingApproval || stillWaitingExternal) {
            WaitCondition wait =
                    firstUnresolvedInteraction != null
                            ? new WaitCondition("interaction:" + firstUnresolvedInteraction, 0)
                            : null;
            if (stateChanged || !Objects.equals(wait, frame.turn().waiting())) {
                commitRecoveryParked(
                        events,
                        externalDispatches,
                        appliedResults,
                        consumedSignals,
                        wait,
                        firstUnresolvedInteraction != null
                                ? "awaiting_confirmation"
                                : "awaiting_external_tools");
            }
            return true;
        }

        // All HITL/Hands/reconciled items resolved; execute remaining LOCAL_PENDING & advance step.
        try {
            finishPendingLocalToolsAndPrepareNextStep(events, appliedResults, consumedSignals);
            return false;
        } catch (RuntimeException ex) {
            if (DurableYieldException.find(ex) != null) {
                return true;
            }
            throw ex;
        }
    }

    private void commitRecoveryParked(
            List<EventInput> rawEvents,
            List<DurableTypes.ToolCall> rawDispatches,
            List<AppliedResult> rawAppliedResults,
            List<String> consumedSignals,
            WaitCondition wait,
            String reason) {
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId("park-recovery"),
                                rev,
                                checkpoint(false).toJson(),
                                rawDispatches,
                                rawAppliedResults,
                                consumedSignals,
                                anchorEvents(rawEvents, null, null, false),
                                TurnStatus.WAITING,
                                wait,
                                null,
                                null,
                                null,
                                null,
                                List.of()),
                true);
    }

    private boolean finishPendingLocalToolsAndPrepareNextStep(
            List<EventInput> carryEvents,
            List<AppliedResult> carryApplied,
            List<String> carrySignals) {
        var events = new ArrayList<EventInput>(carryEvents);
        var applied = new ArrayList<AppliedResult>(carryApplied);
        var signals = new ArrayList<String>(carrySignals);

        for (int i = 0; i < pendingToolCalls.size(); i++) {
            PendingToolCall ptc = pendingToolCalls.get(i);
            if (!PendingToolCall.STATE_LOCAL_PENDING.equals(ptc.state())) {
                continue;
            }
            if (checkPauseDrainOrCancelMidTool(events, applied, signals)) {
                throw new DurableYieldException(
                        DurableYieldException.Reason.PAUSED, "Paused before local tool");
            }
            ensureRunAndActingStepStarted(ptc, events, applied, signals, true);
            events.clear();
            applied.clear();
            signals.clear();

            pendingToolCalls.set(i, ptc.withState(PendingToolCall.STATE_LOCAL_DISPATCHED));
            var runningEvent =
                    SpringAiToolEvents.toolRunning(
                            nextEventId("tool-run"), runId, activeStepId, ptc.callId());
            commitRefreshingRevision(
                    rev ->
                            new Commit(
                                    nextCommitId("local-dispatch"),
                                    rev,
                                    checkpoint(false).toJson(),
                                    List.of(),
                                    List.of(),
                                    List.of(),
                                    List.of(runningEvent),
                                    TurnStatus.RUNNING,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    List.of()),
                    true);

            ToolCallback callback = callbackMap.get(ptc.name());
            if (callback == null) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Missing local ToolCallback for: " + ptc.name());
            }
            String status;
            String responseData;
            try {
                String raw =
                        callback.call(ptc.arguments().toString(), new ToolContext(toolContext));
                status = "SUCCEEDED";
                responseData = raw == null ? "" : raw;
            } catch (DurableException | DurableYieldException fatal) {
                throw fatal;
            } catch (RuntimeException toolError) {
                status = "FAILED";
                responseData =
                        SpringAiToolResults.failedResponse(
                                        ptc.callId(), ptc.name(), toolError.getMessage())
                                .responseData();
            }

            pendingToolCalls.set(i, ptc.withCompleted(status, responseData));
            var doneEvent =
                    SpringAiToolEvents.toolOutcome(
                            nextEventId("tool-done"),
                            runId,
                            activeStepId,
                            ptc.callId(),
                            status,
                            SpringAiToolResults.toPublicContent(responseData),
                            true,
                            new RunStepRef(runId, activeStepId));
            commitRefreshingRevision(
                    rev ->
                            new Commit(
                                    nextCommitId("local-done"),
                                    rev,
                                    checkpoint(false).toJson(),
                                    List.of(),
                                    List.of(),
                                    List.of(),
                                    List.of(doneEvent),
                                    TurnStatus.RUNNING,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    List.of()),
                    false);
        }

        // All tools in this batch are now COMPLETED: append ToolResponseMessage & clear
        // pendingToolCalls.
        boolean allReturnDirect = !pendingToolCalls.isEmpty();
        var responses = new ArrayList<ToolResponseMessage.ToolResponse>(pendingToolCalls.size());
        for (PendingToolCall ptc : pendingToolCalls) {
            allReturnDirect &= ptc.returnDirect();
            responses.add(
                    new ToolResponseMessage.ToolResponse(
                            ptc.callId(),
                            ptc.name(),
                            ptc.responseData() == null ? "" : ptc.responseData()));
        }
        messages.add(
                SpringAiMessages.encode(
                        ToolResponseMessage.builder().responses(responses).build(), null));
        pendingToolCalls.clear();
        incrementIteration();

        signals.addAll(consumeSteerAndInjectSignals());

        var control = context.verifyControl();
        if (control.cancellationRequested()) {
            throw new DurableYieldException(
                    DurableYieldException.Reason.CANCELLED, "cancellation requested");
        }
        if (control.status() == TurnStatus.PAUSING) {
            flushRunStepAndStop(
                    events, applied, signals, TurnStatus.PAUSED, "paused", "pause requested");
            throw new DurableYieldException(DurableYieldException.Reason.PAUSED, "pause requested");
        }
        if (context.draining()) {
            flushRunStepAndStop(
                    events, applied, signals, TurnStatus.RUNNING, "draining", "host draining");
            throw new DurableYieldException(DurableYieldException.Reason.DRAINING, "host draining");
        }

        // Ensure Run is running and transition cleanly into next REASONING step.
        if (!runOpen && runId == null) {
            runId = context.plannedRunId();
        }
        RunChange runChange =
                runOpen ? null : new RunChange(runId, RunStatus.RUNNING, null, null, true);
        var steps = new ArrayList<StepChange>();
        RunStepRef actingRef = null;
        if (activeStepId != null) {
            actingRef = new RunStepRef(runId, activeStepId);
            steps.add(
                    new StepChange(
                            runId,
                            activeStepId,
                            StepStatus.COMPLETED,
                            activeStepPhase,
                            null,
                            null));
        } else if (!events.isEmpty() || !applied.isEmpty()) {
            String tempActing = openNextStepId(StepPhase.ACTING);
            actingRef = new RunStepRef(runId, tempActing);
            steps.add(
                    new StepChange(
                            runId, tempActing, StepStatus.RUNNING, StepPhase.ACTING, null, null));
            steps.add(
                    new StepChange(
                            runId, tempActing, StepStatus.COMPLETED, StepPhase.ACTING, null, null));
        }
        prepareReasoningMessage();
        String nextReasoningStep = openNextStepId(StepPhase.REASONING);
        steps.add(
                new StepChange(
                        runId,
                        nextReasoningStep,
                        StepStatus.RUNNING,
                        StepPhase.REASONING,
                        null,
                        null));

        RunStepRef refForAnchor = actingRef;
        var anchoredEvents =
                anchorEvents(
                        events,
                        refForAnchor == null ? null : refForAnchor.runId(),
                        refForAnchor == null ? null : refForAnchor.stepId(),
                        refForAnchor != null);
        var anchoredApplied =
                applied.stream()
                        .map(ar -> new AppliedResult(ar.executionId(), refForAnchor))
                        .toList();
        var nextCheckpointJson = checkpoint(false).toJson();

        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId("next-reasoning"),
                                rev,
                                nextCheckpointJson,
                                List.of(),
                                anchoredApplied,
                                signals,
                                anchoredEvents,
                                TurnStatus.RUNNING,
                                null,
                                null,
                                null,
                                null,
                                runChange,
                                steps),
                true);
        runOpen = true;
        clearLastModelResponse();
        return allReturnDirect;
    }

    private void ensureRunAndActingStepStarted(
            PendingToolCall upcoming,
            List<EventInput> events,
            List<AppliedResult> applied,
            List<String> signals,
            boolean alreadyCommittedStep) {
        if (runOpen
                && activeStepId != null
                && activeStepPhase == StepPhase.ACTING
                && events.isEmpty()
                && applied.isEmpty()
                && signals.isEmpty()) {
            return;
        }
        if (runId == null) {
            runId = context.plannedRunId();
        }
        RunChange runChange =
                runOpen ? null : new RunChange(runId, RunStatus.RUNNING, null, null, true);
        var steps = new ArrayList<StepChange>();
        String actingStep = activeStepId;
        if (!runOpen || activeStepId == null || activeStepPhase != StepPhase.ACTING) {
            if (runOpen && activeStepId != null && activeStepPhase != StepPhase.ACTING) {
                steps.add(
                        new StepChange(
                                runId,
                                activeStepId,
                                StepStatus.COMPLETED,
                                activeStepPhase,
                                null,
                                null));
            }
            actingStep = openNextStepId(StepPhase.ACTING);
            steps.add(
                    new StepChange(
                            runId, actingStep, StepStatus.RUNNING, StepPhase.ACTING, null, null));
        }
        var ref = new RunStepRef(runId, actingStep);
        var appliedForActing =
                applied.stream().map(ar -> new AppliedResult(ar.executionId(), ref)).toList();
        var eventsForActing = anchorEvents(events, runId, actingStep, true);
        var checkpointJson = checkpoint(false).toJson();
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId("open-acting"),
                                rev,
                                checkpointJson,
                                List.of(),
                                appliedForActing,
                                signals,
                                eventsForActing,
                                TurnStatus.RUNNING,
                                null,
                                null,
                                null,
                                null,
                                runChange,
                                steps),
                true);
        runOpen = true;
    }

    private boolean checkPauseDrainOrCancelMidTool(
            List<EventInput> events, List<AppliedResult> applied, List<String> signals) {
        var control = context.verifyControl();
        if (control.cancellationRequested()) {
            throw new DurableYieldException(
                    DurableYieldException.Reason.CANCELLED, "cancellation requested");
        }
        if (control.status() == TurnStatus.PAUSING) {
            flushRunStepAndStop(
                    events, applied, signals, TurnStatus.PAUSED, "paused", "pause requested");
            return true;
        }
        if (context.draining()) {
            flushRunStepAndStop(
                    events, applied, signals, TurnStatus.RUNNING, "draining", "host draining");
            throw new DurableYieldException(DurableYieldException.Reason.DRAINING, "host draining");
        }
        return false;
    }

    private void flushRunStepAndStop(
            List<EventInput> events,
            List<AppliedResult> applied,
            List<String> signals,
            TurnStatus status,
            String outcome,
            String reason) {
        var steps = new ArrayList<StepChange>();
        if (runOpen && activeStepId != null) {
            steps.add(
                    new StepChange(
                            runId,
                            activeStepId,
                            StepStatus.STOPPED,
                            activeStepPhase,
                            null,
                            reason));
        }
        RunChange runChange =
                runOpen ? new RunChange(runId, RunStatus.STOPPED, outcome, reason) : null;
        var mappedApplied =
                runOpen
                        ? applied.stream()
                                .map(
                                        ar ->
                                                new AppliedResult(
                                                        ar.executionId(),
                                                        activeStepId == null
                                                                ? null
                                                                : new RunStepRef(
                                                                        runId, activeStepId)))
                                .toList()
                        : applied;
        var anchored =
                anchorEvents(
                        events, runOpen ? runId : null, runOpen ? activeStepId : null, runOpen);
        var checkpointJson = checkpoint(false).toJson();
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId(outcome),
                                rev,
                                checkpointJson,
                                List.of(),
                                mappedApplied,
                                signals,
                                anchored,
                                status,
                                (WaitCondition) null,
                                null,
                                null,
                                null,
                                runChange,
                                steps),
                true);
        runOpen = false;
        clearActiveStep();
    }

    void commitRoundContinuation(AssistantMessage assistant) {
        int prevMessagesSize = messages.size();
        int prevIteration = iteration;
        String prevStepId = activeStepId;
        StepPhase prevStepPhase = activeStepPhase;
        String prevMessageId = activeMessageId;
        long prevAttempt = activeAttempt;
        long prevRevision = activeRevision;
        try {
            String completedMessageId =
                    activeMessageId != null
                            ? activeMessageId
                            : SpringAiMessageEvents.messageId(turnId, iteration);
            appendAssistantMessage(assistant, completedMessageId);
            var completedEvent =
                    SpringAiMessageEvents.messageCompleted(
                            nextEventId("completed"),
                            runId,
                            activeStepId,
                            completedMessageId,
                            Math.max(1, activeAttempt),
                            activeRevision,
                            assistant,
                            thinkingPolicy.save());
            var consumedSignals = consumeSteerAndInjectSignals();
            var steps = new ArrayList<StepChange>();
            if (activeStepId != null) {
                steps.add(
                        new StepChange(
                                runId,
                                activeStepId,
                                StepStatus.COMPLETED,
                                activeStepPhase == null ? StepPhase.REASONING : activeStepPhase,
                                null,
                                null));
            }
            incrementIteration();
            prepareReasoningMessage();
            String nextStepId = openNextStepId(StepPhase.REASONING);
            steps.add(
                    new StepChange(
                            runId,
                            nextStepId,
                            StepStatus.RUNNING,
                            StepPhase.REASONING,
                            null,
                            null));
            var checkpointJson = checkpoint(false).toJson();
            commitRefreshingRevision(
                    rev ->
                            new Commit(
                                    nextCommitId("continue"),
                                    rev,
                                    checkpointJson,
                                    List.of(),
                                    List.of(),
                                    consumedSignals,
                                    List.of(completedEvent),
                                    TurnStatus.RUNNING,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    steps),
                    true);
        } catch (RuntimeException failure) {
            while (messages.size() > prevMessagesSize) {
                messages.remove(messages.size() - 1);
            }
            iteration = prevIteration;
            activeStepId = prevStepId;
            activeStepPhase = prevStepPhase;
            activeMessageId = prevMessageId;
            activeAttempt = prevAttempt;
            activeRevision = prevRevision;
            throw failure;
        }
    }

    void commitSucceeded(AssistantMessage assistant, List<String> consumedSignals) {
        int prevMessagesSize = messages.size();
        try {
            String messageId =
                    activeMessageId != null
                            ? activeMessageId
                            : SpringAiMessageEvents.messageId(turnId, iteration);
            appendAssistantMessage(assistant, messageId);
            var completedEvent =
                    SpringAiMessageEvents.messageCompleted(
                            nextEventId("completed"),
                            runId,
                            activeStepId,
                            messageId,
                            Math.max(1, activeAttempt),
                            activeRevision,
                            assistant,
                            thinkingPolicy.save());
            var publicMessage =
                    SpringAiMessages.toPublicMessage(assistant, messageId, thinkingPolicy.save());
            var steps =
                    activeStepId == null || !runOpen
                            ? List.<StepChange>of()
                            : List.of(
                                    new StepChange(
                                            runId,
                                            activeStepId,
                                            StepStatus.COMPLETED,
                                            activeStepPhase == null
                                                    ? StepPhase.REASONING
                                                    : activeStepPhase,
                                            null,
                                            null));
            var runChange =
                    !runOpen || runId == null
                            ? null
                            : new RunChange(runId, RunStatus.COMPLETED, "succeeded", null);
            context.commit(
                    new Commit(
                            nextCommitId("succeeded"),
                            context.commitRevision(),
                            checkpoint(true).toJson(),
                            List.of(),
                            List.of(),
                            consumedSignals,
                            List.of(completedEvent),
                            TurnStatus.SUCCEEDED,
                            null,
                            DurableJson.value(publicMessage),
                            null,
                            null,
                            runChange,
                            steps));
            runOpen = false;
            clearActiveStep();
        } catch (RuntimeException failure) {
            while (messages.size() > prevMessagesSize) {
                messages.remove(messages.size() - 1);
            }
            throw failure;
        }
    }

    void commitPausedOrDraining(TurnStatus targetStatus, String outcome, String reason) {
        List<StepChange> steps =
                !runOpen || activeStepId == null || runId == null
                        ? List.of()
                        : List.of(
                                new StepChange(
                                        runId,
                                        activeStepId,
                                        StepStatus.STOPPED,
                                        activeStepPhase == null
                                                ? StepPhase.REASONING
                                                : activeStepPhase,
                                        null,
                                        reason));
        RunChange runChange =
                !runOpen || runId == null
                        ? null
                        : new RunChange(runId, RunStatus.STOPPED, outcome, reason);
        var checkpointJson = checkpoint(false).toJson();
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId(outcome),
                                rev,
                                checkpointJson,
                                List.of(),
                                List.of(),
                                List.of(),
                                List.of(),
                                targetStatus,
                                (WaitCondition) null,
                                null,
                                null,
                                null,
                                runChange,
                                steps),
                true);
        runOpen = false;
        clearActiveStep();
    }

    void settle(
            io.agentscope.durable.DurableTypes.Frame frame,
            TurnStatus status,
            String error,
            boolean activeTurnState) {
        var events = new ArrayList<EventInput>();
        var consumedSignals = new ArrayList<String>();
        var appliedResults = new ArrayList<AppliedResult>();

        for (ToolExecution exec : frame.tools()) {
            if (!exec.applied()) {
                appliedResults.add(new AppliedResult(exec.request().executionId(), null));
            }
        }

        if (!pendingToolCalls.isEmpty()) {
            var uncertainIndices = new ArrayList<Integer>();
            var uncertainCallIds = new LinkedHashSet<String>();
            var uncertainNames = new LinkedHashMap<String, String>();
            for (int i = 0; i < pendingToolCalls.size(); i++) {
                PendingToolCall ptc = pendingToolCalls.get(i);
                if (PendingToolCall.STATE_LOCAL_DISPATCHED.equals(ptc.state())
                        && !LocalToolRecovery.Replay.SAFE.name().equals(ptc.replayPolicy())) {
                    uncertainIndices.add(i);
                    uncertainCallIds.add(ptc.callId());
                    uncertainNames.put(ptc.callId(), ptc.name());
                }
            }
            if (!uncertainIndices.isEmpty()) {
                var matched =
                        findValidReconciliation(frame.signals(), uncertainCallIds, uncertainNames);
                if (matched == null) {
                    var sortedIds = uncertainCallIds.stream().sorted().toList();
                    var wait =
                            new WaitCondition(
                                    WaitCondition.NATIVE_TOOL_RECONCILIATION, 0, sortedIds);
                    if (!wait.equals(frame.turn().waiting())) {
                        for (int idx : uncertainIndices) {
                            PendingToolCall ptc = pendingToolCalls.get(idx);
                            events.add(
                                    SpringAiToolEvents.toolUnknown(
                                            nextEventId("settle-unknown"),
                                            null,
                                            null,
                                            ptc.callId(),
                                            "interrupted_local_tool"));
                        }
                        var waitCheckpointJson = checkpoint(false).toJson();
                        commitRefreshingRevision(
                                rev ->
                                        new Commit(
                                                nextCommitId("settle-wait-rec"),
                                                rev,
                                                waitCheckpointJson,
                                                List.of(),
                                                appliedResults,
                                                List.of(),
                                                events,
                                                TurnStatus.WAITING,
                                                wait,
                                                null,
                                                null,
                                                null),
                                false);
                    }
                    return;
                }
                appliedSignalIds.add(matched.signal().id());
                consumedSignals.add(matched.signal().id());
                var outcomeByCall = new LinkedHashMap<String, LocalToolRecovery.Outcome>();
                for (var outcome : matched.reconciliation().outcomes()) {
                    outcomeByCall.put(outcome.callId(), outcome);
                }
                for (int idx : uncertainIndices) {
                    PendingToolCall ptc = pendingToolCalls.get(idx);
                    var outcome = outcomeByCall.get(ptc.callId());
                    pendingToolCalls.set(
                            idx, ptc.withCompleted(outcome.status(), outcome.responseData()));
                    events.add(
                            SpringAiToolEvents.toolOutcome(
                                    nextEventId("settle-reconciled"),
                                    null,
                                    null,
                                    ptc.callId(),
                                    outcome.status(),
                                    SpringAiToolResults.toPublicContent(outcome.responseData()),
                                    false,
                                    null));
                }
            }

            for (PendingToolCall ptc : pendingToolCalls) {
                if (PendingToolCall.STATE_AWAITING_APPROVAL.equals(ptc.state())) {
                    events.add(
                            SpringAiToolEvents.interactionResolved(
                                    nextEventId("settle-int"),
                                    null,
                                    null,
                                    ptc.interactionId(),
                                    turnId,
                                    "cancelled",
                                    ptc.name(),
                                    ptc.arguments()));
                    events.add(
                            SpringAiToolEvents.toolOutcome(
                                    nextEventId("settle-tool-cancel"),
                                    null,
                                    null,
                                    ptc.callId(),
                                    "CANCELLED",
                                    null,
                                    false,
                                    null));
                } else if (!PendingToolCall.STATE_COMPLETED.equals(ptc.state())) {
                    events.add(
                            SpringAiToolEvents.toolOutcome(
                                    nextEventId("settle-tool-cancel"),
                                    null,
                                    null,
                                    ptc.callId(),
                                    "CANCELLED",
                                    null,
                                    false,
                                    null));
                }
            }
        }

        if (activeTurnState) {
            while (messages.size() > settledMessageCount) {
                messages.remove(messages.size() - 1);
            }
        }
        pendingToolCalls.clear();
        var settledCheckpointJson = checkpoint(true).toJson();
        commitRefreshingRevision(
                rev ->
                        new Commit(
                                nextCommitId("settle-" + status.name()),
                                rev,
                                settledCheckpointJson,
                                List.of(),
                                appliedResults,
                                consumedSignals,
                                events,
                                status,
                                null,
                                null,
                                error,
                                null),
                false);
        runOpen = false;
        clearActiveStep();
    }

    private void commitRefreshingRevision(
            Function<Long, Commit> commitBuilder, boolean abortOnCancel) {
        long rev = context.commitRevision();
        try {
            context.commit(commitBuilder.apply(rev));
        } catch (DurableException ex) {
            if (ex.code() != DurableException.Code.CONFLICT) {
                throw ex;
            }
            var ctrl = context.verifyControl();
            if (abortOnCancel && ctrl.cancellationRequested()) {
                throw new DurableYieldException(
                        DurableYieldException.Reason.CANCELLED, "cancellation requested");
            }
            if (ctrl.revision() == rev) {
                throw ex;
            }
            context.commit(commitBuilder.apply(ctrl.revision()));
        }
    }

    private static Signal findSignalByKey(List<Signal> signals, String key) {
        for (Signal signal : signals) {
            if (key.equals(signal.key())) {
                return signal;
            }
        }
        return null;
    }

    private record MatchedReconciliation(
            Signal signal, LocalToolRecovery.Reconciliation reconciliation) {}

    private MatchedReconciliation findValidReconciliation(
            List<Signal> signals, Set<String> uncertainCallIds, Map<String, String> expectedNames) {
        for (Signal signal : signals) {
            if (!WaitCondition.NATIVE_TOOL_RECONCILIATION.equals(signal.key())) {
                continue;
            }
            try {
                var rec =
                        DurableJson.convert(signal.value(), LocalToolRecovery.Reconciliation.class);
                var recCallIds = new LinkedHashSet<String>();
                boolean namesMatch = true;
                for (var outcome : rec.outcomes()) {
                    recCallIds.add(outcome.callId());
                    String expectedName = expectedNames.get(outcome.callId());
                    if (expectedName != null && !expectedName.equals(outcome.name())) {
                        namesMatch = false;
                    }
                }
                if (namesMatch && recCallIds.equals(uncertainCallIds)) {
                    return new MatchedReconciliation(signal, rec);
                }
                context.rejectNativeToolReconciliation(signal);
            } catch (RuntimeException malformed) {
                context.rejectNativeToolReconciliation(signal);
            }
        }
        return null;
    }

    private static AssistantMessage.ToolCall toSpringToolCall(PendingToolCall ptc) {
        return new AssistantMessage.ToolCall(
                ptc.callId(), "function", ptc.name(), ptc.arguments().toString());
    }

    private static List<EventInput> anchorEvents(
            List<EventInput> source, String runId, String stepId, boolean setAppliedAt) {
        var out = new ArrayList<EventInput>(source.size());
        for (var e : source) {
            var data = e.data().deepCopy();
            if (setAppliedAt
                    && data instanceof com.fasterxml.jackson.databind.node.ObjectNode obj
                    && obj.path("applied").asBoolean(false)
                    && !obj.hasNonNull("appliedAt")
                    && runId != null) {
                obj.set("appliedAt", DurableJson.value(new RunStepRef(runId, stepId)));
            }
            out.add(new EventInput(e.eventId(), e.type(), data, runId, stepId));
        }
        return out;
    }
}
