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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

/**
 * Durable replacement for Spring AI's default {@link ToolCallingAdvisor}. Implementing {@code
 * ToolAdvisor} disables {@code DefaultChatClientRequestSpec} auto-registration while ensuring even
 * plain {@link ChatOptions} instances carry {@link ToolCallingChatOptions} callbacks and context.
 */
final class DurableToolCallingAdvisor extends ToolCallingAdvisor {
    private final List<ToolCallback> effectiveCallbacks;
    private final Map<String, Object> defaultToolContext;

    DurableToolCallingAdvisor(
            ToolCallingManager toolCallingManager,
            Collection<ToolCallback> effectiveCallbacks,
            Map<String, Object> defaultToolContext) {
        super(
                Objects.requireNonNull(toolCallingManager, "toolCallingManager"),
                DEFAULT_TOOL_EXECUTION_ELIGIBILITY_CHECKER,
                ToolCallingAdvisor.DEFAULT_ORDER,
                true);
        this.effectiveCallbacks = List.copyOf(effectiveCallbacks);
        this.defaultToolContext =
                defaultToolContext == null ? Map.of() : Map.copyOf(defaultToolContext);
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        return super.adviseCall(prepareRequest(request), chain);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(
            ChatClientRequest request, StreamAdvisorChain chain) {
        return super.adviseStream(prepareRequest(request), chain);
    }

    private ChatClientRequest prepareRequest(ChatClientRequest request) {
        if (effectiveCallbacks.isEmpty() && defaultToolContext.isEmpty()) {
            return request;
        }
        Prompt prompt = request.prompt();
        ToolCallingChatOptions nextOptions = upgradeOptions(prompt.getOptions());
        Prompt updated = prompt.mutate().chatOptions(nextOptions).build();
        return request.mutate().prompt(updated).build();
    }

    private ToolCallingChatOptions upgradeOptions(ChatOptions current) {
        var mergedCallbacks = new LinkedHashMap<String, ToolCallback>();
        var mergedContext = new LinkedHashMap<String, Object>(defaultToolContext);
        if (current instanceof ToolCallingChatOptions toolOptions) {
            if (toolOptions.getToolCallbacks() != null) {
                for (ToolCallback cb : toolOptions.getToolCallbacks()) {
                    if (cb != null && cb.getToolDefinition() != null) {
                        mergedCallbacks.put(cb.getToolDefinition().name(), cb);
                    }
                }
            }
            if (toolOptions.getToolContext() != null) {
                mergedContext.putAll(toolOptions.getToolContext());
            }
        }
        for (ToolCallback cb : effectiveCallbacks) {
            mergedCallbacks.put(cb.getToolDefinition().name(), cb);
        }
        ToolCallingChatOptions.Builder<?> builder;
        if (current instanceof ToolCallingChatOptions toolOptions) {
            builder = toolOptions.mutate();
        } else {
            var defaultBuilder = DefaultToolCallingChatOptions.builder();
            if (current != null) {
                defaultBuilder
                        .model(current.getModel())
                        .frequencyPenalty(current.getFrequencyPenalty())
                        .maxTokens(current.getMaxTokens())
                        .presencePenalty(current.getPresencePenalty())
                        .stopSequences(current.getStopSequences())
                        .temperature(current.getTemperature())
                        .topK(current.getTopK())
                        .topP(current.getTopP());
            }
            builder = defaultBuilder;
        }
        return builder.toolCallbacks(List.copyOf(mergedCallbacks.values()))
                .toolContext(mergedContext)
                .build();
    }
}
