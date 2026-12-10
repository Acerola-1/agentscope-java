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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.saa.common.DurableToolRouter;
import io.agentscope.durable.saa.common.LocalToolRecovery;
import io.agentscope.durable.saa.common.SpringAiErrorClassifier;
import io.agentscope.durable.saa.common.ThinkingPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.DefaultChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;

/**
 * Durable {@link HarnessAdapter} wrapping Spring AI 2.1 {@link ChatClient} with {@code
 * TOOL_BOUNDARY} recovery, live delta streaming, external Hands tools, HITL confirmations, and
 * non-conflicting user advisor preservation.
 */
public final class SpringAiChatClientAdapter implements HarnessAdapter {
    public static final String HARNESS = "spring-ai-chatclient";
    public static final String STATE_VERSION = ChatClientCheckpoint.FORMAT;
    private static final List<String> INPUT_CONTENT_TYPES =
            List.of("text", "image", "audio", "video");

    private final Function<ChatClientBinding, ChatClient.Builder> chatClientFactory;
    private final DurableToolRouter router;
    private final ThinkingPolicy thinkingPolicy;

    private SpringAiChatClientAdapter(Builder builder) {
        this.chatClientFactory =
                Objects.requireNonNull(builder.chatClientFactory, "chatClientFactory");
        var mergedBindings = ToolBinding.catalog(builder.toolBindings);
        var mergedExecutors = new LinkedHashMap<String, String>(builder.executors);
        ToolBinding.routes(mergedBindings.values()).forEach(mergedExecutors::putIfAbsent);
        this.router =
                new DurableToolRouter(
                        mergedExecutors,
                        mergedBindings,
                        builder.confirmationRequired,
                        builder.localToolRecovery);
        this.thinkingPolicy =
                builder.thinkingPolicy == null ? ThinkingPolicy.DISABLED : builder.thinkingPolicy;
    }

    public static Builder builder(
            Function<ChatClientBinding, ChatClient.Builder> chatClientFactory) {
        return new Builder(chatClientFactory);
    }

    public static final class Builder {
        private final Function<ChatClientBinding, ChatClient.Builder> chatClientFactory;
        private final Map<String, String> executors = new LinkedHashMap<>();
        private final List<ToolBinding> toolBindings = new ArrayList<>();
        private final Map<String, LocalToolRecovery.Replay> localToolRecovery =
                new LinkedHashMap<>();
        private Predicate<AssistantMessage.ToolCall> confirmationRequired;
        private ThinkingPolicy thinkingPolicy = ThinkingPolicy.DISABLED;

        private Builder(Function<ChatClientBinding, ChatClient.Builder> chatClientFactory) {
            this.chatClientFactory = Objects.requireNonNull(chatClientFactory, "chatClientFactory");
        }

        public Builder executors(Map<String, String> executors) {
            Objects.requireNonNull(executors, "executors");
            this.executors.putAll(executors);
            return this;
        }

        public Builder toolBindings(Collection<ToolBinding> bindings) {
            Objects.requireNonNull(bindings, "bindings");
            this.toolBindings.addAll(bindings);
            return this;
        }

        public Builder localToolRecovery(Map<String, LocalToolRecovery.Replay> policies) {
            Objects.requireNonNull(policies, "policies");
            this.localToolRecovery.putAll(policies);
            return this;
        }

        public Builder confirmationRequired(Predicate<AssistantMessage.ToolCall> rule) {
            this.confirmationRequired = rule;
            return this;
        }

        public Builder thinkingPolicy(ThinkingPolicy thinkingPolicy) {
            this.thinkingPolicy = Objects.requireNonNull(thinkingPolicy, "thinkingPolicy");
            return this;
        }

        public SpringAiChatClientAdapter build() {
            return new SpringAiChatClientAdapter(this);
        }
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(
                STATE_VERSION,
                RecoveryBoundary.TOOL_BOUNDARY,
                EventDelivery.DELTA,
                true,
                INPUT_CONTENT_TYPES);
    }

