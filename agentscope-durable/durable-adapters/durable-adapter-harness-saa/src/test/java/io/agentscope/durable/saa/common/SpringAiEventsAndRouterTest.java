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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.RunStepRef;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.ToolBinding;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;

class SpringAiEventsAndRouterTest {

    static final class SampleAnnotatedTools {
        @Tool(name = "delete_file", description = "Delete a file", requiresConfirmation = true)
        public String deleteFile(String path) {
            return "deleted:" + path;
        }

        @Tool(name = "read_file", description = "Read a file")
        public String readFile(String path) {
            return "read:" + path;
        }
    }

    @Test
    void validatesMessageToolAndInteractionEventsThroughProtocolAndProjection() {
        var session = new SessionKey("test", "s-1");
        var projection = new EventProjection(session);
        String turnId = "turn-1";
        String runId = "run-1";
        String stepId = "step-1";
        String messageId = SpringAiMessageEvents.messageId(turnId, 0);

        var started =
                SpringAiMessageEvents.messageStarted(
                        "live-1", 100L, runId, stepId, messageId, 1, 0);
        assertEquals("message.started", started.type());
        assertFalse(started.data().has("text"));

        var delta =
                SpringAiMessageEvents.messageDelta(
                        "live-2", 101L, runId, stepId, messageId, 1, 0, "Hel", "0");
        assertEquals("message.delta", delta.type());

        var thinkingDelta =
                SpringAiMessageEvents.thinkingDelta(
                        "live-3", 102L, runId, stepId, messageId, 1, 0, "hmm", "t0");
        assertEquals("thinking.delta", thinkingDelta.type());

        var argDelta =
                SpringAiMessageEvents.toolArgumentsDelta(
                        "live-4", 103L, runId, stepId, messageId, 1, 0, "c-1", "read_file", "{\"p");
        assertEquals("tool.arguments.delta", argDelta.type());

        var assistantAttempt1 =
                AssistantMessage.builder()
                        .parts(
                                List.of(
                                        new ReasoningPart(
                                                "secret thought",
                                                "",
                                                new OpaquePayload("p", "k", "opaque"),
                                                Map.of()),
                                        TextPart.of("Partial")))
                        .build();
        var assistantAttempt2 =
                AssistantMessage.builder().parts(List.of(TextPart.of("Final answer"))).build();

        var completed1 =
                SpringAiMessageEvents.messageCompleted(
                        "evt-1", runId, stepId, messageId, 1, 0, assistantAttempt1, false);
        var completed2 =
                SpringAiMessageEvents.messageCompleted(
                        "evt-2", runId, stepId, messageId, 2, 0, assistantAttempt2, false);

        var toolReq =
                SpringAiToolEvents.toolRequested(
                        "evt-3",
                        runId,
                        stepId,
                        "c-1",
                        "read_file",
                        DurableJson.value(Map.of("path", "a.txt")),
                        messageId);
        var toolRun = SpringAiToolEvents.toolRunning("evt-4", runId, stepId, "c-1");
        var toolDone =
                SpringAiToolEvents.toolOutcome(
                        "evt-5",
                        runId,
                        stepId,
                        "c-1",
                        "SUCCEEDED",
                        SpringAiToolResults.toPublicContent("ok"),
                        true,
                        new RunStepRef(runId, stepId));
        var intReq =
                SpringAiToolEvents.interactionRequested(
                        "evt-6",
                        runId,
                        stepId,
                        "int-1",
                        turnId,
                        "delete_file",
                        DurableJson.value(Map.of("path", "b.txt")));
        var intRes =
                SpringAiToolEvents.interactionResolved(
                        "evt-7",
                        runId,
                        stepId,
                        "int-1",
                        turnId,
                        "resolved",
                        "delete_file",
                        DurableJson.value(Map.of("path", "b.txt")));

        List<EventInput> durableEvents =
                List.of(completed1, completed2, toolReq, toolRun, toolDone, intReq, intRes);
        long seq = 1;
        for (var input : durableEvents) {
            var pub =
                    new PublicEvent(
                            "1",
                            input.eventId(),
                            session,
                            "main",
                            turnId,
                            input.runId(),
                            input.stepId(),
                            Long.toString(seq),
                            "cur-" + seq,
                            1000L + seq,
                            input.type(),
                            input.data());
            DurableProtocol.validate("event", pub);
            projection.accept(pub);
            seq++;
        }

        var projected = projection.value();
        var msgNode = projected.path("messages").path(messageId);
        assertEquals(2, msgNode.path("attempt").asLong());
        assertEquals("Final answer", msgNode.path("text").asText());

        String toolId = EventProjection.toolId("main", turnId, "c-1");
        var toolNode = projected.path("tools").path(toolId).path("data");
        assertEquals("SUCCEEDED", toolNode.path("status").asText());
        assertTrue(toolNode.path("applied").asBoolean());

        var intNode = projected.path("interactions").path("int-1");
        assertEquals("resolved", intNode.path("status").asText());
    }

