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
package io.agentscope.durable.saa.common;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.ToolBinding;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.DefaultToolMetadata;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * Shared routing, {@link ToolBinding} to Spring AI {@link ToolCallback} translation, HITL
 * confirmation checking, and local-tool replay policy lookup.
 */
public final class DurableToolRouter {
    private final Map<String, String> executors;
    private final Map<String, ToolBinding> bindings;
    private final Predicate<AssistantMessage.ToolCall> confirmationRule;
    private final Map<String, LocalToolRecovery.Replay> localRecovery;

    public DurableToolRouter(
            Map<String, String> executors,
            Map<String, ToolBinding> bindings,
            Predicate<AssistantMessage.ToolCall> confirmationRule,
            Map<String, LocalToolRecovery.Replay> localRecovery) {
        this.executors = Map.copyOf(Objects.requireNonNull(executors, "executors"));
        this.bindings = Map.copyOf(Objects.requireNonNull(bindings, "bindings"));
        this.confirmationRule = confirmationRule;
        this.localRecovery = Map.copyOf(Objects.requireNonNull(localRecovery, "localRecovery"));
        for (String localTool : this.localRecovery.keySet()) {
            if (this.executors.containsKey(localTool)) {
                throw new IllegalArgumentException(
                        "Local recovery replay policy cannot apply to external Hands tool: "
                                + localTool);
            }
        }
    }

    public static DurableToolRouter fromBindings(
            Collection<ToolBinding> tools,
            Predicate<AssistantMessage.ToolCall> confirmationRule,
            Map<String, LocalToolRecovery.Replay> localRecovery) {
        var catalog = ToolBinding.catalog(tools);
        return new DurableToolRouter(
                ToolBinding.routes(catalog.values()), catalog, confirmationRule, localRecovery);
    }

    public Map<String, String> executors() {
        return executors;
    }

    public Map<String, ToolBinding> bindings() {
        return bindings;
    }

    public Map<String, LocalToolRecovery.Replay> localRecovery() {
        return localRecovery;
    }

    public boolean isExternal(String toolName) {
        return executors.containsKey(toolName);
    }

    public String executor(String toolName) {
        return executors.get(toolName);
    }

    public ToolBinding binding(String toolName) {
        return bindings.get(toolName);
    }

    public LocalToolRecovery.Replay replayPolicy(String toolName) {
        return localRecovery.getOrDefault(toolName, LocalToolRecovery.Replay.NEVER);
    }

    public boolean requiresConfirmation(AssistantMessage.ToolCall call, ToolCallback callback) {
        boolean metadataRequires =
                callback != null
                        && callback.getToolMetadata() != null
                        && callback.getToolMetadata().requiresConfirmation();
        boolean ruleRequires = confirmationRule != null && confirmationRule.test(call);
        return metadataRequires || ruleRequires;
    }

    public List<ToolCallback> bindingCallbacks() {
        return bindings.values().stream().map(DurableToolRouter::toExternalCallback).toList();
    }

    public void validateRoutedTools(Collection<ToolCallback> effectiveCallbacks) {
        var available = new LinkedHashMap<String, ToolCallback>();
        for (ToolCallback callback : effectiveCallbacks) {
            if (callback != null && callback.getToolDefinition() != null) {
                available.put(callback.getToolDefinition().name(), callback);
            }
        }
        for (String routedTool : executors.keySet()) {
            if (!available.containsKey(routedTool)) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Missing schema for routed tool: " + routedTool);
            }
        }
    }

    public DurableTypes.ToolCall toDurableToolCall(
            AssistantMessage.ToolCall call, RunStepRef origin) {
        Objects.requireNonNull(call, "call");
        String executor = executors.get(call.name());
        if (executor == null) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "No Hands executor configured for tool: " + call.name());
        }
        ToolBinding binding = bindings.get(call.name());
        JsonNode arguments = parseArguments(call.arguments());
        return new DurableTypes.ToolCall(
                call.id(),
                executor,
                call.name(),
                arguments,
                binding == null ? null : binding.digest(),
                origin);
    }

    public static JsonNode parseArguments(String rawArguments) {
        if (rawArguments == null || rawArguments.isBlank()) {
            return DurableJson.value(Map.of());
        }
        JsonNode parsed = DurableJson.parse(rawArguments);
        DurableJson.requirePortableNumbers(parsed);
        return parsed;
    }

    private static ToolCallback toExternalCallback(ToolBinding binding) {
        ToolDefinition definition =
                DefaultToolDefinition.builder()
                        .name(binding.name())
                        .description(binding.schema().path("description").asText(""))
                        .inputSchema(binding.schema().path("parameters").toString())
                        .build();
        ToolMetadata metadata = DefaultToolMetadata.builder().build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return metadata;
            }

            @Override
            public String call(String toolInput) {
                throw new DurableException(
                        DurableException.Code.INVALID,
                        "External Hands tool cannot execute locally: " + binding.name());
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return call(toolInput);
            }
        };
    }
}
