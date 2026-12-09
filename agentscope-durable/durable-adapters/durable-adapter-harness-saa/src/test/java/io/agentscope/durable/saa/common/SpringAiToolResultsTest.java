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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SpringAiToolResultsTest {

    @Test
    void convertsSucceededTextJsonAndMcpResults() {
        var textResponse =
                SpringAiToolResults.toToolResponse(
                        "call-1",
                        "echo",
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED, null, DurableJson.value("ok"), null));
        assertEquals("call-1", textResponse.id());
        assertEquals("echo", textResponse.name());
        assertEquals("ok", textResponse.responseData());

        var jsonResponse =
                SpringAiToolResults.toToolResponse(
                        "call-2",
                        "lookup",
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                null,
                                DurableJson.value(Map.of("count", 3)),
                                null));
        assertEquals("{\"count\":3}", jsonResponse.responseData());

        var mcpPayload =
                Map.of(
                        "format",
                        "mcp.result.v1",
                        "result",
                        Map.of(
                                "content",
                                List.of(Map.of("type", "text", "text", "mcp-ok")),
                                "isError",
                                false));
        var mcpResponse =
                SpringAiToolResults.toToolResponse(
                        "call-3",
                        "mcp.tool",
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                null,
                                DurableJson.value(mcpPayload),
                                null));
        var parsedMcp = DurableJson.parse(mcpResponse.responseData());
        assertEquals("mcp-ok", parsedMcp.path("content").get(0).path("text").asText());
        assertEquals(false, parsedMcp.path("isError").asBoolean());
    }

    @Test
    void convertsBatchAndTerminalErrorStatesTruthfully() {
        var batch =
                Map.of(
                        "format",
                        "durable.batch.v1",
                        "results",
                        List.of(
                                Map.of(
                                        "callId",
                                        "sub-1",
                                        "name",
                                        "stepA",
                                        "result",
                                        new ExecutionResult(
                                                ExecutionState.SUCCEEDED,
                                                null,
                                                DurableJson.value("done"),
                                                null)),
                                Map.of(
                                        "callId",
                                        "sub-2",
                                        "name",
                                        "stepB",
                                        "result",
                                        new ExecutionResult(
                                                ExecutionState.FAILED, null, null, "boom"))));
        var batchResponse =
                SpringAiToolResults.toToolResponse(
                        "call-b",
                        "batch",
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED, null, DurableJson.value(batch), null));
        var parsedBatch = DurableJson.parse(batchResponse.responseData());
        assertEquals("durable.batch.v1", parsedBatch.path("format").asText());
        assertEquals(2, parsedBatch.path("results").size());
        assertEquals("SUCCEEDED", parsedBatch.path("results").get(0).path("state").asText());
        assertEquals("FAILED", parsedBatch.path("results").get(1).path("state").asText());

        for (ExecutionState state :
                new ExecutionState[] {
                    ExecutionState.FAILED, ExecutionState.CANCELLED, ExecutionState.DENIED
                }) {
            var response =
                    SpringAiToolResults.toToolResponse(
                            "call-err",
                            "danger",
                            new ExecutionResult(state, null, null, "reason-" + state.name()));
            var node = DurableJson.parse(response.responseData());
            assertEquals(state.name(), node.path("status").asText());
            assertTrue(node.path("error").asText().contains(state.name()));
        }
    }

    @Test
    void rejectsNonTerminalOversizedBatchAndExcessiveNesting() {
        var nonTerminal =
                assertThrows(
                        DurableException.class,
                        () ->
                                SpringAiToolResults.toToolResponse(
                                        "c",
                                        "t",
                                        new ExecutionResult(
                                                ExecutionState.RUNNING, null, null, null)));
        assertEquals(DurableException.Code.INVALID, nonTerminal.code());

        var oversized = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 129; i++) {
            oversized.add(
                    Map.of(
                            "callId",
                            "c-" + i,
                            "result",
                            new ExecutionResult(
                                    ExecutionState.SUCCEEDED, null, DurableJson.value("x"), null)));
        }
        var batchError =
                assertThrows(
                        DurableException.class,
                        () ->
                                SpringAiToolResults.toToolResponse(
                                        "c",
                                        "b",
                                        new ExecutionResult(
                                                ExecutionState.SUCCEEDED,
                                                null,
                                                DurableJson.value(
                                                        Map.of(
                                                                "format",
                                                                "durable.batch.v1",
                                                                "results",
                                                                oversized)),
                                                null)));
        assertEquals(DurableException.Code.INVALID, batchError.code());

        ExecutionResult deep =
                new ExecutionResult(
                        ExecutionState.SUCCEEDED, null, DurableJson.value("leaf"), null);
        for (int i = 0; i < 10; i++) {
            deep =
                    new ExecutionResult(
                            ExecutionState.SUCCEEDED,
                            null,
                            DurableJson.value(
                                    Map.of(
                                            "format",
                                            "durable.batch.v1",
                                            "results",
                                            List.of(Map.of("callId", "d-" + i, "result", deep)))),
                            null);
        }
        ExecutionResult root = deep;
        var depthError =
                assertThrows(
                        DurableException.class,
                        () -> SpringAiToolResults.toToolResponse("c", "deep", root));
        assertEquals(DurableException.Code.INVALID, depthError.code());
    }
}
