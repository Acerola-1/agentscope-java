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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.CheckpointRestore;
import io.agentscope.durable.DurableTypes.CheckpointView;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.codec.NativeCheckpointCodec;
import io.agentscope.durable.saa.common.SpringAiMessages;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.function.FunctionToolCallback;

class ChatClientCheckpointsTest {

    @TempDir Path tempDir;

    @Test
    void restoresForksThreadsAndSessionsWithoutConstructingChatClient() throws Exception {
        var clientBuildCount = new AtomicInteger();
        var modelCallCount = new AtomicInteger();

        ChatModel memoryEchoModel =
                prompt -> {
                    modelCallCount.incrementAndGet();
                    String history =
                            prompt.getInstructions().stream()
                                    .filter(m -> m instanceof UserMessage)
                                    .map(m -> ((UserMessage) m).getText())
                                    .collect(Collectors.joining("|"));
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            AssistantMessage.builder()
                                                    .content("seen=" + history)
                                                    .build())));
                };

        var adapter =
                SpringAiChatClientAdapter.builder(
                                binding -> {
                                    clientBuildCount.incrementAndGet();
                                    return ChatClient.builder(memoryEchoModel);
                                })
                        .build();

        try (var backend = LocalBackend.open(tempDir.resolve("checkpoints.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .checkpoints(
                                        SpringAiChatClientAdapter.HARNESS,
                                        ChatClientCheckpoints::restore)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var sourceSessionKey = new SessionKey("ns", "s-main");
            var session =
                    runtime.createSession(sourceSessionKey, SpringAiChatClientAdapter.HARNESS);
            var mainThread = session.mainThread();

            // Turn 1
            var t1 =
                    mainThread
                            .submit("req-1", "alpha")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, t1.status());

            // Capture settled checkpoint position after Turn 1
            var cpAfterTurn1 = mainThread.checkpoints(0, 20);
            assertFalse(cpAfterTurn1.isEmpty());
            long turn1Position =
                    Long.parseLong(cpAfterTurn1.get(cpAfterTurn1.size() - 1).position());

            // Turn 2 adds "beta" to main thread
            var t2 =
                    mainThread
                            .submit("req-2", "beta")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, t2.status());
            var cpAfterTurn2 = mainThread.checkpoints(0, 20);
            long turn2Position =
                    Long.parseLong(cpAfterTurn2.get(cpAfterTurn2.size() - 1).position());

            int buildsBeforeOps = clientBuildCount.get();
            int callsBeforeOps = modelCallCount.get();

            // 1. fork thread from Turn 1 checkpoint (backend-only: zero ChatClient/model calls)
            var forkedThreadKey = new ThreadKey(sourceSessionKey, "forked-branch");
            var forkedThread = mainThread.fork(turn1Position, forkedThreadKey, "req-fork-thread");
            assertEquals(buildsBeforeOps, clientBuildCount.get());
            assertEquals(callsBeforeOps, modelCallCount.get());

            // 2. forkSession from Turn 1 checkpoint (backend-only: zero ChatClient/model calls)
            var forkedSessionKey = new SessionKey("ns", "s-forked");
            var forkedSession = mainThread.forkSession(turn1Position, forkedSessionKey, "req-fs");
            assertEquals(buildsBeforeOps, clientBuildCount.get());
            assertEquals(callsBeforeOps, modelCallCount.get());

            // 3. restore main thread back to Turn 1 checkpoint (backend-only: zero ChatClient/model
            // calls)
            var receipt = mainThread.restore(turn1Position, turn2Position, "req-restore");
            assertNotNull(receipt.commitId());
            assertEquals(buildsBeforeOps, clientBuildCount.get());
            assertEquals(callsBeforeOps, modelCallCount.get());

            // Continue turns on all three independently and verify rebound metadata & history
            var restoredTurn3 =
                    mainThread
                            .submit("req-3", "gamma")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, restoredTurn3.status());
            assertEquals(
                    "seen=alpha|gamma",
                    restoredTurn3.output().path("content").get(0).path("text").asText());

            var forkedTurn =
                    forkedThread
                            .submit("req-f1", "delta")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, forkedTurn.status());
            assertEquals(
                    "seen=alpha|delta",
                    forkedTurn.output().path("content").get(0).path("text").asText());

            var forkedSessTurn =
                    forkedSession
                            .mainThread()
                            .submit("req-fs1", "epsilon")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, forkedSessTurn.status());
            assertEquals(
                    "seen=alpha|epsilon",
                    forkedSessTurn.output().path("content").get(0).path("text").asText());

            // Verify persisted checkpoint metadata is cleanly rebound on forked thread & session
            var forkedSessionCp =
                    ChatClientCheckpoint.fromJson(
                            backend.checkpoint(
                                            forkedSession.mainThread().key(),
                                            Long.parseLong(
                                                    forkedSession
                                                            .mainThread()
                                                            .checkpoints(0, 20)
                                                            .get(0)
                                                            .position()))
                                    .checkpoint());
            assertEquals("s-forked", forkedSessionCp.sessionId());
            assertEquals("main", forkedSessionCp.threadId());
            assertEquals("ns", forkedSessionCp.namespace());
        }
    }

    @Test
    void rejectsUnsettledCheckpointsWithConflictAndSupportsCodecInspection() throws Exception {
        // Part A: Live unsettled checkpoint from HITL WAITING state
        @SuppressWarnings("unchecked")
        Class<Map<String, Object>> mapType = (Class<Map<String, Object>>) (Class<?>) Map.class;
        var confirmTool =
                FunctionToolCallback.<Map<String, Object>, String>builder(
                                "danger_op", input -> "ok")
                        .inputType(mapType)
                        .build();
        ChatModel hitlModel =
                prompt ->
                        new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .content("")
                                                        .toolCalls(
                                                                List.of(
                                                                        new AssistantMessage
                                                                                .ToolCall(
                                                                                "c-u",
                                                                                "function",
                                                                                "danger_op",
                                                                                "{}")))
                                                        .build())));
        var adapter =
                SpringAiChatClientAdapter.builder(
                                b ->
                                        ChatClient.builder(hitlModel)
                                                .defaultToolCallbacks(confirmTool))
                        .confirmationRequired(call -> "danger_op".equals(call.name()))
                        .build();

        try (var backend = LocalBackend.open(tempDir.resolve("unsettled.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .checkpoints(
                                        SpringAiChatClientAdapter.HARNESS,
                                        ChatClientCheckpoints::restore)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var sk = new SessionKey("ns", "unsettled");
            var thread = runtime.createSession(sk, SpringAiChatClientAdapter.HARNESS).mainThread();
            var turn = thread.submit("req-u", "run danger op");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (turn.status().status() != TurnStatus.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(15);
            }
            assertEquals(TurnStatus.WAITING, turn.status().status());

            var cps = thread.checkpoints(0, 20);
            assertFalse(cps.isEmpty());
            long unsettledPos = Long.parseLong(cps.get(cps.size() - 1).position());
            CheckpointView view = backend.checkpoint(thread.key(), unsettledPos);
            assertFalse(view.settled());

            DurableException forkErr =
                    assertThrows(
                            DurableException.class,
                            () ->
                                    thread.fork(
                                            unsettledPos,
                                            new ThreadKey(sk, "bad-fork"),
                                            "req-bad-fork"));
            assertEquals(DurableException.Code.CONFLICT, forkErr.code());

            DurableException directErr =
                    assertThrows(
                            DurableException.class,
                            () ->
                                    ChatClientCheckpoints.restore(
                                            backend,
                                            new CheckpointRestore(
                                                    thread.key(),
                                                    unsettledPos,
                                                    new ThreadSpec(
                                                            new ThreadKey(sk, "bad-direct"),
                                                            new ThreadBinding(
                                                                    SpringAiChatClientAdapter
                                                                            .HARNESS,
                                                                    "1.0",
                                                                    ChatClientCheckpoint.FORMAT)),
                                                    0L,
                                                    "req-bad-direct",
                                                    false)));
            assertEquals(DurableException.Code.CONFLICT, directErr.code());
        }

        // Part B: Direct NativeCheckpointCodec unit checks (settled vs non-null turnState)
        var codec = ChatClientCheckpoints.codec();
        assertEquals(SpringAiChatClientAdapter.HARNESS, codec.harnessType());

        var settledCp =
                new ChatClientCheckpoint(
                        ChatClientCheckpoint.FORMAT,
                        "s1",
                        "main",
                        "ns",
                        List.of(
                                SpringAiMessages.encode(
                                        UserMessage.builder().text("hi").build(), "m1")),
                        null);
        var settledInspection =
                codec.inspect(
                        new NativeCheckpointCodec.Event(
                                ChatClientCheckpoint.FORMAT,
                                null,
                                false,
                                settledCp.toJson().toString()));
        assertTrue(settledInspection.checkpoint());
        assertTrue(settledInspection.settled());

        var baseline =
                codec.baseline(
                        settledCp.toJson().toString(),
                        "s2",
                        "t2",
                        "u1",
                        true,
                        Map.of("namespace", "ns"));
        var rebound = ChatClientCheckpoint.fromJson(DurableJson.parse(baseline.payloadJson()));
        assertEquals("s2", rebound.sessionId());
        assertEquals("t2", rebound.threadId());
        assertEquals("ns", rebound.namespace());
        assertTrue(rebound.isSettled());

        var unsettledCp =
                new ChatClientCheckpoint(
                        ChatClientCheckpoint.FORMAT,
                        "s1",
                        "main",
                        "ns",
                        List.of(),
                        new ChatClientCheckpoint.TurnState(
                                "turn-1", 0, 0, "m1", List.of(), Map.of(), List.of()));
        var codecErr =
                assertThrows(
                        DurableException.class,
                        () ->
                                codec.baseline(
                                        unsettledCp.toJson().toString(),
                                        "s2",
                                        "t2",
                                        null,
                                        true,
                                        Map.of()));
        assertEquals(DurableException.Code.CONFLICT, codecErr.code());
    }
}