    @Test
    void convertsToolBindingsDetectsConfirmationAndEnforcesLocalRecoveryDefaults() {
        var binding =
                new ToolBinding(
                        "sandbox.exec",
                        "v1",
                        "sandbox",
                        DurableJson.value(
                                Map.of(
                                        "name",
                                        "sandbox.exec",
                                        "description",
                                        "Run command",
                                        "parameters",
                                        Map.of("type", "object"))),
                        DurableJson.value(Map.of("sandboxId", "sb-1")));

        var router =
                new DurableToolRouter(
                        Map.of("sandbox.exec", "sandbox"),
                        Map.of("sandbox.exec", binding),
                        call -> "custom_confirm".equals(call.name()),
                        Map.of("read_file", LocalToolRecovery.Replay.SAFE));

        var bindingCallbacks = router.bindingCallbacks();
        assertEquals(1, bindingCallbacks.size());
        assertEquals("sandbox.exec", bindingCallbacks.get(0).getToolDefinition().name());
        assertThrows(DurableException.class, () -> bindingCallbacks.get(0).call("{}"));

        router.validateRoutedTools(bindingCallbacks);
        assertNotNull(
                router.toDurableToolCall(
                        new AssistantMessage.ToolCall(
                                "call-1", "function", "sandbox.exec", "{\"cmd\":\"ls\"}"),
                        new RunStepRef("run-1", "step-1")));

        var missingSchemaRouter =
                new DurableToolRouter(Map.of("missing.tool", "hands"), Map.of(), null, Map.of());
        var incompat =
                assertThrows(
                        DurableException.class,
                        () -> missingSchemaRouter.validateRoutedTools(List.of()));
        assertEquals(DurableException.Code.INCOMPATIBLE, incompat.code());

        var callbacks = ToolCallbacks.from(new SampleAnnotatedTools());
        assertTrue(
                router.requiresConfirmation(
                        new AssistantMessage.ToolCall("c1", "function", "delete_file", "{}"),
                        callbacks[0].getToolDefinition().name().equals("delete_file")
                                ? callbacks[0]
                                : callbacks[1]));
        assertTrue(
                router.requiresConfirmation(
                        new AssistantMessage.ToolCall("c2", "function", "custom_confirm", "{}"),
                        null));
        assertFalse(
                router.requiresConfirmation(
                        new AssistantMessage.ToolCall("c3", "function", "read_file", "{}"),
                        callbacks[0].getToolDefinition().name().equals("read_file")
                                ? callbacks[0]
                                : callbacks[1]));

        assertEquals(LocalToolRecovery.Replay.SAFE, router.replayPolicy("read_file"));
        assertEquals(LocalToolRecovery.Replay.NEVER, router.replayPolicy("delete_file"));

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new DurableToolRouter(
                                Map.of("sandbox.exec", "sandbox"),
                                Map.of("sandbox.exec", binding),
                                null,
                                Map.of("sandbox.exec", LocalToolRecovery.Replay.SAFE)));
    }
}
