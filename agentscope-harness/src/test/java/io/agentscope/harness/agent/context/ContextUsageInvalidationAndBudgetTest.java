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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ThinkingBlockStartEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer.Purpose;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.ToolResultEvictionMiddleware;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@HarnessQuiescence
class ContextUsageInvalidationAndBudgetTest {

    @TempDir Path tempDir;

    enum InvalidationCase {
        SAME_NAME_DIFFERENT_ROUTE,
        TOOL_ADDED,
        TOOL_REMOVED,
        TOOL_REORDERED,
        SAME_NAME_SCHEMA_CHANGED,
        SYSTEM_REWRITTEN,
        SAME_ID_SAME_LENGTH_CONTENT_REPLACED,
        STRUCTURED_OUTPUT_CHANGED,
        PROJECTION_CHANGED,
        UNVERIFIABLE_MEDIA_IMAGE_URL,
        UNVERIFIABLE_MEDIA_DOCUMENT_URL,
        UNVERIFIABLE_MEDIA_UNKNOWN_SOURCE
    }

    private static final class UnknownSource extends Source {}

    private static Agent testAgent(String agentId, String name) {
        return new AgentBase(name, null, List.of(), agentId) {
            @Override
            public Mono<Msg> doCall(List<Msg> msgs) {
                return Mono.empty();
            }

            @Override
            public Mono<Msg> handleInterrupt(
                    io.agentscope.core.interruption.InterruptContext interruptContext,
                    Msg... originalArgs) {
                return Mono.empty();
            }
        };
    }

    private static Model testModel(String name, int windowSize) {
        return new Model() {
            @Override
            public String getModelName() {
                return name;
            }

            @Override
            public int getContextWindowSize() {
                return windowSize;
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.empty();
            }
        };
    }

