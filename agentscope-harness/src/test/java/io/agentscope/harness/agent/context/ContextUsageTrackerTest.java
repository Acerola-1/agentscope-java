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
import static org.junit.jupiter.api.Assertions.assertNull;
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
import io.agentscope.core.journal.ModelInvocation;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer.Purpose;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

@HarnessQuiescence
class ContextUsageTrackerTest {

    @TempDir Path tempDir;

    private static Agent dummyAgent(String agentId, String name) {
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

    private static Model dummyModel(String name) {
        return new Model() {
            @Override
            public String getModelName() {
                return name;
            }

            @Override
            public int getContextWindowSize() {
                return 100_000;
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.empty();
            }
        };
    }

    @Test
    void middlewareAndHarnessMutationsReflectFinalPreparedRequestAndCustomEstimatorSkipsCapture()
            throws Exception {
        Path workspace = tempDir.resolve("ws-mw");
        Files.createDirectories(workspace);
        var model = new HarnessContextUsageEstimationTest.ScriptedUsageModel("mw-model", 100_000);
        model.enqueue(
                ChatResponse.builder()
                        .id("r1")
                        .content(List.of(TextBlock.builder().text("Done.").build()))
                        .usage(new ChatUsage(9_000, 50, 0.1))
                        .finishReason("stop")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("r2")
                        .content(List.of(TextBlock.builder().text("Again.").build()))
                        .usage(new ChatUsage(9_100, 20, 0.1))
                        .finishReason("stop")
                        .build());
        model.enqueue(
                ChatResponse.builder()
                        .id("r3")
                        .content(List.of(TextBlock.builder().text("Drifted.").build()))
                        .usage(new ChatUsage(9_200, 20, 0.1))
                        .finishReason("stop")
                        .build());

        AtomicInteger mwTagVersion = new AtomicInteger(1);
        MiddlewareBase mutatingMw =
                new MiddlewareBase() {
                    @Override
                    public int order() {
                        return 10;
                    }

                    @Override
                    public Flux<AgentEvent> onModelCall(
                            Agent agent,
                            RuntimeContext ctx,
                            ModelCallInput input,
                            Function<ModelCallInput, Flux<AgentEvent>> next) {
                        List<Msg> updated = new ArrayList<>(input.messages());
                        updated.add(
                                Msg.builder()
                                        .role(MsgRole.SYSTEM)
                                        .textContent("MW_TAG=" + mwTagVersion.get())
                                        .build());
                        return next.apply(
                                new ModelCallInput(
                                        updated, input.tools(), input.options(), input.model()));
                    }
                };

        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);
        RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s1").build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("mw-agent")
                        .sysPrompt("Base prompt.")
                        .model(model)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .instruction("extra", "Harness extra material")
                        .middleware(mutatingMw)
                        .contextPolicy(policy)
                        .build()) {
            agent.call(Msg.builder().role(MsgRole.USER).textContent("turn1").build(), ctx)
                    .block(Duration.ofSeconds(20));
            agent.call(Msg.builder().role(MsgRole.USER).textContent("turn2").build(), ctx)
                    .block(Duration.ofSeconds(20));
            mwTagVersion.set(2);
            agent.call(Msg.builder().role(MsgRole.USER).textContent("turn3").build(), ctx)
                    .block(Duration.ofSeconds(20));
        }

        assertEquals("mixed-text-2.5chars-media-2048-v1", manifests.get(0).countingMethod());
        // Call 2 carries same MW_TAG=1 & Harness material inside compiled system -> hits sample.
        assertEquals("usage-replay-v1", manifests.get(1).countingMethod());
        // Call 3 mutates MW_TAG=2 in middleware -> misses prior sample and falls back to local.
        assertEquals("mixed-text-2.5chars-media-2048-v1", manifests.get(2).countingMethod());

