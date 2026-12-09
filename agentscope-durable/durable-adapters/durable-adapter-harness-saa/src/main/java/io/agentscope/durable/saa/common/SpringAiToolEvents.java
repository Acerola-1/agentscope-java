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
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.RunStepRef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Emits schema-valid {@code tool.call.updated}, {@code interaction.requested}, and {@code
 * interaction.resolved} events matching {@code protocol/schema.json}.
 */
public final class SpringAiToolEvents {
    private SpringAiToolEvents() {}

    public static EventInput toolRequested(
            String eventId,
            String runId,
            String stepId,
            String callId,
            String name,
            JsonNode arguments,
            String messageId) {
        var data = baseUpdate(callId, "REQUESTED");
        data.put("name", DurableJson.text(name, "tool name"));
        data.set("arguments", DurableJson.copy(arguments));
        if (messageId != null && !messageId.isBlank()) {
            data.put("messageId", messageId);
        }
        return new EventInput(eventId, "tool.call.updated", data, runId, stepId);
    }

    public static EventInput toolWaiting(
            String eventId, String runId, String stepId, String callId, String reason) {
        var data = baseUpdate(callId, "WAITING");
        if (reason != null && !reason.isBlank()) {
            data.put("reason", reason);
        }
        return new EventInput(eventId, "tool.call.updated", data, runId, stepId);
    }

    public static EventInput toolRunning(
            String eventId, String runId, String stepId, String callId) {
        return new EventInput(
                eventId, "tool.call.updated", baseUpdate(callId, "RUNNING"), runId, stepId);
    }

    public static EventInput toolOutcome(
            String eventId,
            String runId,
            String stepId,
            String callId,
            String status,
            List<DurableMessages.Content> content,
            boolean applied,
            RunStepRef appliedAt) {
        var data = baseUpdate(callId, status);
        if (content != null) {
            data.set(
                    "content",
                    DurableJson.value(new DurableMessages.Input("1", content)).get("content"));
        }
        if (applied) {
            data.put("applied", true);
            if (appliedAt != null) {
                data.set("appliedAt", DurableJson.value(appliedAt));
            }
        }
        return new EventInput(eventId, "tool.call.updated", data, runId, stepId);
    }

    public static EventInput toolUnknown(
            String eventId, String runId, String stepId, String callId, String reason) {
        var data = baseUpdate(callId, "UNKNOWN");
        if (reason != null && !reason.isBlank()) {
            data.put("reason", reason);
        }
        return new EventInput(eventId, "tool.call.updated", data, runId, stepId);
    }

    public static EventInput interactionRequested(
            String eventId,
            String runId,
            String stepId,
            String interactionId,
            String turnId,
            String toolName,
            JsonNode arguments) {
        return interactionEvent(
                eventId,
                "interaction.requested",
                runId,
                stepId,
                interactionId,
                turnId,
                "pending",
                toolName,
                arguments);
    }

    public static EventInput interactionResolved(
            String eventId,
            String runId,
            String stepId,
            String interactionId,
            String turnId,
            String status,
            String toolName,
            JsonNode arguments) {
        return interactionEvent(
                eventId,
                "interaction.resolved",
                runId,
                stepId,
                interactionId,
                turnId,
                status,
                toolName,
                arguments);
    }

    private static EventInput interactionEvent(
            String eventId,
            String eventType,
            String runId,
            String stepId,
            String interactionId,
            String turnId,
            String status,
            String toolName,
            JsonNode arguments) {
        var call = new LinkedHashMap<String, Object>();
        call.put("name", DurableJson.text(toolName, "tool name"));
        call.put("arguments", DurableJson.copy(arguments));
        var payload = new LinkedHashMap<String, Object>();
        payload.put("id", DurableJson.text(interactionId, "interactionId"));
        payload.put("requestId", interactionId);
        payload.put("turnId", DurableJson.text(turnId, "turnId"));
        payload.put("key", "interaction:" + interactionId);
        payload.put("kind", "confirmation");
        payload.put("status", DurableJson.text(status, "interaction status"));
        payload.put("automatic", false);
        payload.put("call", call);
        return new EventInput(eventId, eventType, DurableJson.value(payload), runId, stepId);
    }

    private static ObjectNode baseUpdate(String callId, String status) {
        return (ObjectNode)
                DurableJson.value(
                        Map.of(
                                "callId",
                                DurableJson.text(callId, "callId"),
                                "status",
                                DurableJson.text(status, "tool status")));
    }
}