    @Override
    public void execute(HarnessContext context) {
        Objects.requireNonNull(context, "context");
        var frame = context.initialFrame();
        ThreadKey thread = context.lease().thread();
        ChatClientCheckpoint checkpoint = loadCheckpoint(frame.checkpoint(), thread);
        var execution = new DurableTurnExecution(context, router, thinkingPolicy, checkpoint);

        if (checkPauseDrainOrCancelBeforeRun(execution)) {
            return;
        }

        var bindingPreview =
                new ChatClientBinding(
                        frame.definition(),
                        thread.session(),
                        thread,
                        context.lease().turnId(),
                        context.plannedRunId());
        ChatClient.Builder clientBuilder =
                Objects.requireNonNull(
                        chatClientFactory.apply(bindingPreview),
                        "ChatClient.Builder factory returned null");
        ChatClient client = clientBuilder.build();
        var requestSpec = client.prompt();
        var effectiveCallbacks = collectEffectiveCallbacks(requestSpec);
        Map<String, Object> defaultToolContext =
                requestSpec instanceof DefaultChatClient.DefaultChatClientRequestSpec ds
                        ? ds.getToolContext()
                        : Map.of();
        if (requestSpec instanceof DefaultChatClient.DefaultChatClientRequestSpec defaultSpec) {
            ConflictingAdvisorDetector.verifyNoConflict(defaultSpec.getAdvisors());
        }
        router.validateRoutedTools(effectiveCallbacks);
        execution.setCallbacks(effectiveCallbacks);
        execution.setToolContext(defaultToolContext);

        try {
            if (execution.hasPendingToolCalls()) {
                if (execution.resumePendingToolsIfNeeded()) {
                    return;
                }
            }
            if (!execution.isRunOpen()) {
                execution.bindRunId(context.plannedRunId());
                execution.applyInitialInputIfNeeded(frame.input(), frame.turn().inputMessageId());
                var consumedSignals = execution.consumeSteerAndInjectSignals();
                execution.commitRunStartAndInitialCheckpoint(consumedSignals);
            }

            var advisorGuard = new DurableAdvisorGuard(router, effectiveCallbacks);
            var toolCallingAdvisor =
                    new DurableToolCallingAdvisor(
                            new DurableToolCallingManager(execution),
                            effectiveCallbacks,
                            defaultToolContext);
            var previewAdvisor = new DurableStreamPreviewAdvisor(execution);

            while (true) {
                if (checkPauseDrainOrCancelBeforeRun(execution)) {
                    return;
                }
                execution.clearLastModelResponse();
                var roundSpec = client.prompt();
                var additionalBindings = missingCallbacks(roundSpec, effectiveCallbacks);
                if (!additionalBindings.isEmpty()) {
                    roundSpec.toolCallbacks(additionalBindings);
                }
                roundSpec.advisors(advisorGuard, toolCallingAdvisor, previewAdvisor);
                roundSpec.messages(execution.decodedMessages());

                invokeModelRound(roundSpec);

                if (checkPauseDrainOrCancelBeforeRun(execution)) {
                    return;
                }
                AssistantMessage finalAssistant = execution.extractLastAssistantMessage();
                if (execution.hasPendingSteerOrInject()) {
                    execution.commitRoundContinuation(finalAssistant);
                    continue;
                }
                try {
                    execution.commitSucceeded(finalAssistant, List.of());
                    return;
                } catch (DurableException conflict) {
                    if (conflict.code() != DurableException.Code.CONFLICT) {
                        throw conflict;
                    }
                    var latestControl = execution.context().verifyControl();
                    if (latestControl.cancellationRequested()) {
                        return;
                    }
                    if (latestControl.status() == TurnStatus.PAUSING) {
                        execution.commitRoundContinuation(finalAssistant);
                        execution.commitPausedOrDraining(
                                TurnStatus.PAUSED, "paused", "pause requested");
                        return;
                    }
                    if (execution.hasPendingSteerOrInject()) {
                        execution.commitRoundContinuation(finalAssistant);
                        continue;
                    }
                    // Concurrent withdraw/control may have bumped revision; retry final commit
                    // once.
                    execution.commitSucceeded(finalAssistant, List.of());
                    return;
                }
            }
        } catch (RuntimeException failure) {
            DurableYieldException yield = DurableYieldException.find(failure);
            if (yield != null) {
                return;
            }
            throw SpringAiErrorClassifier.classify(failure);
        }
    }

