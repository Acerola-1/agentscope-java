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
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.messages.ToolResponseMessage;

/**
 * Translates terminal Durable {@link ExecutionResult} payloads (including {@code mcp.result.v1},
 * {@code durable.batch.v1}, structured JSON/text, and failure/cancellation/denial states) into
 * Spring AI {@link ToolResponseMessage.ToolResponse} entries.
 */
public final class SpringAiToolResults {
    private static final int MAX_NESTING_DEPTH = 8;
    private static final int MAX_BATCH_SIZE = 128;

    private SpringAiToolResults() {}

    public static ToolResponseMessage.ToolResponse toToolResponse(
            String callId, String toolName, ExecutionResult result) {
        DurableJson.text(callId, "callId");
        DurableJson.text(toolName, "toolName");
        Objects.requireNonNull(result, "result");
        String data = formatResultData(callId, toolName, result, 0);
        return new ToolResponseMessage.ToolResponse(callId, toolName, data);
    }

    public static ToolResponseMessage.ToolResponse deniedResponse(
            String callId, String toolName, String reason) {
        String message =
                reason == null || reason.isBlank() ? "Tool execution denied by user" : reason;
        return new ToolResponseMessage.ToolResponse(
                callId, toolName, errorPayload("DENIED", message, null));
    }

    public static ToolResponseMessage.ToolResponse cancelledResponse(
            String callId, String toolName, String reason) {
        String message = reason == null || reason.isBlank() ? "Tool execution cancelled" : reason;
        return new ToolResponseMessage.ToolResponse(
                callId, toolName, errorPayload("CANCELLED", message, null));
    }

    public static ToolResponseMessage.ToolResponse failedResponse(
            String callId, String toolName, String reason) {
        String message = reason == null || reason.isBlank() ? "Tool execution failed" : reason;
        return new ToolResponseMessage.ToolResponse(
                callId, toolName, errorPayload("FAILED", message, null));
    }

    public static List<DurableMessages.Content> toPublicContent(String responseData) {
        return List.of(new DurableMessages.Text(responseData == null ? "" : responseData));
    }

    private static String formatResultData(
            String callId, String toolName, ExecutionResult result, int depth) {
        if (depth > MAX_NESTING_DEPTH) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Nested result depth exceeded");
        }
        if (!result.state().terminal()) {
            throw new DurableException(
                    DurableException.Code.INVALID,
                    "Terminal ExecutionResult required but got " + result.state());
        }
        JsonNode value = result.result();
        if (value != null && "mcp.result.v1".equals(value.path("format").asText())) {
            JsonNode raw = value.get("result");
            if (raw == null || raw.isMissingNode()) {
                throw new DurableException(
                        DurableException.Code.INVALID, "Missing mcp.result.v1 result payload");
            }
            if (result.state() == ExecutionState.SUCCEEDED
                    && (result.error() == null || result.error().isBlank())) {
                return raw.toString();
            }
            return errorPayload(
                    result.state().name(), defaultError(result.state(), result.error()), raw);
        }
        if (value != null && "durable.batch.v1".equals(value.path("format").asText())) {
            JsonNode results = value.path("results");
            if (!results.isArray() || results.size() > MAX_BATCH_SIZE) {
                throw new DurableException(DurableException.Code.INVALID, "Invalid batch result");
            }
            var entries = new ArrayList<Map<String, Object>>(results.size());
            for (JsonNode entry : results) {
                String childCallId = entry.path("callId").asText(null);
                if (childCallId == null || childCallId.isBlank()) {
                    throw new DurableException(
                            DurableException.Code.INVALID, "Batch entry missing callId");
                }
                String childName = entry.path("name").asText(toolName);
                JsonNode childResultNode = entry.get("result");
                if (childResultNode == null || childResultNode.isMissingNode()) {
                    throw new DurableException(
                            DurableException.Code.INVALID, "Batch entry missing result");
                }
                ExecutionResult childResult =
                        DurableJson.convert(childResultNode, ExecutionResult.class);
                String childData = formatResultData(childCallId, childName, childResult, depth + 1);
                var item = new LinkedHashMap<String, Object>();
                item.put("callId", childCallId);
                item.put("name", childName);
                item.put("state", childResult.state().name());
                if (childResult.error() != null) {
                    item.put("error", childResult.error());
                }
                item.put("responseData", childData);
                entries.add(item);
            }
            var batch = new LinkedHashMap<String, Object>();
            batch.put("format", "durable.batch.v1");
            batch.put("status", result.state().name());
            if (result.error() != null && !result.error().isBlank()) {
                batch.put("error", result.error());
            }
            batch.put("results", entries);
            return DurableJson.value(batch).toString();
        }
        if (result.state() == ExecutionState.SUCCEEDED) {
            if (result.error() != null && !result.error().isBlank()) {
                return errorPayload("FAILED", result.error(), value);
            }
            if (value == null || value.isNull()) {
                return "";
            }
            return value.isTextual() ? value.asText() : value.toString();
        }
        return errorPayload(
                result.state().name(), defaultError(result.state(), result.error()), value);
    }

    private static String defaultError(ExecutionState state, String error) {
        if (error != null && !error.isBlank()) {
            return error;
        }
        return switch (state) {
            case DENIED -> "Tool execution denied";
            case CANCELLED -> "Tool execution cancelled";
            default -> "Tool execution failed";
        };
    }

    private static String errorPayload(String status, String error, JsonNode value) {
        var map = new LinkedHashMap<String, Object>();
        map.put("status", status);
        map.put("error", error);
        if (value != null && !value.isNull()) {
            map.put("result", value);
        }
        return DurableJson.value(map).toString();
    }
}
