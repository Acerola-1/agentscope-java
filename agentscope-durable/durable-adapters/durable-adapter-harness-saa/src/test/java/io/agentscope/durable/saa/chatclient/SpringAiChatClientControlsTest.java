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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.saa.common.LocalToolRecovery;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.metadata.DefaultToolMetadata;

class SpringAiChatClientControlsTest {

    @TempDir Path tempDir;

    @Test
    void appliesSteerAndInjectAndRespectsWithdraw() throws Exception {
        // 1. Steer + Inject while running Round 1 model step triggers Round 2 reasoning.
        var round1Entered = new CountDownLatch(1);
        var round1Release = new CountDownLatch(1);
        var modelRounds = new AtomicInteger();
        var seenPromptUsers = new CopyOnWriteArrayList<String>();

        ChatModel steerModel =
                prompt -> {
                    int n = modelRounds.incrementAndGet();
                    String msgsSummary =
                            prompt.getInstructions().stream()
                                    .map(m -> m.getMessageType().name() + ":" + m.getText())
                                    .collect(Collectors.joining("|"));
                    seenPromptUsers.add(msgsSummary);
                    if (n == 1) {
                        round1Entered.countDown();
                        try {
                            round1Release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return new ChatResponse(
                                List.of(new Generation(new AssistantMessage("initial-reply"))));
                    }
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            new AssistantMessage("steered:" + msgsSummary))));
                };

        var adapter =
                SpringAiChatClientAdapter.builder(b -> ChatClient.builder(steerModel)).build();
        try (var backend = LocalBackend.open(tempDir.resolve("steer.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "steer"), SpringAiChatClientAdapter.HARNESS);
            var turn = session.mainThread().submit("req-steer-start", "hello");
            assertTrue(round1Entered.await(5, TimeUnit.SECONDS));

            turn.steer("steer-1", "focus on A");
            turn.inject("inject-1", DurableMessages.Input.text("context B"));
            round1Release.countDown();

            TurnView done =
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(2, modelRounds.get());
            String out = done.output().path("content").get(0).path("text").asText();
            assertTrue(out.contains("focus on A"));
            assertTrue(out.contains("context B"));
        }

        // 2. Withdraw drops an unconsumed steer signal before resumption consumes it.
        var model2Calls = new AtomicInteger();
        ChatModel postWaitModel =
                prompt -> {
                    model2Calls.incrementAndGet();
                    String msgsSummary =
                            prompt.getInstructions().stream()
                                    .map(Message::getText)
                                    .collect(Collectors.joining("|"));
                    return new ChatResponse(
                            List.of(new Generation(new AssistantMessage("final:" + msgsSummary))));
                };
        var withdrawToolCalls = new AtomicInteger();
        var withdrawTool =
                simpleCallback(
                        "ping_tool",
                        args -> {
                            withdrawToolCalls.incrementAndGet();
                            return "pong";
                        });
        var withdrawModelFirst = new AtomicBoolean(true);
        var waitPauseEntered = new CountDownLatch(1);
        var waitPauseRelease = new CountDownLatch(1);
        ChatModel pauseThenWithdrawModel =
                prompt -> {
                    if (withdrawModelFirst.compareAndSet(true, false)) {
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .toolCalls(
                                                                List.of(
                                                                        new AssistantMessage
                                                                                .ToolCall(
                                                                                "c-w",
                                                                                "function",
                                                                                "ping_tool",
                                                                                "{}")))
                                                        .build())));
                    }
                    return postWaitModel.call(prompt);
                };

        ToolCallback blockingPing =
                new ToolCallback() {
                    @Override
                    public org.springframework.ai.tool.definition.ToolDefinition
                            getToolDefinition() {
                        return withdrawTool.getToolDefinition();
                    }

                    @Override
                    public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() {
                        return withdrawTool.getToolMetadata();
                    }

                    @Override
                    public String call(String toolInput) {
                        waitPauseEntered.countDown();
                        try {
                            waitPauseRelease.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return withdrawTool.call(toolInput);
                    }
                };

        var withdrawAdapter =
                SpringAiChatClientAdapter.builder(
                                b ->
                                        ChatClient.builder(pauseThenWithdrawModel)
                                                .defaultToolCallbacks(blockingPing))
                        .build();
        try (var backend = LocalBackend.open(tempDir.resolve("withdraw.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", withdrawAdapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "withdraw"), SpringAiChatClientAdapter.HARNESS);
            var turn = session.mainThread().submit("req-w", "go");
            assertTrue(waitPauseEntered.await(5, TimeUnit.SECONDS));

            // Pause while inside local tool -> tool finishes -> Turn pauses at PAUSED.
            turn.pause("req-pause");
            waitPauseRelease.countDown();
            TurnView paused = waitForStatus(turn, TurnStatus.PAUSED);

            // While PAUSED, queue a steer signal then withdraw it before resuming.
            turn.steer("sig-withdrawn", "SHOULD_BE_WITHDRAWN");
            turn.withdraw("req-wd", "sig-withdrawn");
            turn.steer("sig-kept", "KEPT_STEER");

            turn.resume("req-resume", turn.status().revision());
            TurnView done;
            try {
                done =
                        turn.await(Duration.ofSeconds(5))
                                .toCompletableFuture()
                                .get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                throw new AssertionError(
                        "Resumed turn timed out; status="
                                + turn.status()
                                + " progress="
                                + turn.progress()
                                + " lastFailure="
                                + runtime.lastFailure(
                                        new ThreadKey(new SessionKey("ns", "withdraw"), "main")),
                        timeout);
            }
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(1, withdrawToolCalls.get());
            assertEquals(1, model2Calls.get());
            String text = done.output().path("content").get(0).path("text").asText();
            assertTrue(!text.contains("SHOULD_BE_WITHDRAWN"));
            assertTrue(text.contains("KEPT_STEER"));
        }
    }

    @Test
    void supportsPauseResumeDrainAndCancelPreservingPriorSettledHistory() throws Exception {
        // 1. Turn 1 succeeds, Turn 2 gets cancelled mid-flight and settled -> Turn 3 still sees
        // Turn 1.
        var turn2Entered = new CountDownLatch(1);
        var turn2Release = new CountDownLatch(1);
        var seenInTurn3 = new AtomicReference<String>();
        var callSeq = new AtomicInteger();

        ChatModel cancelModel =
                prompt -> {
                    int n = callSeq.incrementAndGet();
                    String joined =
                            prompt.getInstructions().stream()
                                    .map(m -> m.getMessageType().name() + ":" + m.getText())
                                    .collect(Collectors.joining("|"));
                    if (n == 1) {
                        return new ChatResponse(
                                List.of(new Generation(new AssistantMessage("ans-1"))));
                    }
                    if (n == 2) {
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .toolCalls(
                                                                List.of(
                                                                        new AssistantMessage
                                                                                .ToolCall(
                                                                                "c-hitl",
                                                                                "function",
                                                                                "confirm_op",
                                                                                "{}")))
                                                        .build())));
                    }
                    seenInTurn3.set(joined);
                    return new ChatResponse(List.of(new Generation(new AssistantMessage("ans-3"))));
                };

        ToolCallback hitlTool =
                new ToolCallback() {
                    private final org.springframework.ai.tool.definition.ToolDefinition def =
                            DefaultToolDefinition.builder()
                                    .name("confirm_op")
                                    .description("Needs confirm")
                                    .inputSchema("{\"type\":\"object\"}")
                                    .build();
                    private final org.springframework.ai.tool.metadata.ToolMetadata meta =
                            DefaultToolMetadata.builder().build();

                    @Override
                    public org.springframework.ai.tool.definition.ToolDefinition
                            getToolDefinition() {
                        return def;
                    }

                    @Override
                    public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() {
                        return meta;
                    }

                    @Override
                    public String call(String toolInput) {
                        return "executed";
                    }
                };

        var adapter =
                SpringAiChatClientAdapter.builder(
                                b -> ChatClient.builder(cancelModel).defaultToolCallbacks(hitlTool))
                        .confirmationRequired(call -> "confirm_op".equals(call.name()))
                        .build();

        try (var backend = LocalBackend.open(tempDir.resolve("cancel.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "cancel-hist"), SpringAiChatClientAdapter.HARNESS);
            var t1 =
                    session.mainThread()
                            .submit("t1", "remember secret-42")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, t1.status());

            // Start Turn 2 which parks in HITL WAITING with partialTurn messages + pending
            // interaction.
            var t2 = session.mainThread().submit("t2", "do dangerous op");
            TurnView t2Wait = waitForStatus(t2, TurnStatus.WAITING);
            assertEquals(1, t2.pendingInteractions().size());

            // Cancel Turn 2 -> settle(CANCELLED) clears Turn 2 state and preserves Turn 1.
            t2.cancel("cancel-t2");
            TurnView t2Cancelled =
                    t2.await(Duration.ofSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.CANCELLED, t2Cancelled.status());
            assertTrue(t2.pendingInteractions().isEmpty());

            // Turn 3 sees ONLY settled Turn 1 messages + Turn 3 input (no Turn 2 leftovers).
            var t3 =
                    session.mainThread()
                            .submit("t3", "what did I ask in turn 1?")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, t3.status());
            assertTrue(seenInTurn3.get().contains("USER:remember secret-42"));
            assertTrue(seenInTurn3.get().contains("ASSISTANT:ans-1"));
            assertTrue(!seenInTurn3.get().contains("do dangerous op"));
        }

        // 2. Host draining stops safely at boundary and resumes cleanly on next runtime.
        var toolEntered = new CountDownLatch(1);
        var toolRelease = new CountDownLatch(1);
        var drainTool =
                simpleCallback(
                        "drain_step",
                        args -> {
                            toolEntered.countDown();
                            try {
                                toolRelease.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            return "step-done";
                        });
        ToolCallback wrappedDrainTool =
                new ToolCallback() {
                    @Override
                    public org.springframework.ai.tool.definition.ToolDefinition
                            getToolDefinition() {
                        return drainTool.getToolDefinition();
                    }

                    @Override
                    public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() {
                        return drainTool.getToolMetadata();
                    }

                    @Override
                    public String call(String toolInput) {
                        toolEntered.countDown();
                        try {
                            toolRelease.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return "step-done";
                    }
                };
        ChatModel drainModel =
                prompt -> {
                    boolean hasTool =
                            prompt.getInstructions().stream()
                                    .anyMatch(ToolResponseMessage.class::isInstance);
                    if (!hasTool) {
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .toolCalls(
                                                                List.of(
                                                                        new AssistantMessage
                                                                                .ToolCall(
                                                                                "c-d",
                                                                                "function",
                                                                                "drain_step",
                                                                                "{}")))
                                                        .build())));
                    }
                    return new ChatResponse(
                            List.of(new Generation(new AssistantMessage("drained-resumed-ok"))));
                };
        var drainAdapter =
                SpringAiChatClientAdapter.builder(
                                b ->
                                        ChatClient.builder(drainModel)
                                                .defaultToolCallbacks(wrappedDrainTool))
                        .build();
        Path drainDb = tempDir.resolve("drain.db");
        var drainKey = new SessionKey("ns", "drain-sess");
        String drainTurnId;
        try (var backend = LocalBackend.open(drainDb);
                var r1 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", drainAdapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r1.start();
            var turn =
                    r1.createSession(drainKey, SpringAiChatClientAdapter.HARNESS)
                            .mainThread()
                            .submit("req-drain", "run tool");
            drainTurnId = turn.turnId();
            assertTrue(toolEntered.await(5, TimeUnit.SECONDS));

            var drainFuture =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return r1.drain(Duration.ofSeconds(5));
                                } catch (InterruptedException e) {
                                    throw new RuntimeException(e);
                                }
                            });
            Thread.sleep(60);
            toolRelease.countDown();
            assertTrue(drainFuture.get(5, TimeUnit.SECONDS));
        }

        try (var backend = LocalBackend.open(drainDb);
                var r2 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", drainAdapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r2.start();
            TurnView done =
                    r2.getSession(drainKey)
                            .mainThread()
                            .getTurn(drainTurnId)
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertTrue(
                    done.output()
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText()
                            .contains("drained-resumed-ok"));
        }
    }

    @Test
    void fencesStaleLeaseWithoutLaunchingFurtherTools() throws Exception {
        Path db = tempDir.resolve("fenced.db");
        var tool1Count = new AtomicInteger();
        var tool2Count = new AtomicInteger();
        var allowTool1 = new AtomicBoolean(true);
        var enteredTool1 = new CountDownLatch(1);
        var releaseTool1 = new CountDownLatch(1);

        ToolCallback t1 =
                new ToolCallback() {
                    private final org.springframework.ai.tool.definition.ToolDefinition def =
                            DefaultToolDefinition.builder()
                                    .name("step_one")
                                    .description("step one")
                                    .inputSchema("{\"type\":\"object\"}")
                                    .build();
                    private final org.springframework.ai.tool.metadata.ToolMetadata meta =
                            DefaultToolMetadata.builder().build();

                    @Override
                    public org.springframework.ai.tool.definition.ToolDefinition
                            getToolDefinition() {
                        return def;
                    }

                    @Override
                    public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() {
                        return meta;
                    }

                    @Override
                    public String call(String toolInput) {
                        tool1Count.incrementAndGet();
                        if (allowTool1.get()) {
                            enteredTool1.countDown();
                            try {
                                releaseTool1.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return "t1-ok";
                    }
                };
        ToolCallback t2 =
                simpleCallback(
                        "step_two",
                        args -> {
                            tool2Count.incrementAndGet();
                            return "t2-ok";
                        });

        ChatModel model =
                prompt -> {
                    boolean hasToolResp =
                            prompt.getInstructions().stream()
                                    .anyMatch(ToolResponseMessage.class::isInstance);
                    if (!hasToolResp) {
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .toolCalls(
                                                                List.of(
                                                                        new AssistantMessage
                                                                                .ToolCall(
                                                                                "c1",
                                                                                "function",
                                                                                "step_one",
                                                                                "{}"),
                                                                        new AssistantMessage
                                                                                .ToolCall(
                                                                                "c2",
                                                                                "function",
                                                                                "step_two",
                                                                                "{}")))
                                                        .build())));
                    }
                    return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
                };

        var adapter =
                SpringAiChatClientAdapter.builder(
                                b -> ChatClient.builder(model).defaultToolCallbacks(t1, t2))
                        .localToolRecovery(Map.of("step_one", LocalToolRecovery.Replay.SAFE))
                        .build();

        try (var backend = LocalBackend.open(db)) {
            String turnId;
            var sessionKey = new SessionKey("ns", "fence");
            var threadKey = new ThreadKey(sessionKey, "main");
            try (var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                            .pollInterval(Duration.ofMillis(10))
                            .build()) {
                var s = runtime.createSession(sessionKey, SpringAiChatClientAdapter.HARNESS);
                turnId = s.mainThread().submit("req-f", "run sequence").turnId();
            }

            Lease staleLease =
                    backend.claim(threadKey, "stale-host", Duration.ofMillis(500)).orElseThrow();
            var staleCtx = new HarnessContext(backend, staleLease, new AtomicBoolean(false));
            var staleExec = CompletableFuture.runAsync(() -> adapter.execute(staleCtx));

            assertTrue(enteredTool1.await(5, TimeUnit.SECONDS));
            // Wait past stale lease TTL, then claim newer epoch on fresh host.
            Thread.sleep(560);
            Lease newerLease =
                    backend.claim(threadKey, "fresh-host", Duration.ofSeconds(5)).orElseThrow();
            assertTrue(newerLease.epoch() > staleLease.epoch());

            // Release stale host from tool1: its local-done commit MUST be rejected with FENCED,
            // and tool2 MUST NOT run.
            releaseTool1.countDown();
            var staleErr =
                    assertThrows(
                            java.util.concurrent.ExecutionException.class,
                            () -> staleExec.get(5, TimeUnit.SECONDS));
            var fenced = assertInstanceOf(DurableException.class, staleErr.getCause());
            assertEquals(DurableException.Code.FENCED, fenced.code());
            assertEquals(0, tool2Count.get());

            // Fresh host recovers cleanly (SAFE tool1 replays + tool2 executes + Turn completes
            // SUCCEEDED).
            allowTool1.set(false);
            var freshCtx = new HarnessContext(backend, newerLease, new AtomicBoolean(false));
            adapter.execute(freshCtx);
            assertEquals(TurnStatus.SUCCEEDED, backend.turn(threadKey, turnId).status());
            assertEquals(1, tool2Count.get());
        }
    }

    private static ToolCallback simpleCallback(
            String name, java.util.function.Function<String, String> handler) {
        var def =
                DefaultToolDefinition.builder()
                        .name(name)
                        .description(name)
                        .inputSchema("{\"type\":\"object\"}")
                        .build();
        var meta = DefaultToolMetadata.builder().build();
        return new ToolCallback() {
            @Override
            public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
                return def;
            }

            @Override
            public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() {
                return meta;
            }

            @Override
            public String call(String toolInput) {
                return handler.apply(toolInput);
            }
        };
    }

    private static TurnView waitForStatus(DurableTurn turn, TurnStatus expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        TurnView last = null;
        while (System.nanoTime() < deadline) {
            last = turn.status();
            if (last.status() == expected) {
                return last;
            }
            Thread.sleep(15);
        }
        throw new AssertionError("Expected Turn status " + expected + " but was " + last);
    }
}