    private void invokeModelRound(ChatClient.ChatClientRequestSpec spec) {
        try {
            spec.stream().chatResponse().collectList().block();
        } catch (UnsupportedOperationException unsupportedStreaming) {
            spec.call().chatResponse();
        }
    }

    private boolean checkPauseDrainOrCancelBeforeRun(DurableTurnExecution execution) {
        HarnessContext context = execution.context();
        var control = context.verifyControl();
        if (control.cancellationRequested()) {
            return true;
        }
        if (control.status() == TurnStatus.PAUSING) {
            execution.commitPausedOrDraining(TurnStatus.PAUSED, "paused", "pause requested");
            return true;
        }
        if (context.draining()) {
            execution.commitPausedOrDraining(TurnStatus.RUNNING, "draining", "host draining");
            return true;
        }
        return false;
    }

    @Override
    public void settle(HarnessContext context, TurnStatus status, String error) {
        Objects.requireNonNull(context, "context");
        if (status != TurnStatus.CANCELLED && status != TurnStatus.FAILED) {
            throw new IllegalArgumentException("Settlement requires FAILED or CANCELLED");
        }
        var frame = context.frame();
        if (frame.tools().stream().anyMatch(tool -> !tool.result().state().terminal())) {
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "External tool outcome requires reconciliation");
        }
        ChatClientCheckpoint checkpoint =
                loadCheckpoint(frame.checkpoint(), context.lease().thread());
        boolean activeTurnState =
                checkpoint.turnState() != null
                        && frame.turn().turnId().equals(checkpoint.turnState().turnId());
        var execution = new DurableTurnExecution(context, router, thinkingPolicy, checkpoint);
        execution.settle(frame, status, error, activeTurnState);
    }

    private Collection<ToolCallback> collectEffectiveCallbacks(
            ChatClient.ChatClientRequestSpec requestSpec) {
        var byName = new LinkedHashMap<String, ToolCallback>();
        if (requestSpec instanceof DefaultChatClient.DefaultChatClientRequestSpec spec) {
            for (ToolCallback cb : spec.getToolCallbacks()) {
                if (cb != null && cb.getToolDefinition() != null) {
                    byName.put(cb.getToolDefinition().name(), cb);
                }
            }
            for (var provider : spec.getToolCallbackProviders()) {
                if (provider != null && provider.getToolCallbacks() != null) {
                    for (ToolCallback cb : provider.getToolCallbacks()) {
                        if (cb != null && cb.getToolDefinition() != null) {
                            byName.put(cb.getToolDefinition().name(), cb);
                        }
                    }
                }
            }
        }
        for (ToolCallback bindingCb : router.bindingCallbacks()) {
            byName.put(bindingCb.getToolDefinition().name(), bindingCb);
        }
        return List.copyOf(byName.values());
    }

    private static List<ToolCallback> missingCallbacks(
            ChatClient.ChatClientRequestSpec spec, Collection<ToolCallback> effective) {
        var present = new LinkedHashMap<String, ToolCallback>();
        if (spec instanceof DefaultChatClient.DefaultChatClientRequestSpec defaultSpec) {
            for (ToolCallback cb : defaultSpec.getToolCallbacks()) {
                if (cb != null && cb.getToolDefinition() != null) {
                    present.put(cb.getToolDefinition().name(), cb);
                }
            }
        }
        var missing = new ArrayList<ToolCallback>();
        for (ToolCallback cb : effective) {
            if (!present.containsKey(cb.getToolDefinition().name())) {
                missing.add(cb);
            }
        }
        return missing;
    }

    static ChatClientCheckpoint loadCheckpoint(
            com.fasterxml.jackson.databind.JsonNode node, ThreadKey thread) {
        if (node == null || node.isNull()) {
            return ChatClientCheckpoint.empty(thread);
        }
        ChatClientCheckpoint parsed = ChatClientCheckpoint.fromJson(node);
        if (!thread.session().namespace().equals(parsed.namespace())
                || !thread.session().sessionId().equals(parsed.sessionId())
                || !thread.threadId().equals(parsed.threadId())) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Checkpoint identity does not match leased Thread");
        }
        return parsed;
    }
}