        // Verify custom estimator does not record anything in tracker.
        ContextUsageTracker customTracker = new ContextUsageTracker();
        ContextTokenEstimator customEst =
                input -> new ContextTokenEstimator.Estimate(777L, "custom-fixed", true);
        ContextPolicy customPolicy = new ContextPolicy(0, 0, 0, customEst, ignored -> {});
        HarnessContextBuilder customBuilder =
                new HarnessContextBuilder(
                        customPolicy,
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        customTracker);
        Model customModel = dummyModel("m-custom");
        Agent a = dummyAgent("custom-a", "agent");
        RuntimeContext customRc = RuntimeContext.builder().userId("u").sessionId("s").build();
        Flux<AgentEvent> flow =
                customBuilder
                        .usageObserver()
                        .onModelCall(
                                a,
                                customRc,
                                new ModelCallInput(List.of(), List.of(), null, customModel),
                                in ->
                                        customBuilder
                                                .prepare(a, customRc, in, "c1", Purpose.REASONING)
                                                .flatMapMany(
                                                        prep ->
                                                                Flux.just(
                                                                        new ModelCallStartEvent(
                                                                                "c1"),
                                                                        new TextBlockStartEvent(
                                                                                "c1", "b1"),
                                                                        new TextBlockDeltaEvent(
                                                                                "c1", "b1", "ok"),
                                                                        new TextBlockEndEvent(
                                                                                "c1", "b1"),
                                                                        new ModelCallEndEvent(
                                                                                "c1",
                                                                                new ChatUsage(
                                                                                        5_000, 10,
                                                                                        0.1)))));
        StepVerifier.create(flow).expectNextCount(5).verifyComplete();
        assertEquals(0, customTracker.cacheSize());
    }

    @Test
    void stepVerifierDisorderDuplicateMissingInvalidCancelErrorRetryAndSummaryOrReplay() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), ignored -> {});
        HarnessContextBuilder builder =
                new HarnessContextBuilder(
                        policy,
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        tracker);
        Agent agent = dummyAgent("lifecycle-agent", "agent");
        Model model = dummyModel("m-life");
        Msg userMsg = Msg.builder().role(MsgRole.USER).textContent("hello").build();

        // 1. Out-of-order: ModelCallEndEvent before ModelCallStartEvent -> no sample, no extra
        // events, no stack leak.
        RuntimeContext rcOrder = RuntimeContext.builder().userId("u").sessionId("s-order").build();
        List<AgentEvent> disorderEvents =
                List.of(
                        new ModelCallEndEvent("c1", new ChatUsage(8_500, 10, 0.1)),
                        new ModelCallStartEvent("c1"));
        List<AgentEvent> observed = new ArrayList<>();
        StepVerifier.create(
                        runPrepared(builder, agent, rcOrder, model, userMsg, "c1", disorderEvents)
                                .doOnNext(observed::add))
                .expectNextSequence(disorderEvents)
                .verifyComplete();
        assertEquals(disorderEvents, observed);
        assertNull(tracker.snapshotForPrepare(agent, rcOrder).sample());
        assertNull(rcOrder.get("agentscope.harness.usage_observation_stack", Object.class));

        // 2. Deltas after ModelCallEndEvent or wrong replyId.
        RuntimeContext rcTrailing =
                RuntimeContext.builder().userId("u").sessionId("s-trail").build();
        StepVerifier.create(
                        runPrepared(
                                builder,
                                agent,
                                rcTrailing,
                                model,
                                userMsg,
                                "c2",
                                List.of(
                                        new ModelCallStartEvent("c2"),
                                        new ModelCallEndEvent("c2", new ChatUsage(8_500, 10, 0.1)),
                                        new TextBlockDeltaEvent("c2", "t", "late"))))
                .expectNextCount(3)
                .verifyComplete();
        assertNull(tracker.snapshotForPrepare(agent, rcTrailing).sample());

        // 3. Duplicate ModelCallEndEvent and duplicate ModelCallStartEvent.
        RuntimeContext rcDup = RuntimeContext.builder().userId("u").sessionId("s-dup").build();
        StepVerifier.create(
                        runPrepared(
                                builder,
                                agent,
                                rcDup,
                                model,
                                userMsg,
                                "c3",
                                List.of(
                                        new ModelCallStartEvent("c3"),
                                        new TextBlockStartEvent("c3", "t"),
                                        new TextBlockDeltaEvent("c3", "t", "hi"),
                                        new TextBlockEndEvent("c3", "t"),
                                        new ModelCallEndEvent("c3", new ChatUsage(8_500, 10, 0.1)),
                                        new ModelCallEndEvent(
                                                "c3", new ChatUsage(8_500, 10, 0.1)))))
                .expectNextCount(6)
                .verifyComplete();
        assertNull(tracker.snapshotForPrepare(agent, rcDup).sample());

        // 4. Missing end usage / zero input / negative subset counts.
        for (ChatUsage badUsage :
                new ChatUsage[] {
                    null,
                    new ChatUsage(0, 10, 0.1),
                    new ChatUsage(-1, 10, 0.1),
                    new ChatUsage(100, -1, 0.1),
                    new ChatUsage(100, 10, -1, 0, 0, 0, 0.1)
                }) {
            RuntimeContext rcBad =
                    RuntimeContext.builder().userId("u").sessionId("s-bad-" + badUsage).build();
            StepVerifier.create(
                            runPrepared(
                                    builder,
                                    agent,
                                    rcBad,
                                    model,
                                    userMsg,
                                    "c4",
                                    List.of(
                                            new ModelCallStartEvent("c4"),
                                            new TextBlockStartEvent("c4", "t"),
                                            new TextBlockDeltaEvent("c4", "t", "hi"),
                                            new TextBlockEndEvent("c4", "t"),
                                            new ModelCallEndEvent("c4", badUsage))))
                    .expectNextCount(5)
                    .verifyComplete();
            assertNull(tracker.snapshotForPrepare(agent, rcBad).sample());
        }

        // 5. Partial output followed by cancel.
        RuntimeContext rcCancel =
                RuntimeContext.builder().userId("u").sessionId("s-cancel").build();
        Flux<AgentEvent> cancelFlow =
                builder.usageObserver()
                        .onModelCall(
                                agent,
                                rcCancel,
                                new ModelCallInput(List.of(userMsg), List.of(), null, model),
                                in ->
                                        builder.prepare(
                                                        agent,
                                                        rcCancel,
                                                        in,
                                                        "c5",
                                                        Purpose.REASONING)
                                                .flatMapMany(
                                                        p ->
                                                                Flux.concat(
                                                                        Flux.just(
                                                                                new ModelCallStartEvent(
                                                                                        "c5"),
                                                                                new TextBlockStartEvent(
                                                                                        "c5", "t"),
                                                                                new TextBlockDeltaEvent(
                                                                                        "c5", "t",
                                                                                        "part")),
                                                                        Flux.never())));
        StepVerifier.create(cancelFlow).expectNextCount(3).thenCancel().verify();
        assertNull(tracker.snapshotForPrepare(agent, rcCancel).sample());
        assertNull(rcCancel.get("agentscope.harness.usage_observation_stack", Object.class));

        // 6. Stream error before completion.
        RuntimeContext rcErr = RuntimeContext.builder().userId("u").sessionId("s-err").build();
        Flux<AgentEvent> errFlow =
                builder.usageObserver()
                        .onModelCall(
                                agent,
                                rcErr,
                                new ModelCallInput(List.of(userMsg), List.of(), null, model),
                                in ->
                                        builder.prepare(agent, rcErr, in, "c6", Purpose.REASONING)
                                                .flatMapMany(
                                                        p ->
                                                                Flux.concat(
                                                                        Flux.just(
                                                                                new ModelCallStartEvent(
                                                                                        "c6"),
                                                                                new ModelCallEndEvent(
                                                                                        "c6",
                                                                                        new ChatUsage(
                                                                                                8_500,
                                                                                                10,
                                                                                                0.1))),
                                                                        Flux.error(
                                                                                new IllegalStateException(
                                                                                        "net")))));
        StepVerifier.create(errFlow).expectNextCount(2).expectErrorMessage("net").verify();
        assertNull(tracker.snapshotForPrepare(agent, rcErr).sample());
        assertNull(rcErr.get("agentscope.harness.usage_observation_stack", Object.class));

        // 7. Inner retry (2nd prepare inside same onModelCall) poisons; outer retry commits
        // cleanly.
        RuntimeContext rcInnerRetry =
                RuntimeContext.builder().userId("u").sessionId("s-retry-in").build();
        Flux<AgentEvent> innerRetryFlow =
                builder.usageObserver()
                        .onModelCall(
                                agent,
                                rcInnerRetry,
                                new ModelCallInput(List.of(userMsg), List.of(), null, model),
                                in ->
                                        builder.prepare(
                                                        agent,
                                                        rcInnerRetry,
                                                        in,
                                                        "c7a",
                                                        Purpose.REASONING)
                                                .then(
                                                        builder.prepare(
                                                                agent,
                                                                rcInnerRetry,
                                                                in,
                                                                "c7b",
                                                                Purpose.REASONING))
                                                .flatMapMany(
                                                        p ->
                                                                Flux.just(
                                                                        new ModelCallStartEvent(
                                                                                "c7b"),
                                                                        new TextBlockStartEvent(
                                                                                "c7b", "t"),
                                                                        new TextBlockDeltaEvent(
                                                                                "c7b", "t", "ok"),
                                                                        new TextBlockEndEvent(
                                                                                "c7b", "t"),
                                                                        new ModelCallEndEvent(
                                                                                "c7b",
                                                                                new ChatUsage(
                                                                                        8_500, 10,
                                                                                        0.1)))));
        StepVerifier.create(innerRetryFlow).expectNextCount(5).verifyComplete();
        assertNull(tracker.snapshotForPrepare(agent, rcInnerRetry).sample());

        RuntimeContext rcOuterRetry =
                RuntimeContext.builder().userId("u").sessionId("s-retry-out").build();
        StepVerifier.create(
                        builder.usageObserver()
                                .onModelCall(
                                        agent,
                                        rcOuterRetry,
                                        new ModelCallInput(
                                                List.of(userMsg), List.of(), null, model),
                                        in ->
                                                builder.prepare(
                                                                agent,
                                                                rcOuterRetry,
                                                                in,
                                                                "c8a",
                                                                Purpose.REASONING)
                                                        .flatMapMany(
                                                                p ->
                                                                        Flux.error(
                                                                                new RuntimeException(
                                                                                        "tmp")))))
                .expectError()
                .verify();
        assertNull(tracker.snapshotForPrepare(agent, rcOuterRetry).sample());
        StepVerifier.create(
                        runPrepared(
                                builder,
                                agent,
                                rcOuterRetry,
                                model,
                                userMsg,
                                "c8b",
                                List.of(
                                        new ModelCallStartEvent("c8b"),
                                        new TextBlockStartEvent("c8b", "t"),
                                        new TextBlockDeltaEvent("c8b", "t", "ok"),
                                        new TextBlockEndEvent("c8b", "t"),
                                        new ModelCallEndEvent(
                                                "c8b", new ChatUsage(8_500, 10, 0.1)))))
                .expectNextCount(5)
                .verifyComplete();
        assertNotNull(tracker.snapshotForPrepare(agent, rcOuterRetry).sample());

        // 8. Purpose.SUMMARY and Durable ModelInvocation never capture or reuse.
        RuntimeContext rcSummary = RuntimeContext.builder().userId("u").sessionId("s-sum").build();
        StepVerifier.create(
                        builder.usageObserver()
                                .onModelCall(
                                        agent,
                                        rcSummary,
                                        new ModelCallInput(
                                                List.of(userMsg), List.of(), null, model),
                                        in ->
                                                builder.prepare(
                                                                agent,
                                                                rcSummary,
                                                                in,
                                                                "c9",
                                                                Purpose.SUMMARY)
                                                        .flatMapMany(
                                                                p ->
                                                                        Flux.just(
                                                                                new ModelCallStartEvent(
                                                                                        "c9"),
                                                                                new ModelCallEndEvent(
                                                                                        "c9",
                                                                                        new ChatUsage(
                                                                                                8_500,
                                                                                                10,
                                                                                                0.1))))))
                .expectNextCount(2)
                .verifyComplete();
        assertNull(tracker.snapshotForPrepare(agent, rcSummary).sample());

        RuntimeContext rcDurable =
                RuntimeContext.builder().userId("u").sessionId("s-retry-out").build();
        rcDurable.put(
                ModelInvocation.class, (purpose, callId, msgs, t, opts, invoke) -> Flux.empty());
        assertNull(tracker.snapshotForPrepare(agent, rcDurable).sample());
        StepVerifier.create(
                        runPrepared(
                                builder,
                                agent,
                                rcDurable,
                                model,
                                userMsg,
                                "c10",
                                List.of(
                                        new ModelCallStartEvent("c10"),
                                        new TextBlockStartEvent("c10", "t"),
                                        new TextBlockDeltaEvent("c10", "t", "ok"),
                                        new TextBlockEndEvent("c10", "t"),
                                        new ModelCallEndEvent(
                                                "c10", new ChatUsage(99_000, 10, 0.1)))))
                .expectNextCount(5)
                .verifyComplete();
        // Durable replay did not overwrite s-retry-out's 8500 sample with 99000.
        assertEquals(
                8_500L, tracker.snapshotForPrepare(agent, rcOuterRetry).sample().inputTokens());
    }

    @Test
    void fallbackFailoverNeverPollutesPrimarySample() throws Exception {
        Path workspace = tempDir.resolve("ws-fb");
        Files.createDirectories(workspace);
        var primary = new HarnessContextUsageEstimationTest.ScriptedUsageModel("shared", 100_000);
        primary.enqueue(
                ChatResponse.builder()
                        .id("p1")
                        .content(List.of(TextBlock.builder().text("Primary reply").build()))
                        .usage(new ChatUsage(8_500, 100, 0.1))
                        .finishReason("stop")
                        .build());
        primary.enqueueFlux(Flux.error(new RuntimeException("Primary outage")));
        primary.enqueue(
                ChatResponse.builder()
                        .id("p3")
                        .content(List.of(TextBlock.builder().text("Back on primary").build()))
                        .usage(new ChatUsage(8_600, 20, 0.1))
                        .finishReason("stop")
                        .build());

        var fallback = new HarnessContextUsageEstimationTest.ScriptedUsageModel("shared", 100_000);
        fallback.enqueue(
                ChatResponse.builder()
                        .id("f1")
                        .content(List.of(TextBlock.builder().text("Fallback reply").build()))
                        .usage(new ChatUsage(99_999, 100, 0.1))
                        .finishReason("stop")
                        .build());

        List<ContextManifest> manifests = new CopyOnWriteArrayList<>();
        ContextPolicy policy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), manifests::add);
        RuntimeContext ctx = RuntimeContext.builder().userId("u1").sessionId("s-fb").build();

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("fb-agent")
                        .model(primary)
                        .fallbackModel(fallback)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .contextPolicy(policy)
                        .build()) {
            agent.call(Msg.builder().role(MsgRole.USER).textContent("turn1").build(), ctx)
                    .block(Duration.ofSeconds(20));
            agent.call(Msg.builder().role(MsgRole.USER).textContent("turn2").build(), ctx)
                    .block(Duration.ofSeconds(20));
            agent.call(Msg.builder().role(MsgRole.USER).textContent("turn3").build(), ctx)
                    .block(Duration.ofSeconds(20));
        }

        assertFalse(
                manifests.stream().anyMatch(m -> m.estimatedInputTokens() >= 99_999L),
                "Fallback usage 99999 must not leak into subsequent primary estimates");
    }

    @Test
    void boundedLruConcurrentIsolationGenerationEvictionRestartAndNoPersistenceLeak()
            throws Exception {
        assertEquals(64, ContextUsageTracker.DEFAULT_MAX_ENTRIES);

        // 1. Bounded LRU eviction order.
        ContextUsageTracker smallTracker = new ContextUsageTracker(3);
        Agent dummy = dummyAgent("a", "agent");
        Model dummyM = dummyModel("m");
        var cond = new ContextUsageFingerprint.Digest256(1, 2, 3, 4);
        var pref = new ContextUsageFingerprint.Digest256(5, 6, 7, 8);
        var route = new ContextUsageFingerprint.ModelRouteIdentity(dummyM);
        for (int i = 1; i <= 3; i++) {
            RuntimeContext rc = RuntimeContext.builder().userId("u").sessionId("s" + i).build();
            smallTracker.putSampleForTest(
                    dummy,
                    rc,
                    new ContextUsageTracker.UsageSample(route, cond, pref, 1, null, 1000 * i, 10));
        }
        // Touch s1 so s2 becomes least recently used.
        RuntimeContext rc1 = RuntimeContext.builder().userId("u").sessionId("s1").build();
        assertNotNull(smallTracker.snapshotForPrepare(dummy, rc1).sample());
        RuntimeContext rc4 = RuntimeContext.builder().userId("u").sessionId("s4").build();
        smallTracker.putSampleForTest(
                dummy,
                rc4,
                new ContextUsageTracker.UsageSample(route, cond, pref, 1, null, 4000, 10));
        assertEquals(3, smallTracker.cacheSize());
        assertNotNull(smallTracker.snapshotForPrepare(dummy, rc1).sample());
        assertNull(
                smallTracker
                        .snapshotForPrepare(
                                dummy, RuntimeContext.builder().userId("u").sessionId("s2").build())
                        .sample());

        // 2. Generation guard & eviction guard against late completions on same key.
        ContextUsageTracker genTracker = new ContextUsageTracker(2);
        ContextPolicy genPolicy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), ignored -> {});
        HarnessContextBuilder genBuilder =
                new HarnessContextBuilder(
                        genPolicy,
                        null,
                        null,
                        ContextSources.empty(),
                        ContextSelectionPolicy.defaults(),
                        null,
                        genTracker);
        Msg userMsg = Msg.builder().role(MsgRole.USER).textContent("msg").build();
        RuntimeContext rcSlow = RuntimeContext.builder().userId("u").sessionId("same").build();
        RuntimeContext rcFast = RuntimeContext.builder().userId("u").sessionId("same").build();
        Sinks.Empty<Void> slowPrepareGate = Sinks.empty();
        Sinks.One<Void> slowRelease = Sinks.one();

        Thread slowThread =
                new Thread(
                        () ->
                                StepVerifier.create(
                                                genBuilder
                                                        .usageObserver()
                                                        .onModelCall(
                                                                dummy,
                                                                rcSlow,
                                                                new ModelCallInput(
                                                                        List.of(userMsg),
                                                                        List.of(),
                                                                        null,
                                                                        dummyM),
                                                                in ->
                                                                        genBuilder
                                                                                .prepare(
                                                                                        dummy,
                                                                                        rcSlow,
                                                                                        in,
                                                                                        "slow",
                                                                                        Purpose
                                                                                                .REASONING)
                                                                                .flatMapMany(
                                                                                        p -> {
                                                                                            slowPrepareGate
                                                                                                    .tryEmitEmpty();
                                                                                            return slowRelease
                                                                                                    .asMono()
                                                                                                    .thenMany(
                                                                                                            Flux
                                                                                                                    .just(
                                                                                                                            new ModelCallStartEvent(
                                                                                                                                    "slow"),
                                                                                                                            new TextBlockStartEvent(
                                                                                                                                    "slow",
                                                                                                                                    "t"),
                                                                                                                            new TextBlockDeltaEvent(
                                                                                                                                    "slow",
                                                                                                                                    "t",
                                                                                                                                    "old"),
                                                                                                                            new TextBlockEndEvent(
                                                                                                                                    "slow",
                                                                                                                                    "t"),
                                                                                                                            new ModelCallEndEvent(
                                                                                                                                    "slow",
                                                                                                                                    new ChatUsage(
                                                                                                                                            5_000,
                                                                                                                                            10,
                                                                                                                                            0.1))));
                                                                                        })))
                                        .expectNextCount(5)
                                        .verifyComplete());
        slowThread.start();
        slowPrepareGate.asMono().block(Duration.ofSeconds(5));

        StepVerifier.create(
                        runPrepared(
                                genBuilder,
                                dummy,
                                rcFast,
                                dummyM,
                                userMsg,
                                "fast",
                                List.of(
                                        new ModelCallStartEvent("fast"),
                                        new TextBlockStartEvent("fast", "t"),
                                        new TextBlockDeltaEvent("fast", "t", "new"),
                                        new TextBlockEndEvent("fast", "t"),
                                        new ModelCallEndEvent(
                                                "fast", new ChatUsage(12_000, 10, 0.1)))))
                .expectNextCount(5)
                .verifyComplete();
        slowRelease.tryEmitEmpty();
        slowThread.join(5000);
        assertEquals(
                12_000L,
                genTracker.snapshotForPrepare(dummy, rcFast).sample().inputTokens(),
                "Late slow completion must not overwrite newer committed sample");

        // Eviction while slow request was prepared on existing slot:
        RuntimeContext rcEvictWatch =
                RuntimeContext.builder().userId("u").sessionId("same").build();
        Sinks.Empty<Void> evictPrepareGate = Sinks.empty();
        Sinks.One<Void> evictRelease = Sinks.one();
        Thread evictThread =
                new Thread(
                        () ->
                                StepVerifier.create(
                                                genBuilder
                                                        .usageObserver()
                                                        .onModelCall(
                                                                dummy,
                                                                rcEvictWatch,
                                                                new ModelCallInput(
                                                                        List.of(userMsg),
                                                                        List.of(),
                                                                        null,
                                                                        dummyM),
                                                                in ->
                                                                        genBuilder
                                                                                .prepare(
                                                                                        dummy,
                                                                                        rcEvictWatch,
                                                                                        in,
                                                                                        "ev1",
                                                                                        Purpose
                                                                                                .REASONING)
                                                                                .flatMapMany(
                                                                                        p -> {
                                                                                            evictPrepareGate
                                                                                                    .tryEmitEmpty();
                                                                                            return evictRelease
                                                                                                    .asMono()
                                                                                                    .thenMany(
                                                                                                            Flux
                                                                                                                    .just(
                                                                                                                            new ModelCallStartEvent(
                                                                                                                                    "ev1"),
                                                                                                                            new TextBlockStartEvent(
                                                                                                                                    "ev1",
                                                                                                                                    "t"),
                                                                                                                            new TextBlockDeltaEvent(
                                                                                                                                    "ev1",
                                                                                                                                    "t",
                                                                                                                                    "x"),
                                                                                                                            new TextBlockEndEvent(
                                                                                                                                    "ev1",
                                                                                                                                    "t"),
                                                                                                                            new ModelCallEndEvent(
                                                                                                                                    "ev1",
                                                                                                                                    new ChatUsage(
                                                                                                                                            6_000,
                                                                                                                                            10,
                                                                                                                                            0.1))));
                                                                                        })))
                                        .expectNextCount(5)
                                        .verifyComplete());
        evictThread.start();
        evictPrepareGate.asMono().block(Duration.ofSeconds(5));
        genTracker.putSampleForTest(
                dummy,
                RuntimeContext.builder().userId("u").sessionId("other1").build(),
                new ContextUsageTracker.UsageSample(route, cond, pref, 1, null, 2000, 10));
        genTracker.putSampleForTest(
                dummy,
                RuntimeContext.builder().userId("u").sessionId("other2").build(),
                new ContextUsageTracker.UsageSample(route, cond, pref, 1, null, 3000, 10));
        evictRelease.tryEmitEmpty();
        evictThread.join(5000);
        assertNull(
                genTracker.snapshotForPrepare(dummy, rcEvictWatch).sample(),
                "Late completion whose slot was evicted must not re-insert into cache");

        // 3. Concurrent isolation across user/session/thread & anonymous RuntimeContext + restart +
        // no leakage into manifests/workspace/state files.
        Path ws = tempDir.resolve("ws-conc");
        Path stateDir = tempDir.resolve("state-conc");
        Files.createDirectories(ws);
        Files.createDirectories(stateDir);
        String sentinelSecret = "SECRET_PROMPT_SENTINEL_DO_NOT_CACHE";

        Model routingModel =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "conc-model";
                    }

                    @Override
                    public int getContextWindowSize() {
                        return 100_000;
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String text =
                                messages.stream()
                                        .map(Msg::getTextContent)
                                        .reduce("", String::concat);
                        int usageBase =
                                text.contains("tag-A")
                                        ? 11_000
                                        : text.contains("tag-B")
                                                ? 22_000
                                                : text.contains("tag-C")
                                                        ? 33_000
                                                        : text.contains("tag-D") ? 44_000 : 55_000;
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("resp-" + usageBase)
                                        .content(List.of(TextBlock.builder().text("ok").build()))
                                        .usage(new ChatUsage(usageBase, 10, 0.1))
                                        .finishReason("stop")
                                        .build());
                    }
                };

        List<ContextManifest> allManifests = new CopyOnWriteArrayList<>();
        ContextPolicy concPolicy =
                new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), allManifests::add);

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("conc-agent")
                        .model(routingModel)
                        .workspace(ws)
                        .stateStore(new JsonFileAgentStateStore(stateDir))
                        .contextPolicy(concPolicy)
                        .build()) {
            List<RuntimeContext> contexts =
                    List.of(
                            RuntimeContext.builder()
                                    .userId("u1")
                                    .sessionId("s1")
                                    .threadId("t1")
                                    .build(),
                            RuntimeContext.builder()
                                    .userId("u2")
                                    .sessionId("s1")
                                    .threadId("t1")
                                    .build(),
                            RuntimeContext.builder()
                                    .userId("u1")
                                    .sessionId("s2")
                                    .threadId("t1")
                                    .build(),
                            RuntimeContext.builder()
                                    .userId("u1")
                                    .sessionId("s1")
                                    .threadId("t2")
                                    .build());
            List<String> tags = List.of("tag-A", "tag-B", "tag-C", "tag-D");
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                CountDownLatch ready = new CountDownLatch(4);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Long>> results = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    RuntimeContext c = contexts.get(i);
                    String tag = tags.get(i);
                    int expectedBase = (i + 1) * 11_000;
                    results.add(
                            pool.submit(
                                    () -> {
                                        ready.countDown();
                                        assertTrue(go.await(10, TimeUnit.SECONDS));
                                        agent.call(
                                                        Msg.builder()
                                                                .role(MsgRole.USER)
                                                                .textContent(
                                                                        tag + " " + sentinelSecret)
                                                                .build(),
                                                        c)
                                                .block(Duration.ofSeconds(20));
                                        agent.call(
                                                        Msg.builder()
                                                                .role(MsgRole.USER)
                                                                .textContent(tag + " turn2")
                                                                .build(),
                                                        RuntimeContext.builder()
                                                                .userId(c.getUserId())
                                                                .sessionId(c.getSessionId())
                                                                .threadId(c.getThreadId())
                                                                .build())
                                                .block(Duration.ofSeconds(20));
                                        return (long) expectedBase;
                                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                go.countDown();
                for (Future<Long> f : results) {
                    assertNotNull(f.get(20, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }

            // Anonymous RuntimeContext (via HarnessContextBuilder directly without session default
            // injection) must isolate per RuntimeContext without polluting the shared LRU cache.
            ContextUsageTracker anonTracker = new ContextUsageTracker();
            HarnessContextBuilder anonBuilder =
                    new HarnessContextBuilder(
                            new ContextPolicy(
                                    0, 0, 0, ContextTokenEstimator.approximate(), ignored -> {}),
                            null,
                            null,
                            ContextSources.empty(),
                            ContextSelectionPolicy.defaults(),
                            null,
                            anonTracker);
            RuntimeContext anon1 = RuntimeContext.builder().build();
            RuntimeContext anon2 = RuntimeContext.builder().build();
            Msg anonUser = Msg.builder().role(MsgRole.USER).textContent("anon1").build();
            Model anonModel = dummyModel("anon-m");
            Agent anonAgent = dummyAgent("anon-a", "agent");
            StepVerifier.create(
                            runPrepared(
                                    anonBuilder,
                                    anonAgent,
                                    anon1,
                                    anonModel,
                                    anonUser,
                                    "ac1",
                                    List.of(
                                            new ModelCallStartEvent("ac1"),
                                            new TextBlockStartEvent("ac1", "t"),
                                            new TextBlockDeltaEvent("ac1", "t", "ok"),
                                            new TextBlockEndEvent("ac1", "t"),
                                            new ModelCallEndEvent(
                                                    "ac1", new ChatUsage(7_000, 10, 0.1)))))
                    .expectNextCount(5)
                    .verifyComplete();
            assertEquals(0, anonTracker.cacheSize());
            assertNotNull(anonTracker.snapshotForPrepare(anonAgent, anon1).sample());
            assertNull(anonTracker.snapshotForPrepare(anonAgent, anon2).sample());
        }

        // Each usage-replay-v1 hit in conc-agent must land near its own 11k/22k/33k/44k bucket.
        List<Long> secondTurnEstimates =
                allManifests.stream()
                        .filter(
                                m ->
                                        ContextUsageTracker.METHOD_USAGE_REPLAY.equals(
                                                m.countingMethod()))
                        .map(ContextManifest::estimatedInputTokens)
                        .toList();
        assertEquals(4, secondTurnEstimates.size());
        assertTrue(secondTurnEstimates.stream().anyMatch(v -> v >= 11_000 && v < 12_000));
        assertTrue(secondTurnEstimates.stream().anyMatch(v -> v >= 22_000 && v < 23_000));
        assertTrue(secondTurnEstimates.stream().anyMatch(v -> v >= 33_000 && v < 34_000));
        assertTrue(secondTurnEstimates.stream().anyMatch(v -> v >= 44_000 && v < 45_000));

        // Agent restart must start with cold cache even for the same workspace, state, and key.
        List<ContextManifest> restartManifests = new CopyOnWriteArrayList<>();
        try (HarnessAgent restarted =
                HarnessAgent.builder()
                        .name("agent")
                        .agentId("conc-agent")
                        .model(routingModel)
                        .workspace(ws)
                        .stateStore(new JsonFileAgentStateStore(stateDir))
                        .contextPolicy(
                                new ContextPolicy(
                                        0,
                                        0,
                                        0,
                                        ContextTokenEstimator.approximate(),
                                        restartManifests::add))
                        .build()) {
            restarted
                    .call(
                            Msg.builder()
                                    .role(MsgRole.USER)
                                    .textContent("tag-A after restart")
                                    .build(),
                            RuntimeContext.builder()
                                    .userId("u1")
                                    .sessionId("s1")
                                    .threadId("t1")
                                    .build())
                    .block(Duration.ofSeconds(20));
        }
        assertEquals(1, restartManifests.size());
        assertEquals("mixed-text-2.5chars-media-2048-v1", restartManifests.get(0).countingMethod());

        // Manifests must never contain raw prompt sentinel or cache keys.
        for (ContextManifest m : allManifests) {
            assertFalse(m.toString().contains(sentinelSecret));
            assertFalse(m.toString().contains("usage_observation"));
        }
        // Persisted state & workspace journal files must contain no usage sample or cache state.
        // Note: ThreadJournal commits store standard ContextManifest metadata (countingMethod).
        try (Stream<Path> walk = Files.walk(tempDir)) {
            List<Path> files = walk.filter(Files::isRegularFile).toList();
            for (Path f : files) {
                String content = Files.readString(f);
                assertFalse(content.contains("usage_observation_stack"), "Leak in " + f);
                assertFalse(content.contains("call_scoped_usage_sample"), "Leak in " + f);
                assertFalse(content.contains("inputPrefixDigest"), "Leak in " + f);
                assertFalse(content.contains("conditionDigest"), "Leak in " + f);
                assertFalse(content.contains("outputDigest"), "Leak in " + f);
                if (f.startsWith(stateDir)) {
                    assertFalse(content.contains("usage-replay-v1"), "Leak in state " + f);
                    assertFalse(content.contains("usage-input-v1"), "Leak in state " + f);
                }
            }
        }
    }

    private static Flux<AgentEvent> runPrepared(
            HarnessContextBuilder builder,
            Agent agent,
            RuntimeContext rc,
            Model model,
            Msg userMsg,
            String callId,
            List<AgentEvent> events) {
        return builder.usageObserver()
                .onModelCall(
                        agent,
                        rc,
                        new ModelCallInput(List.of(userMsg), List.of(), null, model),
                        in ->
                                builder.prepare(agent, rc, in, callId, Purpose.REASONING)
                                        .flatMapMany(p -> Flux.fromIterable(events)));
    }
}
