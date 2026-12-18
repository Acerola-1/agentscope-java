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
package io.agentscope.harness.agent.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

@HarnessQuiescence
class HarnessContextUsageEstimationTest {

    @TempDir Path workspace;

    record RecordedRequest(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {}

    static final class ScriptedUsageModel implements Model {
        private final String modelName;
        private final int contextWindowSize;
        private final Queue<Flux<ChatResponse>> scriptedStreams = new ConcurrentLinkedQueue<>();
        private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();

        ScriptedUsageModel(String modelName, int contextWindowSize) {
            this.modelName = modelName;
            this.contextWindowSize = contextWindowSize;
        }

        void enqueue(ChatResponse... chunks) {
            scriptedStreams.add(Flux.fromArray(chunks));
        }

        void enqueueFlux(Flux<ChatResponse> stream) {
            scriptedStreams.add(stream);
        }

        List<RecordedRequest> requests() {
            return requests;
        }

        @Override
        public String getModelName() {
            return modelName;
        }

        @Override
        public int getContextWindowSize() {
            return contextWindowSize;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            requests.add(
                    new RecordedRequest(
                            messages == null ? List.of() : List.copyOf(messages),
                            tools == null ? List.of() : List.copyOf(tools),
                            options));
            Flux<ChatResponse> next = scriptedStreams.poll();
            if (next == null) {
                return Flux.error(new IllegalStateException("No scripted model response enqueued"));
            }
            return next;
        }
    }

    static final class LookupTool {
        private final String output;

        LookupTool(String output) {
            this.output = output;
        }

        @Tool(name = "lookup", description = "Lookup item details")
        public String lookup(@ToolParam(name = "key", description = "Lookup key") String key) {
            return output;
        }
    }

    @Test
    void harnessAgentPathReproducesToolIterationAndNextTurnUsageReuse() throws Exception {
        Files.createDirectories(workspace);
        // Msg name "system" (6 chars -> 3) -> msg header 15 + block header (12 + 2 + 3) = 32.
        // 4920 chars -> ceil(4920 / 2.5) = 1968 -> total tool result cost = 2000 tokens.
        String toolOutput = "x".repeat(4920);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new LookupTool(toolOutput));

        ScriptedUsageModel model = new ScriptedUsageModel("offline-usage-model", 100_000);
        Map<String, Object> callArgs = Map.of("key", "item-1");
        String rawArgs = JsonUtils.getJsonCodec().toJson(callArgs);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("tc-1")
                        .name("lookup")
                        .input(callArgs)
                        .content(rawArgs)
                        .build();

        model.enqueue(
                ChatResponse.builder()
                        .id("resp-1")
                        .content(List.of(toolCall))
                        .usage(new ChatUsage(8_500, 200, 3_000, 500, 0, 0, 0.1))
                        .finishReason("tool_use")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-2")
                        .content(List.of(TextBlock.builder().text("Found item-1.").build()))
                        .usage(new ChatUsage(10_800, 100, 0, 0, 0, 0, 0.1))
                        .finishReason("stop")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-3")
                        .content(List.of(TextBlock.builder().text("Acknowledged.").build()))
                        .usage(new ChatUsage(10_960, 20, 0, 0, 0, 0, 0.1))
                        .finishReason("stop")
                        .build());

        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);
        RuntimeContext firstTurnCtx =
                RuntimeContext.builder().userId("user-1").sessionId("session-1").build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("usage-agent")
                        .sysPrompt("Be concise.")
                        .model(model)
                        .toolkit(toolkit)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .contextPolicy(policy)
                        .build()) {
            Msg firstTurnUser = Msg.builder().role(MsgRole.USER).textContent("Find item-1").build();
            Msg firstReply = agent.call(firstTurnUser, firstTurnCtx).block(Duration.ofSeconds(20));
            assertNotNull(firstReply);
            assertEquals("Found item-1.", firstReply.getTextContent());

            // Fresh RuntimeContext for the same (userId, sessionId) exercises cross-call lookup.
            RuntimeContext secondTurnCtx =
                    RuntimeContext.builder().userId("user-1").sessionId("session-1").build();
            // 70 chars -> ceil(70 / 2.5) = 28; + 12 header (null name) = 40 tokens.
            Msg secondTurnUser =
                    Msg.builder().role(MsgRole.USER).textContent("b".repeat(70)).build();
            Msg secondReply =
                    agent.call(secondTurnUser, secondTurnCtx).block(Duration.ofSeconds(20));
            assertNotNull(secondReply);
            assertEquals("Acknowledged.", secondReply.getTextContent());
        }

        assertEquals(3, model.requests().size());
        assertEquals(3, manifests.size());

        // Cold start on first call uses local estimator.
        assertEquals("mixed-text-2.5chars-media-2048-v1", manifests.get(0).countingMethod());
        assertFalse(manifests.get(0).exact());

        // Tool iteration reuses verified input (8500) + replayed output (200) + L(toolResult=2000).
        assertEquals(
                "usage-replay-v1",
                manifests.get(1).countingMethod(),
                "Tool iteration should reuse single-call usage when prefix and output match");
        assertFalse(manifests.get(1).exact());
        assertEquals(10_700L, manifests.get(1).estimatedInputTokens());

        // Next user turn replaces old sample with 10800 + 100 + L(user2=40) = 10940.
        assertEquals(
                "usage-replay-v1",
                manifests.get(2).countingMethod(),
                "Next turn should replace old sample and reuse latest call usage");
        assertFalse(manifests.get(2).exact());
        assertEquals(10_940L, manifests.get(2).estimatedInputTokens());
    }

    @Test
    void coldStartUsesApproximateEstimatorWithoutPriorUsage() throws Exception {
        Files.createDirectories(workspace);
        ScriptedUsageModel model = new ScriptedUsageModel("cold-model", 100_000);
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-1")
                        .content(List.of(TextBlock.builder().text("hi").build()))
                        .usage(new ChatUsage(5_000, 10, 0.1))
                        .finishReason("stop")
                        .build());
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("cold-agent")
                        .model(model)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .contextPolicy(policy)
                        .build()) {
            agent.call(
                            Msg.builder().role(MsgRole.USER).textContent("hello").build(),
                            RuntimeContext.builder().userId("u1").sessionId("s1").build())
                    .block(Duration.ofSeconds(20));
        }

        assertEquals(1, manifests.size());
        assertEquals("mixed-text-2.5chars-media-2048-v1", manifests.get(0).countingMethod());
        assertFalse(manifests.get(0).exact());
        long expectedLocal =
                ContextTokenEstimator.approximate()
                        .estimate(
                                new io.agentscope.core.middleware.ModelCallInput(
                                        model.requests().get(0).messages(),
                                        model.requests().get(0).tools(),
                                        model.requests().get(0).options(),
                                        model))
                        .tokens();
        assertEquals(expectedLocal, manifests.get(0).estimatedInputTokens());
    }

    @Test
    void missingUsageFallsBackToApproximateEstimator() throws Exception {
        Files.createDirectories(workspace);
        ScriptedUsageModel model = new ScriptedUsageModel("missing-usage-model", 100_000);
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-1")
                        .content(List.of(TextBlock.builder().text("first").build()))
                        .usage(null)
                        .finishReason("stop")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-2")
                        .content(List.of(TextBlock.builder().text("second").build()))
                        .usage(null)
                        .finishReason("stop")
                        .build());
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);
        RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("missing-usage-agent")
                        .model(model)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .contextPolicy(policy)
                        .build()) {
            agent.call(Msg.builder().role(MsgRole.USER).textContent("one").build(), ctx)
                    .block(Duration.ofSeconds(20));
            agent.call(Msg.builder().role(MsgRole.USER).textContent("two").build(), ctx)
                    .block(Duration.ofSeconds(20));
        }

        assertEquals(2, manifests.size());
        for (int i = 0; i < 2; i++) {
            assertEquals("mixed-text-2.5chars-media-2048-v1", manifests.get(i).countingMethod());
            assertFalse(manifests.get(i).exact());
            long expectedLocal =
                    ContextTokenEstimator.approximate()
                            .estimate(
                                    new io.agentscope.core.middleware.ModelCallInput(
                                            model.requests().get(i).messages(),
                                            model.requests().get(i).tools(),
                                            model.requests().get(i).options(),
                                            model))
                            .tokens();
            assertEquals(expectedLocal, manifests.get(i).estimatedInputTokens());
        }
    }

    @Test
    void customEstimatorRetainsCustomCountMethodAndExactFlag() throws Exception {
        Files.createDirectories(workspace);
        ScriptedUsageModel model = new ScriptedUsageModel("custom-model", 100_000);
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-1")
                        .content(List.of(TextBlock.builder().text("first").build()))
                        .usage(new ChatUsage(9_999, 500, 0.1))
                        .finishReason("stop")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-2")
                        .content(List.of(TextBlock.builder().text("second").build()))
                        .usage(new ChatUsage(9_999, 500, 0.1))
                        .finishReason("stop")
                        .build());

        ContextTokenEstimator custom =
                input ->
                        new ContextTokenEstimator.Estimate(
                                42L * input.messages().size() + input.tools().size(),
                                "custom-exact-v9",
                                true);
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy = new ContextPolicy(0, 0, 0, custom, manifests::add);
        RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("custom-est-agent")
                        .model(model)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .contextPolicy(policy)
                        .build()) {
            agent.call(Msg.builder().role(MsgRole.USER).textContent("one").build(), ctx)
                    .block(Duration.ofSeconds(20));
            agent.call(Msg.builder().role(MsgRole.USER).textContent("two").build(), ctx)
                    .block(Duration.ofSeconds(20));
        }

        assertEquals(2, manifests.size());
        for (int i = 0; i < 2; i++) {
            assertEquals("custom-exact-v9", manifests.get(i).countingMethod());
            assertTrue(manifests.get(i).exact());
            long expected =
                    custom.estimate(
                                    new io.agentscope.core.middleware.ModelCallInput(
                                            model.requests().get(i).messages(),
                                            model.requests().get(i).tools(),
                                            model.requests().get(i).options(),
                                            model))
                            .tokens();
            assertEquals(expected, manifests.get(i).estimatedInputTokens());
        }
    }

    @Test
    void callAndStreamEventsParityAcrossToolLoopAndNextTurn() throws Exception {
        var callOutcome = runTwoTurnToolSession(false, workspace.resolve("ws-call"));
        var streamOutcome = runTwoTurnToolSession(true, workspace.resolve("ws-strm"));

        assertEquals(3, callOutcome.modelRequests());
        assertEquals(3, streamOutcome.modelRequests());
        assertEquals(callOutcome.firstReplyText(), streamOutcome.firstReplyText());
        assertEquals(callOutcome.secondReplyText(), streamOutcome.secondReplyText());
        assertEquals(callOutcome.totalActualInputTokens(), streamOutcome.totalActualInputTokens());

        assertEquals(3, callOutcome.manifests().size());
        assertEquals(3, streamOutcome.manifests().size());
        for (int i = 0; i < 3; i++) {
            ContextManifest cm = callOutcome.manifests().get(i);
            ContextManifest sm = streamOutcome.manifests().get(i);
            assertEquals(cm.countingMethod(), sm.countingMethod());
            assertEquals(cm.estimatedInputTokens(), sm.estimatedInputTokens());
            assertEquals(cm.inputLimit(), sm.inputLimit());
            assertEquals(cm.validation(), sm.validation());
            assertEquals(cm.exact(), sm.exact());
        }

        assertEquals(
                "mixed-text-2.5chars-media-2048-v1",
                callOutcome.manifests().get(0).countingMethod());
        assertEquals("usage-replay-v1", callOutcome.manifests().get(1).countingMethod());
        assertEquals("usage-replay-v1", callOutcome.manifests().get(2).countingMethod());
        assertEquals(10_700L, callOutcome.manifests().get(1).estimatedInputTokens());
        assertEquals(10_940L, callOutcome.manifests().get(2).estimatedInputTokens());

        // Calibrated error on calls 2 & 3 vs server actual (10800 and 10960) is smaller than local.
        assertTrue(Math.abs(10_700L - 10_800L) < Math.abs(callOutcome.localEstimate2() - 10_800L));
        assertTrue(Math.abs(10_940L - 10_960L) < Math.abs(callOutcome.localEstimate3() - 10_960L));
    }

    private record ParityOutcome(
            int modelRequests,
            String firstReplyText,
            String secondReplyText,
            long totalActualInputTokens,
            List<ContextManifest> manifests,
            long localEstimate2,
            long localEstimate3) {}

    private static ParityOutcome runTwoTurnToolSession(boolean useStreamEvents, Path ws)
            throws Exception {
        Files.createDirectories(ws);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new LookupTool("x".repeat(4920)));
        ScriptedUsageModel model = new ScriptedUsageModel("parity-model", 100_000);
        Map<String, Object> callArgs = Map.of("key", "item-1");
        String rawArgs = JsonUtils.getJsonCodec().toJson(callArgs);
        ToolUseBlock toolCall =
                ToolUseBlock.builder()
                        .id("tc-1")
                        .name("lookup")
                        .input(callArgs)
                        .content(rawArgs)
                        .build();
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-1")
                        .content(List.of(toolCall))
                        .usage(new ChatUsage(8_500, 200, 3_000, 500, 0, 0, 0.1))
                        .finishReason("tool_use")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-2")
                        .content(List.of(TextBlock.builder().text("Found item-1.").build()))
                        .usage(new ChatUsage(10_800, 100, 0, 0, 0, 0, 0.1))
                        .finishReason("stop")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("resp-3")
                        .content(List.of(TextBlock.builder().text("Acknowledged.").build()))
                        .usage(new ChatUsage(10_960, 20, 0, 0, 0, 0, 0.1))
                        .finishReason("stop")
                        .build());

        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);
        Msg firstUser = Msg.builder().role(MsgRole.USER).textContent("Find item-1").build();
        Msg secondUser = Msg.builder().role(MsgRole.USER).textContent("b".repeat(70)).build();

        String reply1;
        String reply2;
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("parity-agent")
                        .sysPrompt("Be concise.")
                        .model(model)
                        .toolkit(toolkit)
                        .workspace(ws)
                        .stateStore(new InMemoryAgentStateStore())
                        .contextPolicy(policy)
                        .build()) {
            RuntimeContext c1 = RuntimeContext.builder().userId("u1").sessionId("s-parity").build();
            RuntimeContext c2 = RuntimeContext.builder().userId("u1").sessionId("s-parity").build();
            if (!useStreamEvents) {
                reply1 = agent.call(firstUser, c1).block(Duration.ofSeconds(20)).getTextContent();
                reply2 = agent.call(secondUser, c2).block(Duration.ofSeconds(20)).getTextContent();
            } else {
                var events1 =
                        agent.streamEvents(firstUser, c1)
                                .collectList()
                                .block(Duration.ofSeconds(20));
                var events2 =
                        agent.streamEvents(secondUser, c2)
                                .collectList()
                                .block(Duration.ofSeconds(20));
                reply1 =
                        events1.stream()
                                .filter(io.agentscope.core.event.AgentResultEvent.class::isInstance)
                                .map(io.agentscope.core.event.AgentResultEvent.class::cast)
                                .findFirst()
                                .map(e -> e.getResult().getTextContent())
                                .orElse("");
                reply2 =
                        events2.stream()
                                .filter(io.agentscope.core.event.AgentResultEvent.class::isInstance)
                                .map(io.agentscope.core.event.AgentResultEvent.class::cast)
                                .findFirst()
                                .map(e -> e.getResult().getTextContent())
                                .orElse("");
            }
        }

        long local2 =
                ContextTokenEstimator.approximate()
                        .estimate(
                                new io.agentscope.core.middleware.ModelCallInput(
                                        model.requests().get(1).messages(),
                                        model.requests().get(1).tools(),
                                        model.requests().get(1).options(),
                                        model))
                        .tokens();
        long local3 =
                ContextTokenEstimator.approximate()
                        .estimate(
                                new io.agentscope.core.middleware.ModelCallInput(
                                        model.requests().get(2).messages(),
                                        model.requests().get(2).tools(),
                                        model.requests().get(2).options(),
                                        model))
                        .tokens();
        return new ParityOutcome(
                model.requests().size(),
                reply1,
                reply2,
                Stream.of(8_500L, 10_800L, 10_960L).mapToLong(Long::longValue).sum(),
                manifests,
                local2,
                local3);
    }
}