    private static ToolSchema tool(String name, String description, String paramName) {
        return ToolSchema.builder()
                .name(name)
                .description(description)
                .parameters(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(paramName, Map.of("type", "string"))))
                .build();
    }

    @ParameterizedTest
    @EnumSource(InvalidationCase.class)
    void invalidationCasesFallbackToExactLocalEstimator(InvalidationCase testCase) {
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextUsageTracker tracker = new ContextUsageTracker();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        policy,
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        tracker);
        Agent agent = testAgent("inv-agent", "agent");
        Model model1 = testModel("shared-model", 100_000);
        Model model2SameName = testModel("shared-model", 100_000);

        ToolSchema toolA = tool("alpha", "First tool", "q");
        ToolSchema toolB = tool("beta", "Second tool", "k");
        ToolSchema toolBChanged = tool("beta", "Updated schema description", "k2");

        GenerateOptions baseOptions =
                GenerateOptions.builder()
                        .responseFormat(
                                ResponseFormat.builder()
                                        .type("json_schema")
                                        .jsonSchema(
                                                JsonSchema.builder()
                                                        .name("Out")
                                                        .schema(Map.of("type", "object"))
                                                        .build())
                                        .build())
                        .executionConfig(
                                ExecutionConfig.builder().timeout(Duration.ofSeconds(10)).build())
                        .build();

        Msg sysMsg = Msg.builder().id("sys-1").role(MsgRole.SYSTEM).textContent("System A").build();
        Msg userMsg =
                Msg.builder().id("msg-1").role(MsgRole.USER).textContent("alpha12345").build();

        List<Msg> call1History;
        if (testCase == InvalidationCase.UNVERIFIABLE_MEDIA_IMAGE_URL) {
            call1History =
                    List.of(
                            sysMsg,
                            Msg.builder()
                                    .id("img-1")
                                    .role(MsgRole.USER)
                                    .content(
                                            List.of(
                                                    ImageBlock.builder()
                                                            .source(
                                                                    URLSource.builder()
                                                                            .url(
                                                                                    "file:///nonexistent/sentinel.png")
                                                                            .build())
                                                            .build()))
                                    .build());
        } else if (testCase == InvalidationCase.UNVERIFIABLE_MEDIA_DOCUMENT_URL) {
            call1History =
                    List.of(
                            sysMsg,
                            Msg.builder()
                                    .id("doc-1")
                                    .role(MsgRole.USER)
                                    .content(
                                            List.of(
                                                    DocumentBlock.builder()
                                                            .name("spec.pdf")
                                                            .source(
                                                                    URLSource.builder()
                                                                            .url(
                                                                                    "https://example.com/spec.pdf")
                                                                            .build())
                                                            .build()))
                                    .build());
        } else if (testCase == InvalidationCase.UNVERIFIABLE_MEDIA_UNKNOWN_SOURCE) {
            call1History =
                    List.of(
                            sysMsg,
                            Msg.builder()
                                    .id("unk-1")
                                    .role(MsgRole.USER)
                                    .content(
                                            List.of(
                                                    ImageBlock.builder()
                                                            .source(new UnknownSource())
                                                            .build()))
                                    .build());
        } else {
            call1History = List.of(sysMsg, userMsg);
        }

        AgentState state1 = AgentState.builder().context(call1History).build();
        if (testCase == InvalidationCase.PROJECTION_CHANGED) {
            state1.getPlanModeContext().setPlanActive(true);
            state1.getPlanModeContext().setCurrentPlanFile("plan-v1.md");
        }
        RuntimeContext rc1 =
                RuntimeContext.builder()
                        .userId("u1")
                        .sessionId("s-" + testCase)
                        .agentState(state1)
                        .build();
        ModelCallInput input1 =
                new ModelCallInput(call1History, List.of(toolA, toolB), baseOptions, model1);
        runStreamCall(
                builder,
                agent,
                rc1,
                input1,
                "call-1",
                List.of(
                        new ModelCallStartEvent("call-1"),
                        new TextBlockStartEvent("call-1", "t"),
                        new TextBlockDeltaEvent("call-1", "t", "reply1"),
                        new TextBlockEndEvent("call-1", "t"),
                        new ModelCallEndEvent("call-1", new ChatUsage(8_500, 100, 0.1))));

        // Now construct Call 2 with the invalidation condition.
        List<Msg> call2History =
                switch (testCase) {
                    case SYSTEM_REWRITTEN ->
                            List.of(
                                    Msg.builder()
                                            .id("sys-1")
                                            .role(MsgRole.SYSTEM)
                                            .textContent("System B")
                                            .build(),
                                    userMsg,
                                    Msg.builder()
                                            .role(MsgRole.ASSISTANT)
                                            .name("agent")
                                            .textContent("reply1")
                                            .build(),
                                    Msg.builder().role(MsgRole.USER).textContent("next").build());
                    case SAME_ID_SAME_LENGTH_CONTENT_REPLACED ->
                            List.of(
                                    sysMsg,
                                    Msg.builder()
                                            .id("msg-1")
                                            .role(MsgRole.USER)
                                            .textContent("omega12345")
                                            .build(),
                                    Msg.builder()
                                            .role(MsgRole.ASSISTANT)
                                            .name("agent")
                                            .textContent("reply1")
                                            .build(),
                                    Msg.builder().role(MsgRole.USER).textContent("next").build());
                    default -> {
                        List<Msg> list = new ArrayList<>(call1History);
                        list.add(
                                Msg.builder()
                                        .role(MsgRole.ASSISTANT)
                                        .name("agent")
                                        .textContent("reply1")
                                        .build());
                        list.add(Msg.builder().role(MsgRole.USER).textContent("next").build());
                        yield list;
                    }
                };
        List<ToolSchema> call2Tools =
                switch (testCase) {
                    case TOOL_ADDED -> List.of(toolA, toolB, tool("gamma", "Third", "z"));
                    case TOOL_REMOVED -> List.of(toolA);
                    case TOOL_REORDERED -> List.of(toolB, toolA);
                    case SAME_NAME_SCHEMA_CHANGED -> List.of(toolA, toolBChanged);
                    default -> List.of(toolA, toolB);
                };
        GenerateOptions call2Options =
                testCase == InvalidationCase.STRUCTURED_OUTPUT_CHANGED
                        ? GenerateOptions.builder()
                                .responseFormat(
                                        ResponseFormat.builder()
                                                .type("json_schema")
                                                .jsonSchema(
                                                        JsonSchema.builder()
                                                                .name("OutV2")
                                                                .schema(
                                                                        Map.of(
                                                                                "type",
                                                                                "object",
                                                                                "required",
                                                                                List.of("a")))
                                                                .build())
                                                .build())
                                .build()
                        : baseOptions;
        Model call2Model =
                testCase == InvalidationCase.SAME_NAME_DIFFERENT_ROUTE ? model2SameName : model1;

        List<Msg> rawCall2History =
                testCase == InvalidationCase.PROJECTION_CHANGED ? call1History : call2History;
        AgentState.Builder state2Builder = AgentState.builder().context(rawCall2History);
        AgentState state2 = state2Builder.build();
        if (testCase == InvalidationCase.PROJECTION_CHANGED) {
            state2.getPlanModeContext().setPlanActive(true);
            state2.getPlanModeContext().setCurrentPlanFile("plan-v2.md");
        }
        RuntimeContext rc2 =
                RuntimeContext.builder()
                        .userId("u1")
                        .sessionId("s-" + testCase)
                        .agentState(state2)
                        .build();
        ModelCallInput prepared2 =
                builder.prepare(
                                agent,
                                rc2,
                                new ModelCallInput(
                                        rawCall2History, call2Tools, call2Options, call2Model),
                                "call-2",
                                Purpose.REASONING)
                        .block(Duration.ofSeconds(10));

        ContextManifest m2 = manifests.get(manifests.size() - 1);
        assertEquals(
                "mixed-text-2.5chars-media-2048-v1",
                m2.countingMethod(),
                "Case " + testCase + " must invalidate and fall back to local estimator");
        assertEquals(
                ContextTokenEstimator.approximate().estimate(prepared2).tokens(),
                m2.estimatedInputTokens(),
                "Case " + testCase + " fallback must equal local approximate estimator");
    }

    @Test
    void executionConfigOnlyChangeAndInlineMediaStillHitWithoutReadingFiles() {
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextUsageTracker tracker = new ContextUsageTracker();
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                0, 0, 0, ContextTokenEstimator.approximate(), manifests::add),
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        tracker);
        Agent agent = testAgent("inline-agent", "agent");
        Model model = testModel("inline-m", 100_000);
        Msg imgMsg =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                List.of(
                                        ImageBlock.builder()
                                                .source(
                                                        Base64Source.builder()
                                                                .mediaType("image/png")
                                                                .data("AQIDBA==")
                                                                .build())
                                                .build(),
                                        DocumentBlock.builder()
                                                .name("f1.pdf")
                                                .source(
                                                        FileIdSource.builder()
                                                                .provider("openai")
                                                                .fileId("file-123")
                                                                .build())
                                                .build()))
                        .build();
        AgentState state1 = AgentState.builder().context(List.of(imgMsg)).build();
        RuntimeContext rc1 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s-inline")
                        .agentState(state1)
                        .build();
        GenerateOptions opt1 =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder().timeout(Duration.ofSeconds(5)).build())
                        .build();
        runStreamCall(
                builder,
                agent,
                rc1,
                new ModelCallInput(List.of(imgMsg), List.of(), opt1, model),
                "c1",
                List.of(
                        new ModelCallStartEvent("c1"),
                        new TextBlockStartEvent("c1", "t"),
                        new TextBlockDeltaEvent("c1", "t", "seen"),
                        new TextBlockEndEvent("c1", "t"),
                        new ModelCallEndEvent("c1", new ChatUsage(8_500, 200, 0.1))));

        Msg asst = Msg.builder().role(MsgRole.ASSISTANT).name("agent").textContent("seen").build();
        Msg user2 = Msg.builder().role(MsgRole.USER).textContent("a".repeat(70)).build();
        AgentState state2 = AgentState.builder().context(List.of(imgMsg, asst, user2)).build();
        RuntimeContext rc2 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s-inline")
                        .agentState(state2)
                        .build();
        GenerateOptions opt2 =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder().timeout(Duration.ofSeconds(99)).build())
                        .build();
        builder.prepare(
                        agent,
                        rc2,
                        new ModelCallInput(List.of(imgMsg, asst, user2), List.of(), opt2, model),
                        "c2",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));

        ContextManifest m2 = manifests.get(1);
        assertEquals(ContextUsageTracker.METHOD_USAGE_REPLAY, m2.countingMethod());
        // 8500 + 200 + 40 (70 chars + 12 header) = 8740.
        assertEquals(8_740L, m2.estimatedInputTokens());
    }

    @Test
    void replayAndInputPathsSubsetsHiddenReasoningChunkingRewritesAndSaturatingArithmetic() {
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextUsageTracker tracker = new ContextUsageTracker();
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                0, 0, 0, ContextTokenEstimator.approximate(), manifests::add),
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        tracker);
        Agent agent = testAgent("math-agent", "agent");
        Model model = testModel("math-model", 200_000);

        Msg u1 = Msg.builder().role(MsgRole.USER).textContent("Find item-1").build();
        ToolSchema lookupTool = tool("lookup", "Lookup", "key");
        AgentState s1 = AgentState.builder().context(List.of(u1)).build();
        RuntimeContext rc1 =
                RuntimeContext.builder().userId("u").sessionId("s-math").agentState(s1).build();

        // Call 1: chunked text + chunked tool args, plus cache/tool-use subsets (never
        // double-added).
        runStreamCall(
                builder,
                agent,
                rc1,
                new ModelCallInput(List.of(u1), List.of(lookupTool), null, model),
                "c1",
                List.of(
                        new ModelCallStartEvent("c1"),
                        new TextBlockStartEvent("c1", "b1"),
                        new TextBlockDeltaEvent("c1", "b1", "Look"),
                        new TextBlockDeltaEvent("c1", "b1", "ing"),
                        new TextBlockEndEvent("c1", "b1"),
                        new ToolCallStartEvent("c1", "tc-1", "lookup"),
                        new ToolCallDeltaEvent("c1", "tc-1", "lookup", "{\"key\":"),
                        new ToolCallDeltaEvent("c1", "tc-1", "lookup", "\"item-1\"}"),
                        new ToolCallEndEvent("c1", "tc-1", "lookup"),
                        new ModelCallEndEvent(
                                "c1", new ChatUsage(8_500, 200, 4_000, 500, 0, 300, 0.1))));

        // Call 2: exact replay gives 8500 + 200 + 2000 = 10700.
        Msg a1 =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .content(
                                List.of(
                                        TextBlock.builder().text("Looking").build(),
                                        ToolUseBlock.builder()
                                                .id("tc-1")
                                                .name("lookup")
                                                .input(Map.of("key", "item-1"))
                                                .content("{\"key\":\"item-1\"}")
                                                .build()))
                        .build();
        Msg tr1 =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .name("agent")
                        .content(
                                ToolResultBlock.builder()
                                        .id("tc-1")
                                        .name("lookup")
                                        .output(TextBlock.builder().text("x".repeat(4922)).build())
                                        .build())
                        .build();
        assertEquals(2000L, DefaultApproximateTokenEstimator.INSTANCE.estimateMessage(tr1));

        List<Msg> hist2 = List.of(u1, a1, tr1);
        AgentState s2 = AgentState.builder().context(hist2).build();
        RuntimeContext rc2 =
                RuntimeContext.builder().userId("u").sessionId("s-math").agentState(s2).build();
        runStreamCall(
                builder,
                agent,
                rc2,
                new ModelCallInput(hist2, List.of(lookupTool), null, model),
                "c2",
                List.of(
                        new ModelCallStartEvent("c2"),
                        new TextBlockStartEvent("c2", "b2"),
                        new TextBlockDeltaEvent("c2", "b2", "Found"),
                        new TextBlockEndEvent("c2", "b2"),
                        new ModelCallEndEvent("c2", new ChatUsage(10_800, 100, 0, 0, 0, 0, 0.1))));
        ContextManifest m2 = manifests.get(1);
        assertEquals(ContextUsageTracker.METHOD_USAGE_REPLAY, m2.countingMethod());
        assertEquals(10_700L, m2.estimatedInputTokens());

        // Call 3: replaces sample with 10800+100 + L(user2=40) = 10940 (old 10700 absent).
        Msg a2 = Msg.builder().role(MsgRole.ASSISTANT).name("agent").textContent("Found").build();
        Msg u2 = Msg.builder().role(MsgRole.USER).textContent("b".repeat(70)).build();
        List<Msg> hist3 = List.of(u1, a1, tr1, a2, u2);
        AgentState s3 = AgentState.builder().context(hist3).build();
        RuntimeContext rc3 =
                RuntimeContext.builder().userId("u").sessionId("s-math").agentState(s3).build();
        runStreamCall(
                builder,
                agent,
                rc3,
                new ModelCallInput(hist3, List.of(lookupTool), null, model),
                "c3",
                List.of(
                        new ModelCallStartEvent("c3"),
                        // Hidden reasoning in output (reasoningTokens=400) -> forces usage-input-v1
                        // next!
                        new TextBlockStartEvent("c3", "b3"),
                        new TextBlockDeltaEvent("c3", "b3", "Hidden"),
                        new TextBlockEndEvent("c3", "b3"),
                        new ModelCallEndEvent(
                                "c3", new ChatUsage(10_960, 500, 0, 0, 400, 0, 0.1))));
        ContextManifest m3 = manifests.get(2);
        assertEquals(ContextUsageTracker.METHOD_USAGE_REPLAY, m3.countingMethod());
        assertEquals(10_940L, m3.estimatedInputTokens());

        // Call 4: because Call 3 reported reasoningTokens=400, uses usage-input-v1 = 10960 + L(a3)
        // + L(u3).
        Msg a3 = Msg.builder().role(MsgRole.ASSISTANT).name("agent").textContent("Hidden").build();
        Msg u3 = Msg.builder().role(MsgRole.USER).textContent("c".repeat(70)).build();
        long expectedA3PlusU3 =
                DefaultApproximateTokenEstimator.INSTANCE.estimateMessage(a3)
                        + DefaultApproximateTokenEstimator.INSTANCE.estimateMessage(u3);
        List<Msg> hist4 = List.of(u1, a1, tr1, a2, u2, a3, u3);
        AgentState s4 = AgentState.builder().context(hist4).build();
        RuntimeContext rc4 =
                RuntimeContext.builder().userId("u").sessionId("s-math").agentState(s4).build();
        runStreamCall(
                builder,
                agent,
                rc4,
                new ModelCallInput(hist4, List.of(lookupTool), null, model),
                "c4",
                List.of(
                        new ModelCallStartEvent("c4"),
                        new ThinkingBlockStartEvent("c4", "th1"),
                        new ThinkingBlockDeltaEvent("c4", "th1", "secret thought"),
                        new ThinkingBlockEndEvent("c4", "th1"),
                        new TextBlockStartEvent("c4", "b4"),
                        new TextBlockDeltaEvent("c4", "b4", "Answer"),
                        new TextBlockEndEvent("c4", "b4"),
                        new ModelCallEndEvent("c4", new ChatUsage(11_100, 300, 0, 0, 0, 0, 0.1))));
        ContextManifest m4 = manifests.get(3);
        assertEquals(ContextUsageTracker.METHOD_USAGE_INPUT, m4.countingMethod());
        assertEquals(10_960L + expectedA3PlusU3, m4.estimatedInputTokens());

        // Call 5: Call 4 emitted ThinkingBlock -> next turn falls back to usage-input-v1, and
        // assistant rewrite (modified text or OUTPUT_LIMIT_REACHED) also hits usage-input-v1.
        Msg a4WithThinking =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .content(
                                List.of(
                                        ThinkingBlock.builder().thinking("secret thought").build(),
                                        TextBlock.builder().text("Answer").build()))
                        .build();
        Msg u4 = Msg.builder().role(MsgRole.USER).textContent("next?").build();
        List<Msg> hist5 = List.of(u1, a1, tr1, a2, u2, a3, u3, a4WithThinking, u4);
        AgentState s5 = AgentState.builder().context(hist5).build();
        RuntimeContext rc5 =
                RuntimeContext.builder().userId("u").sessionId("s-math").agentState(s5).build();
        builder.prepare(
                        agent,
                        rc5,
                        new ModelCallInput(hist5, List.of(lookupTool), null, model),
                        "c5",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        ContextManifest m5 = manifests.get(4);
        assertEquals(ContextUsageTracker.METHOD_USAGE_INPUT, m5.countingMethod());
        assertEquals(
                11_100L
                        + DefaultApproximateTokenEstimator.INSTANCE.estimateMessage(a4WithThinking)
                        + DefaultApproximateTokenEstimator.INSTANCE.estimateMessage(u4),
                m5.estimatedInputTokens());

        // Verify assistant rewrite on a clean replayable sample also degrades cleanly to
        // usage-input-v1.
        RuntimeContext rcRewrite =
                RuntimeContext.builder().userId("u").sessionId("s-rew").agentState(s1).build();
        runStreamCall(
                builder,
                agent,
                rcRewrite,
                new ModelCallInput(List.of(u1), List.of(), null, model),
                "cr1",
                List.of(
                        new ModelCallStartEvent("cr1"),
                        new TextBlockStartEvent("cr1", "t"),
                        new TextBlockDeltaEvent("cr1", "t", "original"),
                        new TextBlockEndEvent("cr1", "t"),
                        new ModelCallEndEvent("cr1", new ChatUsage(8_500, 900, 0.1))));
        Msg modifiedAssistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .textContent("rewritten")
                        .metadata(Map.of(MessageMetadataKeys.OUTPUT_LIMIT_REACHED, true))
                        .build();
        AgentState sRew = AgentState.builder().context(List.of(u1, modifiedAssistant)).build();
        RuntimeContext rcRewrite2 =
                RuntimeContext.builder().userId("u").sessionId("s-rew").agentState(sRew).build();
        builder.prepare(
                        agent,
                        rcRewrite2,
                        new ModelCallInput(List.of(u1, modifiedAssistant), List.of(), null, model),
                        "cr2",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        ContextManifest mRew = manifests.get(manifests.size() - 1);
        assertEquals(ContextUsageTracker.METHOD_USAGE_INPUT, mRew.countingMethod());
        assertEquals(
                8_500L
                        + DefaultApproximateTokenEstimator.INSTANCE.estimateMessage(
                                modifiedAssistant),
                mRew.estimatedInputTokens());

        // Non-negative saturating arithmetic check.
        assertEquals(
                Long.MAX_VALUE,
                DefaultApproximateTokenEstimator.saturatedAdd(Long.MAX_VALUE - 5, 100));
        assertEquals(0L, DefaultApproximateTokenEstimator.saturatedAdd(-10, -5));
    }

    @Test
    void probeVerifiesZeroPrefixRepricingNoMediaReadsAndConstantToolSerialization() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                0, 0, 0, ContextTokenEstimator.approximate(), ignored -> {}),
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        tracker);
        Agent agent = testAgent("probe-agent", "agent");
        AtomicInteger modelCalls = new AtomicInteger();
        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "probe-m";
                    }

                    @Override
                    public int getContextWindowSize() {
                        return 200_000;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        modelCalls.incrementAndGet();
                        return Flux.empty();
                    }
                };

        List<ToolSchema> tools = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tools.add(tool("t" + i, "Tool " + i, "p"));
        }
        Msg m1 = Msg.builder().role(MsgRole.USER).textContent("one").build();
        Msg m2 =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                ImageBlock.builder()
                                        .source(
                                                Base64Source.builder()
                                                        .mediaType("image/png")
                                                        .data("AQID")
                                                        .build())
                                        .build())
                        .build();
        AgentState s1 = AgentState.builder().context(List.of(m1, m2)).build();
        RuntimeContext rc1 =
                RuntimeContext.builder().userId("u").sessionId("s-probe").agentState(s1).build();
        runStreamCall(
                builder,
                agent,
                rc1,
                new ModelCallInput(List.of(m1, m2), tools, null, model),
                "p1",
                List.of(
                        new ModelCallStartEvent("p1"),
                        new TextBlockStartEvent("p1", "t"),
                        new TextBlockDeltaEvent("p1", "t", "ok"),
                        new TextBlockEndEvent("p1", "t"),
                        new ModelCallEndEvent("p1", new ChatUsage(8_500, 200, 0.1))));

        Msg asst = Msg.builder().role(MsgRole.ASSISTANT).name("agent").textContent("ok").build();
        // Suffix has a nonexistent file:// URL media block; prepare must not open disk or call
        // model.
        Msg suffix =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(
                                ImageBlock.builder()
                                        .source(
                                                URLSource.builder()
                                                        .url(
                                                                "file:///definitely/not/existing/media.png")
                                                        .build())
                                        .build())
                        .build();

        AtomicInteger messagesPriced = new AtomicInteger();
        AtomicInteger toolsSerialized = new AtomicInteger();
        ContextUsageTracker.EstimationProbe hitProbe =
                new ContextUsageTracker.EstimationProbe() {
                    @Override
                    public void onMessagePriced() {
                        messagesPriced.incrementAndGet();
                    }

                    @Override
                    public void onToolSchemaSerialized() {
                        toolsSerialized.incrementAndGet();
                    }
                };
        AgentState s2 = AgentState.builder().context(List.of(m1, m2, asst, suffix)).build();
        RuntimeContext rc2 =
                RuntimeContext.builder().userId("u").sessionId("s-probe").agentState(s2).build();
        rc2.put(ContextUsageTracker.EstimationProbe.class, hitProbe);
        builder.prepare(
                        agent,
                        rc2,
                        new ModelCallInput(List.of(m1, m2, asst, suffix), tools, null, model),
                        "p2",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));

        assertEquals(1, messagesPriced.get(), "Hit must price only uncovered suffix message");
        assertEquals(20, toolsSerialized.get(), "Tool schemas must serialize once per prepare");
        assertEquals(0, modelCalls.get(), "Prepare must not issue extra model calls");

        // Now verify compaction candidate checks reuse message prices and keep tool serialization
        // O(T).
        AtomicInteger compactionCandidatesPriced = new AtomicInteger();
        AtomicInteger compactionToolsSerialized = new AtomicInteger();
        List<Msg> manyHistory = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            manyHistory.add(
                    Msg.builder()
                            .role(MsgRole.USER)
                            .textContent("msg " + i + " " + "a".repeat(200))
                            .build());
        }
        Model summaryResponder =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "sum";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> t, GenerateOptions o) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("s")
                                        .content(List.of(TextBlock.builder().text("short").build()))
                                        .usage(new ChatUsage(100, 10, 0.1))
                                        .finishReason("stop")
                                        .build());
                    }
                };
        CompactionMiddleware multiCandidateCompaction =
                new CompactionMiddleware(
                        null,
                        summaryResponder,
                        CompactionConfig.builder()
                                .triggerTokens(100)
                                .keepTokens(150)
                                .keepTokensMin(50)
                                .keepTokensMax(200)
                                .flushBeforeCompact(false)
                                .build());
        HarnessContextBuilder compactBuilder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000,
                                100,
                                100,
                                ContextTokenEstimator.approximate(),
                                ignored -> {}),
                        multiCandidateCompaction,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        new ContextUsageTracker());
        RuntimeContext rcComp =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s-comp-probe")
                        .agentState(AgentState.builder().context(manyHistory).build())
                        .build();
        rcComp.put(
                ContextUsageTracker.EstimationProbe.class,
                new ContextUsageTracker.EstimationProbe() {
                    @Override
                    public void onMessagePriced() {
                        compactionCandidatesPriced.incrementAndGet();
                    }

                    @Override
                    public void onToolSchemaSerialized() {
                        compactionToolsSerialized.incrementAndGet();
                    }
                });
        compactBuilder
                .prepare(
                        agent,
                        rcComp,
                        new ModelCallInput(manyHistory, tools, null, testModel("base", 10_000)),
                        "p-comp",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        assertEquals(
                20,
                compactionToolsSerialized.get(),
                "Tool schemas serialize once across all candidates");
        assertTrue(
                compactionCandidatesPriced.get() <= manyHistory.size() + 3,
                "Unique messages priced at most once plus summary/system, got "
                        + compactionCandidatesPriced.get());
    }

    @Test
    void budgetBoundaryMatrix8240Vs10700Vs10000AndCompactionPaths() throws Exception {
        Agent agent = testAgent("budget-agent", "agent");
        Model model = testModel("budget-model", 100_000);

        Msg u0 =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("u".repeat(15_415))
                        .build(); // 6178 tokens
        Msg a0 =
                Msg.builder().role(MsgRole.ASSISTANT).name("agent").textContent("ok").build(); // 15
        Msg u1 = Msg.builder().role(MsgRole.USER).textContent("hi").build(); // 13 tokens
        Msg a1 =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .content(
                                ToolUseBlock.builder()
                                        .id("tc-1")
                                        .name("lookup")
                                        .input(Map.of("k", 1))
                                        .content("{\"k\":1}")
                                        .build())
                        .build(); // 34 tokens
        Msg tr1 =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .name("agent")
                        .content(
                                ToolResultBlock.builder()
                                        .id("tc-1")
                                        .name("lookup")
                                        .output(TextBlock.builder().text("x".repeat(4922)).build())
                                        .build())
                        .build(); // 2000 tokens
        List<Msg> prefixSeed = List.of(u0, a0, u1);
        List<Msg> hist = List.of(u0, a0, u1, a1, tr1);
        assertEquals(
                8_240L,
                ContextTokenEstimator.approximate()
                        .estimate(new ModelCallInput(hist, List.of(), null, model))
                        .tokens());

        Model compactSuccessSummary =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "sum";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("sum-ok")
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("compact")
                                                                .build()))
                                        .usage(new ChatUsage(100, 10, 0.1))
                                        .finishReason("stop")
                                        .build());
                    }
                };
        Model compactStillHugeSummary =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "sum-big";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("sum-big")
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("x".repeat(26_000))
                                                                .build()))
                                        .usage(new ChatUsage(100, 10, 0.1))
                                        .finishReason("stop")
                                        .build());
                    }
                };

        // Helper seeds sample: [u1] -> 8500 input, a1(toolcall) -> 200 output, plus tr1=2000 =>
        // 10700.
        // Case 1: 10700 > 10000 triggers compaction, compacted <= 10000 succeeds.
        List<ContextManifest> m1List = new CopyOnWriteArrayList<>();
        ContextUsageTracker t1 = new ContextUsageTracker();
        HarnessContextBuilder bCompactOk =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), m1List::add),
                        new CompactionMiddleware(
                                null,
                                compactSuccessSummary,
                                CompactionConfig.builder()
                                        .triggerTokens(0)
                                        .keepMessages(1)
                                        .keepTokens(0)
                                        .flushBeforeCompact(false)
                                        .build()),
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        t1);
        seedToolCallSample(bCompactOk, agent, model, "case1", prefixSeed, 8_500, 200);
        RuntimeContext rc1 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case1")
                        .agentState(AgentState.builder().context(hist).build())
                        .build();
        ModelCallInput prep1 =
                bCompactOk
                        .prepare(
                                agent,
                                rc1,
                                new ModelCallInput(hist, List.of(), null, model),
                                "b1",
                                Purpose.REASONING)
                        .block(Duration.ofSeconds(10));
        assertTrue(prep1.messages().size() < hist.size());
        assertEquals("passed", m1List.get(m1List.size() - 1).validation());
        assertTrue(m1List.get(m1List.size() - 1).transforms().contains("history_compaction"));

        // Case 2: 10700 > 10000 triggers compaction, still > 10000 rejects.
        List<ContextManifest> m2List = new CopyOnWriteArrayList<>();
        ContextUsageTracker t2 = new ContextUsageTracker();
        HarnessContextBuilder bCompactStillOver =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), m2List::add),
                        new CompactionMiddleware(
                                null,
                                compactStillHugeSummary,
                                CompactionConfig.builder()
                                        .triggerTokens(0)
                                        .keepMessages(2)
                                        .keepTokens(0)
                                        .flushBeforeCompact(false)
                                        .build()),
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        t2);
        seedToolCallSample(bCompactStillOver, agent, model, "case2", prefixSeed, 8_500, 200);
        RuntimeContext rc2 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case2")
                        .agentState(AgentState.builder().context(hist).build())
                        .build();
        assertThrows(
                ContextBudgetExceededException.class,
                () ->
                        bCompactStillOver
                                .prepare(
                                        agent,
                                        rc2,
                                        new ModelCallInput(hist, List.of(), null, model),
                                        "b2",
                                        Purpose.REASONING)
                                .block(Duration.ofSeconds(10)));
        assertEquals("budget_exceeded", m2List.get(m2List.size() - 1).validation());

        // Case 3: exact threshold equality (estimate == 10000, limit == 10000) -> passes.
        List<ContextManifest> m3List = new CopyOnWriteArrayList<>();
        ContextUsageTracker t3 = new ContextUsageTracker();
        HarnessContextBuilder bExactEq =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), m3List::add),
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        t3);
        seedToolCallSample(
                bExactEq,
                agent,
                model,
                "case3",
                prefixSeed,
                7_800,
                200); // 7800 + 200 + 2000 = 10000
        RuntimeContext rc3 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case3")
                        .agentState(AgentState.builder().context(hist).build())
                        .build();
        bExactEq.prepare(
                        agent,
                        rc3,
                        new ModelCallInput(hist, List.of(), null, model),
                        "b3",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        assertEquals(10_000L, m3List.get(m3List.size() - 1).estimatedInputTokens());
        assertEquals("passed", m3List.get(m3List.size() - 1).validation());

        // Case 4: compaction disabled -> 10700 > 10000 rejects.
        List<ContextManifest> m4List = new CopyOnWriteArrayList<>();
        ContextUsageTracker t4 = new ContextUsageTracker();
        HarnessContextBuilder bNoComp =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), m4List::add),
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        t4);
        seedToolCallSample(bNoComp, agent, model, "case4", prefixSeed, 8_500, 200);
        RuntimeContext rc4 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case4")
                        .agentState(AgentState.builder().context(hist).build())
                        .build();
        assertThrows(
                ContextBudgetExceededException.class,
                () ->
                        bNoComp.prepare(
                                        agent,
                                        rc4,
                                        new ModelCallInput(hist, List.of(), null, model),
                                        "b4",
                                        Purpose.REASONING)
                                .block(Duration.ofSeconds(10)));
        assertEquals("budget_exceeded", m4List.get(m4List.size() - 1).validation());

        // Case 5: local overestimate (>10000 after adding toolResult) corrected down by verified
        // usage (e.g. 4 inline Base64 images count 8240+2000+34 > 10000 locally, while server
        // reports 7000 + 200 + 2000 = 9200 <= 10000).
        List<io.agentscope.core.message.ContentBlock> fourImages = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            fourImages.add(
                    ImageBlock.builder()
                            .source(
                                    Base64Source.builder()
                                            .mediaType("image/png")
                                            .data("AQIDBA==")
                                            .build())
                            .build());
        }
        Msg fourImgMsg = Msg.builder().role(MsgRole.USER).content(fourImages).build();
        List<Msg> imgHist = List.of(fourImgMsg, a1, tr1);
        assertTrue(
                ContextTokenEstimator.approximate()
                                .estimate(new ModelCallInput(imgHist, List.of(), null, model))
                                .tokens()
                        > 10_000L);
        List<ContextManifest> m5List = new CopyOnWriteArrayList<>();
        ContextUsageTracker t5 = new ContextUsageTracker();
        HarnessContextBuilder bOverestFix =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), m5List::add),
                        new CompactionMiddleware(
                                null,
                                compactSuccessSummary,
                                CompactionConfig.builder()
                                        .triggerTokens(0)
                                        .keepMessages(1)
                                        .keepTokens(0)
                                        .flushBeforeCompact(false)
                                        .build()),
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        t5);
        seedToolCallSample(bOverestFix, agent, model, "case5", List.of(fourImgMsg), 7_000, 200);
        RuntimeContext rc5 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case5")
                        .agentState(AgentState.builder().context(imgHist).build())
                        .build();
        bOverestFix
                .prepare(
                        agent,
                        rc5,
                        new ModelCallInput(imgHist, List.of(), null, model),
                        "b5",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        ContextManifest m5 = m5List.get(m5List.size() - 1);
        assertEquals(9_200L, m5.estimatedInputTokens());
        assertEquals("passed", m5.validation());
        assertFalse(m5.transforms().contains("history_compaction"));

        // Case 6: optional material omission uses usage-calibrated estimate (10700 > 10000 -> omits
        // optional knowledge).
        List<ContextManifest> m6List = new CopyOnWriteArrayList<>();
        ContextUsageTracker t6 = new ContextUsageTracker();
        ContextSelectionPolicy omitMemPolicy =
                items ->
                        items.stream()
                                .filter(
                                        it ->
                                                HarnessContextBuilder.KNOWLEDGE_SOURCE_ID.equals(
                                                        it.sourceId()))
                                .map(ContextItem::sourceId)
                                .toList();
        HarnessContextBuilder bOmit =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), m6List::add),
                        null,
                        null,
                        ContextSources.empty(),
                        omitMemPolicy,
                        null,
                        t6);
        // Seed sample with [workspace:knowledge + prefixSeed] prepared together first.
        RuntimeContext rc6Seed =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case6")
                        .agentState(AgentState.builder().context(prefixSeed).build())
                        .build();
        WorkspaceContextMaterials optMat =
                new WorkspaceContextMaterials(
                        List.of(
                                new ContextItem(
                                        "reference",
                                        HarnessContextBuilder.KNOWLEDGE_SOURCE_ID,
                                        "Optional note")));
        rc6Seed.put(WorkspaceContextMaterials.class, optMat);
        runStreamCall(
                bOmit,
                agent,
                rc6Seed,
                new ModelCallInput(prefixSeed, List.of(), null, model),
                "seed-case6",
                List.of(
                        new ModelCallStartEvent("seed-case6"),
                        new ToolCallStartEvent("seed-case6", "tc-1", "lookup"),
                        new ToolCallDeltaEvent("seed-case6", "tc-1", "lookup", "{\"k\":1}"),
                        new ToolCallEndEvent("seed-case6", "tc-1", "lookup"),
                        new ModelCallEndEvent("seed-case6", new ChatUsage(8_500, 200, 0.1))));
        RuntimeContext rc6 =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("case6")
                        .agentState(AgentState.builder().context(hist).build())
                        .build();
        rc6.put(WorkspaceContextMaterials.class, optMat);
        // Omission loop sees [workspace:knowledge, u0, a0, u1] match seed -> 10700 > 10000 ->
        // omits workspace:knowledge (local ~8260 would not have omitted it). Once omitted,
        // [u0, a0, u1, a1, tr1] falls back to local 8240 <= 10000 and succeeds.
        bOmit.prepare(
                        agent,
                        rc6,
                        new ModelCallInput(hist, List.of(), null, model),
                        "b6",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        assertTrue(
                m6List.get(m6List.size() - 1)
                        .transforms()
                        .contains(
                                "omitted_for_budget:" + HarnessContextBuilder.KNOWLEDGE_SOURCE_ID));
    }

    @Test
    void fixedCostTailPruneOffloadSummaryAndOverflowRecoveryReestablishSample() throws Exception {
        Agent agent = testAgent("rec-agent", "agent");
        Model model = testModel("rec-model", 100_000);
        Model summaryOk =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "sum";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("sum")
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("summary")
                                                                .build()))
                                        .usage(new ChatUsage(100, 10, 0.1))
                                        .finishReason("stop")
                                        .build());
                    }
                };

        // 1. Offload + Summary invalidates old sample and establishes new sample on next call.
        Path ws = tempDir.resolve("ws-offload");
        var fs = new LocalFilesystem(ws, LocalFsMode.ROOTED, PathPolicy.empty(), 10, null);
        var eviction =
                new ToolResultEvictionMiddleware(
                        fs,
                        ToolResultEvictionConfig.builder()
                                .maxResultChars(100)
                                .previewChars(20)
                                .build());
        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextUsageTracker tracker = new ContextUsageTracker();
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                10_000, 1, 1, ContextTokenEstimator.approximate(), manifests::add),
                        new CompactionMiddleware(
                                null,
                                summaryOk,
                                CompactionConfig.builder()
                                        .triggerTokens(0)
                                        .keepMessages(1)
                                        .keepTokens(0)
                                        .flushBeforeCompact(false)
                                        .build()),
                        eviction,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        tracker);

        Msg u0 = Msg.builder().role(MsgRole.USER).textContent("u".repeat(2_500)).build();
        Msg a0 =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .textContent("old reply")
                        .build();
        Msg u1 = Msg.builder().role(MsgRole.USER).textContent("continue").build();
        Msg a1 =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .content(
                                ToolUseBlock.builder()
                                        .id("tc-1")
                                        .name("lookup")
                                        .input(Map.of("k", 1))
                                        .content("{\"k\":1}")
                                        .build())
                        .build();
        Msg bigToolRes =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .name("agent")
                        .content(
                                ToolResultBlock.builder()
                                        .id("tc-1")
                                        .name("lookup")
                                        .output(TextBlock.builder().text("z".repeat(400)).build())
                                        .build())
                        .build();
        seedToolCallSample(builder, agent, model, "s-offload", List.of(u0, a0, u1), 20_000, 200);

        List<Msg> offloadedHist = List.of(u0, a0, u1, a1, bigToolRes);
        AgentState stateOffload = AgentState.builder().context(offloadedHist).build();
        RuntimeContext rcOffload =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s-offload")
                        .agentState(stateOffload)
                        .build();
        ModelCallInput preparedAfterOffload =
                runStreamCall(
                        builder,
                        agent,
                        rcOffload,
                        new ModelCallInput(offloadedHist, List.of(), null, model),
                        "off-1",
                        List.of(
                                new ModelCallStartEvent("off-1"),
                                new TextBlockStartEvent("off-1", "t"),
                                new TextBlockDeltaEvent("off-1", "t", "ok"),
                                new TextBlockEndEvent("off-1", "t"),
                                new ModelCallEndEvent("off-1", new ChatUsage(1_500, 50, 0.1))));
        ContextManifest afterCompManifest = manifests.get(manifests.size() - 1);
        assertEquals("mixed-text-2.5chars-media-2048-v1", afterCompManifest.countingMethod());
        assertTrue(afterCompManifest.transforms().contains("tool_result_offload"));

        List<Msg> nextHist = new ArrayList<>(preparedAfterOffload.messages());
        nextHist.add(Msg.builder().role(MsgRole.ASSISTANT).name("agent").textContent("ok").build());
        nextHist.add(Msg.builder().role(MsgRole.USER).textContent("a".repeat(70)).build());
        RuntimeContext rcNext =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s-offload")
                        .agentState(AgentState.builder().context(nextHist).build())
                        .build();
        builder.prepare(
                        agent,
                        rcNext,
                        new ModelCallInput(nextHist, List.of(), null, model),
                        "off-2",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        ContextManifest nextManifest = manifests.get(manifests.size() - 1);
        assertEquals(ContextUsageTracker.METHOD_USAGE_REPLAY, nextManifest.countingMethod());
        assertEquals(1_500L + 50L + 40L, nextManifest.estimatedInputTokens());

        // 2. History pruning invalidates prior sample and establishes fresh sample after prune.
        List<ContextManifest> pruneManifests = new CopyOnWriteArrayList<>();
        HarnessContextBuilder pruneBuilder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                100_000,
                                1,
                                1,
                                ContextTokenEstimator.approximate(),
                                pruneManifests::add),
                        new CompactionMiddleware(
                                null,
                                summaryOk,
                                CompactionConfig.builder()
                                        .triggerTokens(15_000)
                                        .keepMessages(1)
                                        .keepTokens(0)
                                        .flushBeforeCompact(false)
                                        .prune(
                                                CompactionConfig.PruneConfig.builder()
                                                        .protectTokens(10)
                                                        .minimumTokens(50)
                                                        .maxOutputChars(20)
                                                        .build())
                                        .build()),
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        new ContextUsageTracker());
        Msg oldBigResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .name("agent")
                        .content(
                                ToolResultBlock.builder()
                                        .id("tc-1")
                                        .name("lookup")
                                        .output(TextBlock.builder().text("p".repeat(1_000)).build())
                                        .build())
                        .build();
        Msg newerUser = Msg.builder().role(MsgRole.USER).textContent("keep-me").build();
        List<Msg> pruneHist = List.of(u0, a0, u1, a1, oldBigResult, newerUser);
        seedToolCallSample(pruneBuilder, agent, model, "s-prune", List.of(u0, a0, u1), 20_000, 100);
        RuntimeContext rcPrune =
                RuntimeContext.builder()
                        .userId("u")
                        .sessionId("s-prune")
                        .agentState(AgentState.builder().context(pruneHist).build())
                        .build();
        ModelCallInput prunedPrepared =
                runStreamCall(
                        pruneBuilder,
                        agent,
                        rcPrune,
                        new ModelCallInput(pruneHist, List.of(), null, model),
                        "pr-1",
                        List.of(
                                new ModelCallStartEvent("pr-1"),
                                new TextBlockStartEvent("pr-1", "t"),
                                new TextBlockDeltaEvent("pr-1", "t", "pruned-ok"),
                                new TextBlockEndEvent("pr-1", "t"),
                                new ModelCallEndEvent("pr-1", new ChatUsage(2_100, 30, 0.1))));
        ContextManifest prM1 = pruneManifests.get(pruneManifests.size() - 1);
        assertEquals("mixed-text-2.5chars-media-2048-v1", prM1.countingMethod());
        assertTrue(prM1.transforms().contains("history_compaction"));

        List<Msg> afterPruneHist = new ArrayList<>(prunedPrepared.messages());
        afterPruneHist.add(
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .name("agent")
                        .textContent("pruned-ok")
                        .build());
        afterPruneHist.add(Msg.builder().role(MsgRole.USER).textContent("b".repeat(70)).build());
        pruneBuilder
                .prepare(
                        agent,
                        RuntimeContext.builder()
                                .userId("u")
                                .sessionId("s-prune")
                                .agentState(AgentState.builder().context(afterPruneHist).build())
                                .build(),
                        new ModelCallInput(afterPruneHist, List.of(), null, model),
                        "pr-2",
                        Purpose.REASONING)
                .block(Duration.ofSeconds(10));
        ContextManifest prM2 = pruneManifests.get(pruneManifests.size() - 1);
        assertEquals(ContextUsageTracker.METHOD_USAGE_REPLAY, prM2.countingMethod());
        assertEquals(2_100L + 30L + 40L, prM2.estimatedInputTokens());

        // 3. Native overflow recovery via HarnessAgent invalidates stale sample and recovers.
        Path ovWs = tempDir.resolve("ws-overflow");
        java.nio.file.Files.createDirectories(ovWs);
        var ovModel = new HarnessContextUsageEstimationTest.ScriptedUsageModel("ov-model", 0);
        ovModel.enqueue(
                ChatResponse.builder()
                        .id("r-pre")
                        .content(List.of(TextBlock.builder().text("pre").build()))
                        .usage(new ChatUsage(30_000, 50, 0.1))
                        .finishReason("stop")
                        .build());
        ovModel.enqueueFlux(
                Flux.error(new RuntimeException("maximum context length is 20000 tokens")));
        ovModel.enqueue(
                ChatResponse.builder()
                        .id("r-sum")
                        .content(List.of(TextBlock.builder().text("compact").build()))
                        .usage(new ChatUsage(100, 10, 0.1))
                        .finishReason("stop")
                        .build());
        ovModel.enqueue(
                ChatResponse.builder()
                        .id("r-rec")
                        .content(List.of(TextBlock.builder().text("recovered").build()))
                        .usage(new ChatUsage(900, 30, 0.1))
                        .finishReason("stop")
                        .build());
        ovModel.enqueue(
                ChatResponse.builder()
                        .id("r-after")
                        .content(List.of(TextBlock.builder().text("done").build()))
                        .usage(new ChatUsage(1_000, 10, 0.1))
                        .finishReason("stop")
                        .build());
        List<ContextManifest> ovManifests = new CopyOnWriteArrayList<>();
        try (HarnessAgent ovAgent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("ov-agent")
                        .model(ovModel)
                        .workspace(ovWs)
                        .stateStore(new InMemoryAgentStateStore())
                        .compaction(
                                CompactionConfig.builder()
                                        .keepMessages(1)
                                        .keepTokens(0)
                                        .flushBeforeCompact(false)
                                        .build())
                        .contextPolicy(
                                new ContextPolicy(
                                        0,
                                        0,
                                        0,
                                        ContextTokenEstimator.approximate(),
                                        ovManifests::add))
                        .build()) {
            RuntimeContext c1 = RuntimeContext.builder().userId("u").sessionId("s-ov").build();
            ovAgent.call(
                            Msg.builder().role(MsgRole.USER).textContent("u".repeat(2_000)).build(),
                            c1)
                    .block(Duration.ofSeconds(20));
            ovAgent.call(
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .textContent("trigger overflow")
                                    .build(),
                            RuntimeContext.builder().userId("u").sessionId("s-ov").build())
                    .block(Duration.ofSeconds(20));
            ovAgent.call(
                            Msg.builder().role(MsgRole.USER).textContent("b".repeat(70)).build(),
                            RuntimeContext.builder().userId("u").sessionId("s-ov").build())
                    .block(Duration.ofSeconds(20));
        }
        ContextManifest finalOv = ovManifests.get(ovManifests.size() - 1);
        assertEquals(ContextUsageTracker.METHOD_USAGE_REPLAY, finalOv.countingMethod());
        assertEquals(900L + 30L + 40L, finalOv.estimatedInputTokens());

        // 4. Local tail keepTokens and summary-benefit comparison retain local semantics even when
        // usage trigger is higher than local size, and fixed costs are deducted once.
        Msg tailDrop = Msg.builder().role(MsgRole.USER).textContent("d".repeat(2_000)).build();
        Msg tailKeep = Msg.builder().role(MsgRole.USER).textContent("k".repeat(50)).build();
        List<Msg> tailHist = List.of(tailDrop, tailKeep);
        List<ContextManifest> tailManifests = new CopyOnWriteArrayList<>();
        HarnessContextBuilder tailBuilder =
                new HarnessContextBuilder(
                        new ContextPolicy(
                                100_000,
                                1,
                                1,
                                ContextTokenEstimator.approximate(),
                                tailManifests::add),
                        new CompactionMiddleware(
                                null,
                                summaryOk,
                                CompactionConfig.builder()
                                        .triggerTokens(5_000)
                                        .keepTokens(100)
                                        .keepTokensMin(50)
                                        .keepTokensMax(200)
                                        .flushBeforeCompact(false)
                                        .build()),
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        new ContextUsageTracker());
        seedToolCallSample(tailBuilder, agent, model, "s-tail", List.of(tailDrop), 12_000, 10);
        ModelCallInput tailPrepared =
                tailBuilder
                        .prepare(
                                agent,
                                RuntimeContext.builder()
                                        .userId("u")
                                        .sessionId("s-tail")
                                        .agentState(AgentState.builder().context(tailHist).build())
                                        .build(),
                                new ModelCallInput(tailHist, List.of(), null, model),
                                "tail-1",
                                Purpose.REASONING)
                        .block(Duration.ofSeconds(10));
        // Usage 12000 triggered compaction (> 5000), while local keepTokens=100 preserved tailKeep.
        assertEquals(2, tailPrepared.messages().size());
        assertTrue(tailPrepared.messages().get(1).getTextContent().equals("k".repeat(50)));
        assertTrue(
                tailManifests
                        .get(tailManifests.size() - 1)
                        .transforms()
                        .contains("history_compaction"));
    }

    private static void seedToolCallSample(
            HarnessContextBuilder builder,
            Agent agent,
            Model model,
            String sessionId,
            List<Msg> msgs,
            int inputTokens,
            int outputTokens) {
        AgentState state = AgentState.builder().context(msgs).build();
        RuntimeContext rc =
                RuntimeContext.builder().userId("u").sessionId(sessionId).agentState(state).build();
        runStreamCall(
                builder,
                agent,
                rc,
                new ModelCallInput(msgs, List.of(), null, model),
                "seed-" + sessionId,
                List.of(
                        new ModelCallStartEvent("seed-" + sessionId),
                        new ToolCallStartEvent("seed-" + sessionId, "tc-1", "lookup"),
                        new ToolCallDeltaEvent("seed-" + sessionId, "tc-1", "lookup", "{\"k\":1}"),
                        new ToolCallEndEvent("seed-" + sessionId, "tc-1", "lookup"),
                        new ModelCallEndEvent(
                                "seed-" + sessionId,
                                new ChatUsage(inputTokens, outputTokens, 0.1))));
    }

    private static ModelCallInput runStreamCall(
            HarnessContextBuilder builder,
            Agent agent,
            RuntimeContext rc,
            ModelCallInput rawInput,
            String callId,
            List<AgentEvent> events) {
        AtomicReference<ModelCallInput> preparedRef = new AtomicReference<>();
        builder.usageObserver()
                .onModelCall(
                        agent,
                        rc,
                        rawInput,
                        in ->
                                builder.prepare(agent, rc, in, callId, Purpose.REASONING)
                                        .flatMapMany(
                                                p -> {
                                                    preparedRef.set(p);
                                                    return Flux.fromIterable(events);
                                                }))
                .collectList()
                .block(Duration.ofSeconds(10));
        return preparedRef.get();
    }
}
