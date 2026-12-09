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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.LiveEventInput;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;

/**
 * Emits protocol-compliant public {@link EventInput} and best-effort {@link LiveEventInput}
 * records for Spring AI message streams and completions, maintaining deterministic logical message
 * identities and monotonic attempt/revision counters.
 */
public final class SpringAiMessageEvents {
    private SpringAiMessageEvents() {}

    public static String messageId(String turnId, int iteration) {
        DurableJson.text(turnId, "turnId");
        return "message:" + DurableJson.hash(List.of(turnId, "reasoning", iteration));
    }

    public static LiveEventInput messageStarted(
            String eventId,
            long occurredAt,
            String runId,
            String stepId,
            String messageId,
            long attempt,
            long revision) {
        var data =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "messageId",
                                        DurableJson.text(messageId, "messageId"),
                                        "attempt",
                                        attempt,
                                        "revision",
                                        revision));
        return new LiveEventInput(eventId, occurredAt, "message.started", data, runId, stepId);
    }

    public static LiveEventInput messageDelta(
            String eventId,
            long occurredAt,
            String runId,
            String stepId,
            String messageId,
            long attempt,
            long revision,
            String text,
            String blockId) {
        var data = basePayload(messageId, attempt, revision, text);
        if (blockId != null && !blockId.isBlank()) {
            data.put("blockId", blockId);
        }
        return new LiveEventInput(eventId, occurredAt, "message.delta", data, runId, stepId);
    }

    public static LiveEventInput thinkingDelta(
            String eventId,
            long occurredAt,
            String runId,
            String stepId,
            String messageId,
            long attempt,
            long revision,
            String text,
            String blockId) {
        var data = basePayload(messageId, attempt, revision, text);
        if (blockId != null && !blockId.isBlank()) {
            data.put("blockId", blockId);
        }
        return new LiveEventInput(eventId, occurredAt, "thinking.delta", data, runId, stepId);
    }

    public static LiveEventInput toolArgumentsDelta(
            String eventId,
            long occurredAt,
            String runId,
            String stepId,
            String messageId,
            long attempt,
            long revision,
            String toolCallId,
            String name,
            String text) {
        var data = basePayload(messageId, attempt, revision, text);
        if (toolCallId != null && !toolCallId.isBlank()) {
            data.put("toolCallId", toolCallId);
        }
        if (name != null && !name.isBlank()) {
            data.put("name", name);
        }
        return new LiveEventInput(eventId, occurredAt, "tool.arguments.delta", data, runId, stepId);
    }

    public static EventInput messageCompleted(
            String eventId,
            String runId,
            String stepId,
            String messageId,
            long attempt,
            long revision,
            AssistantMessage assistant,
            boolean saveThinking) {
        Objects.requireNonNull(assistant, "assistant");
        var publicMessage = SpringAiMessages.toPublicMessage(assistant, messageId, saveThinking);
        var data =
                basePayload(messageId, attempt, revision, SpringAiMessages.extractText(assistant));
        data.set("message", DurableJson.value(publicMessage));
        return new EventInput(eventId, "message.completed", data, runId, stepId);
    }

    private static ObjectNode basePayload(
            String messageId, long attempt, long revision, String text) {
        return (ObjectNode)
                DurableJson.value(
                        Map.of(
                                "messageId",
                                DurableJson.text(messageId, "messageId"),
                                "attempt",
                                attempt,
                                "revision",
                                revision,
                                "text",
                                text == null ? "" : text));
    }
}
