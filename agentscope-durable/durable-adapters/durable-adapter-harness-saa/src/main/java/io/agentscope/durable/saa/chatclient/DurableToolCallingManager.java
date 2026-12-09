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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolExecutionResult;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * Intercepts Spring AI's {@code ToolCallingManager.executeToolCalls} at every model tool boundary
 * to persist checkpoints and tool intents atomically before executing Hands/HITL/local tools.
 */
final class DurableToolCallingManager implements ToolCallingManager {
    private static final ToolCallingManager DEFAULT_MANAGER = ToolCallingManager.builder().build();

    private final DurableTurnExecution execution;

    DurableToolCallingManager(DurableTurnExecution execution) {
        this.execution = Objects.requireNonNull(execution, "execution");
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return DEFAULT_MANAGER.resolveToolDefinitions(chatOptions);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        execution.context().check();
        AssistantMessage assistant = extractToolCallAssistant(chatResponse);
        Map<String, Object> toolContext =
                prompt != null && prompt.getOptions() instanceof ToolCallingChatOptions options
                        ? options.getToolContext()
                        : Map.of();
        if (toolContext != null && !toolContext.isEmpty()) {
            execution.setToolContext(toolContext);
        }
        boolean allReturnDirect = execution.handleModelToolCalls(assistant);
        return DefaultToolExecutionResult.builder()
                .conversationHistory(execution.decodedMessages())
                .returnDirect(allReturnDirect)
                .build();
    }

    private AssistantMessage extractToolCallAssistant(ChatResponse chatResponse) {
        if (chatResponse != null
                && chatResponse.getResult() != null
                && chatResponse.getResult().getOutput() != null
                && chatResponse.getResult().getOutput().hasToolCalls()) {
            return chatResponse.getResult().getOutput();
        }
        AssistantMessage captured = execution.extractLastAssistantMessage();
        if (captured.hasToolCalls()) {
            return captured;
        }
        throw new IllegalStateException("Expected AssistantMessage with toolCalls");
    }
}
