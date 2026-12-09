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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.Executor;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.saa.common.LocalToolRecovery;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.metadata.DefaultToolMetadata;

class SpringAiChatClientToolsAndHitlTest {

    @TempDir Path tempDir;

    static final class SampleHitlTools {
        final AtomicInteger deleteCalls = new AtomicInteger();
        final AtomicInteger cmdCalls = new AtomicInteger();

        @Tool(name = "delete_file", description = "Delete a file", requiresConfirmation = true)
        public String deleteFile(String path) {
            deleteCalls.incrementAndGet();
            return "deleted:" + path;
        }

        @Tool(name = "run_cmd", description = "Run a shell command")
        public String runCmd(String cmd) {
            cmdCalls.incrementAndGet();
            return "ran:" + cmd;
        }
    }

    @Test
    void recoversHandsExternalToolAcrossRestartWithoutRebillingModelAndRejectsMissingSchema()
            throws Exception {
        Path db = tempDir.resolve("hands.db");
        var modelCalls = new AtomicInteger();
        ChatModel model =
                prompt -> {
                    int callNo = modelCalls.incrementAndGet();
                    List<Message> msgs = prompt.getInstructions();
                    boolean hasToolResult =
                            msgs.stream().anyMatch(ToolResponseMessage.class::isInstance);
                    if (!hasToolResult) {
                        var tc =
                                new AssistantMessage.ToolCall(
                                        "call-sb-1",
                                        "function",
                                        "sandbox.exec",
                                        "{\"cmd\":\"pwd\"}");
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .toolCalls(List.of(tc))
                                                        .build())));
                    }
                    ToolResponseMessage trm =
                            msgs.stream()
                                    .filter(ToolResponseMessage.class::isInstance)
                                    .map(ToolResponseMessage.class::cast)
                                    .findFirst()
                                    .orElseThrow();
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            new AssistantMessage(
                                                    "done:"
                                                            + trm.getResponses()
                                                                    .get(0)
                                                                    .responseData()))));
                };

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
                                        "Execute command in sandbox",
                                        "parameters",
                                        Map.of("type", "object"))),
                        DurableJson.value(Map.of("sandboxId", "sb-1")));

        var startedLatch = new CountDownLatch(1);
        var externalDone = new AtomicBoolean(false);
        var startCount = new AtomicInteger();
        var seenExecutionIds = new CopyOnWriteArrayList<String>();

        Executor stubExecutor =
                new Executor() {
                    @Override
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, true, false);
                    }

                    @Override
                    public ExecutionResult startExecution(ExecutionRequest request) {
                        startCount.incrementAndGet();
                        seenExecutionIds.add(request.executionId());
                        startedLatch.countDown();
                        return new ExecutionResult(ExecutionState.RUNNING, "handle-1", null, null);
                    }

                    @Override
                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        seenExecutionIds.add(request.executionId());
                        if (externalDone.get()) {
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    handle,
                                    DurableJson.value(Map.of("stdout", "/work")),
                                    null);
                        }
                        return new ExecutionResult(ExecutionState.RUNNING, handle, null, null);
                    }

                    @Override
                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        return new ExecutionResult(ExecutionState.CANCELLED, handle, null, null);
                    }
                };

        var adapter =
                SpringAiChatClientAdapter.builder(bindingCtx -> ChatClient.builder(model))
                        .toolBindings(List.of(binding))
                        .build();

        String turnId;
        var sessionKey = new SessionKey("ns", "hands-sess");
        try (var backend = LocalBackend.open(db);
                var runtime1 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .executor("sandbox", stubExecutor)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime1.start();
            var session = runtime1.createSession(sessionKey, SpringAiChatClientAdapter.HARNESS);
            var turn = session.mainThread().submit("req-h1", "check pwd");
            turnId = turn.turnId();
            assertTrue(startedLatch.await(5, TimeUnit.SECONDS));
            waitForStatus(turn, TurnStatus.WAITING);
            assertEquals(1, modelCalls.get());
            assertEquals(1, startCount.get());
        }

        // Simulate Hands completing while Brain was shut down, then start replacement Brain
        // JVM/runtime.
        externalDone.set(true);
        try (var backend = LocalBackend.open(db);
                var runtime2 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .executor("sandbox", stubExecutor)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime2.start();
            var turn2 = runtime2.getSession(sessionKey).mainThread().getTurn(turnId);
            TurnView done =
                    turn2.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(1, startCount.get());
            // Step 1 model call + Step 2 model call = 2 total (Step 1 was NOT re-invoked).
            assertEquals(2, modelCalls.get());
            assertTrue(seenExecutionIds.stream().distinct().count() == 1);
            String outText = done.output().path("content").get(0).path("text").asText();
            assertTrue(outText.contains("/work"));
        }

        // Missing schema for routed tool fails INCOMPATIBLE with 0 model calls.
        int callsBefore = modelCalls.get();
        var badRouterAdapter =
                SpringAiChatClientAdapter.builder(bindingCtx -> ChatClient.builder(model))
                        .executors(Map.of("missing.tool", "sandbox"))
                        .build();
        try (var backend = LocalBackend.open(tempDir.resolve("bad-schema.db"));
                var badRuntime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", badRouterAdapter)
                                .executor("sandbox", stubExecutor)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            badRuntime.start();
            var badKey = new SessionKey("ns", "bad");
            var s = badRuntime.createSession(badKey, SpringAiChatClientAdapter.HARNESS);
            s.mainThread().submit("r-bad", "go");
            var threadKey = new ThreadKey(badKey, "main");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Throwable failure = null;
            while (System.nanoTime() < deadline) {
                failure = badRuntime.lastFailure(threadKey);
                if (failure != null) {
                    break;
                }
                Thread.sleep(15);
            }
            var incompat =
                    org.junit.jupiter.api.Assertions.assertInstanceOf(
                            DurableException.class, failure);
            assertEquals(DurableException.Code.INCOMPATIBLE, incompat.code());
            assertEquals(callsBefore, modelCalls.get());
            assertTrue(incompat.getMessage().contains("missing.tool"));
        }
    }

    @Test
    void handlesHitlConfirmationApproveAndDenyAcrossRestart() throws Exception {
        var tools = new SampleHitlTools();
        var modelCalls = new AtomicInteger();
        ChatModel hitlModel =
                prompt -> {
                    modelCalls.incrementAndGet();
                    var msgs = prompt.getInstructions();
                    ToolResponseMessage trm =
                            msgs.stream()
                                    .filter(ToolResponseMessage.class::isInstance)
                                    .map(ToolResponseMessage.class::cast)
                                    .findFirst()
                                    .orElse(null);
                    if (trm == null) {
                        boolean askCmd = msgs.get(0).getText().contains("cmd");
                        var tc =
                                askCmd
                                        ? new AssistantMessage.ToolCall(
                                                "c-cmd", "function", "run_cmd", "{\"cmd\":\"rm\"}")
                                        : new AssistantMessage.ToolCall(
                                                "c-del",
                                                "function",
                                                "delete_file",
                                                "{\"path\":\"/tmp/a\"}");
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .toolCalls(List.of(tc))
                                                        .build())));
                    }
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            new AssistantMessage(
                                                    "after-hitl:"
                                                            + trm.getResponses()
                                                                    .get(0)
                                                                    .responseData()))));
                };

        var adapter =
                SpringAiChatClientAdapter.builder(
                                b -> ChatClient.builder(hitlModel).defaultTools(tools))
                        .confirmationRequired(call -> "run_cmd".equals(call.name()))
                        .localToolRecovery(Map.of("delete_file", LocalToolRecovery.Replay.SAFE))
                        .build();

        // Scenario A: @Tool(requiresConfirmation = true) approved after restart.
        Path dbApprove = tempDir.resolve("hitl-approve.db");
        var keyApprove = new SessionKey("ns", "hitl-approve");
        String turnApproveId;
        String interactionApproveId;
        try (var backend = LocalBackend.open(dbApprove);
                var r1 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r1.start();
            var session = r1.createSession(keyApprove, SpringAiChatClientAdapter.HARNESS);
            var turn = session.mainThread().submit("req-a", "please delete file");
            turnApproveId = turn.turnId();
            waitForStatus(turn, TurnStatus.WAITING);
            var pending = turn.pendingInteractions();
            assertEquals(1, pending.size());
            assertEquals("confirmation", pending.get(0).kind());
            interactionApproveId = pending.get(0).id();
            assertEquals(0, tools.deleteCalls.get());
        }

        try (var backend = LocalBackend.open(dbApprove);
                var r2 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r2.start();
            var turn = r2.getSession(keyApprove).mainThread().getTurn(turnApproveId);
            turn.respond("resp-approve", interactionApproveId, true);
            TurnView done =
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(1, tools.deleteCalls.get());
            assertEquals(2, modelCalls.get());
            assertTrue(
                    done.output()
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText()
                            .contains("deleted:/tmp/a"));
        }

        // Scenario B: predicate rule denied without invoking tool.
        Path dbDeny = tempDir.resolve("hitl-deny.db");
        var keyDeny = new SessionKey("ns", "hitl-deny");
        try (var backend = LocalBackend.open(dbDeny);
                var r =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r.start();
            var session = r.createSession(keyDeny, SpringAiChatClientAdapter.HARNESS);
            var turn = session.mainThread().submit("req-d", "run cmd");
            waitForStatus(turn, TurnStatus.WAITING);
            var interaction = turn.pendingInteractions().get(0);
            turn.respond("resp-deny", interaction.id(), false);
            TurnView done =
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(0, tools.cmdCalls.get());
            String text = done.output().path("content").get(0).path("text").asText();
            assertTrue(text.contains("DENIED"));
        }
    }

    @Test
    void enforcesSafeReplayAndNeverUnknownReconciliationForInterruptedLocalTools()
            throws Exception {
        // 1. Replay.SAFE re-executes after interrupted first attempt across runtime restart.
        var safeExecCount = new AtomicInteger();
        var safeCrashLatch = new CountDownLatch(1);
        var safeBlockedLatch = new CountDownLatch(1);
        var crashSafeFirstCall = new AtomicBoolean(true);
        ToolCallback safeTool =
                blockingCallback(
                        "safe_lookup",
                        safeExecCount,
                        crashSafeFirstCall,
                        safeCrashLatch,
                        safeBlockedLatch);

        ChatModel safeModel = singleToolModel("c-safe", "safe_lookup");
        var safeAdapter =
                SpringAiChatClientAdapter.builder(
                                b -> ChatClient.builder(safeModel).defaultToolCallbacks(safeTool))
                        .localToolRecovery(Map.of("safe_lookup", LocalToolRecovery.Replay.SAFE))
                        .build();

        Path safeDb = tempDir.resolve("local-safe.db");
        var safeSessionKey = new SessionKey("ns", "local-safe");
        String safeTurnId;
        try (var backend = LocalBackend.open(safeDb);
                var r1 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", safeAdapter)
                                .leaseDuration(Duration.ofMillis(120))
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r1.start();
            var turn =
                    r1.createSession(safeSessionKey, SpringAiChatClientAdapter.HARNESS)
                            .mainThread()
                            .submit("req-s1", "go");
            safeTurnId = turn.turnId();
            assertTrue(safeCrashLatch.await(5, TimeUnit.SECONDS));
        } finally {
            safeBlockedLatch.countDown();
        }
        crashSafeFirstCall.set(false);
        Thread.sleep(160);
        try (var backend = LocalBackend.open(safeDb);
                var r2 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", safeAdapter)
                                .leaseDuration(Duration.ofMillis(120))
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r2.start();
            var turn = r2.getSession(safeSessionKey).mainThread().getTurn(safeTurnId);
            TurnView done =
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(2, safeExecCount.get());
            assertTrue(done.output().path("content").get(0).path("text").asText().contains("ok:2"));
        }

        // 2. Default Replay.NEVER parks as UNKNOWN -> NATIVE_TOOL_RECONCILIATION -> rejects wrong
        // signal -> completes after valid host reconciliation.
        var neverExecCount = new AtomicInteger();
        var neverCrashLatch = new CountDownLatch(1);
        var neverBlockedLatch = new CountDownLatch(1);
        var crashNeverFirstCall = new AtomicBoolean(true);
        ToolCallback neverTool =
                blockingCallback(
                        "charge_card",
                        neverExecCount,
                        crashNeverFirstCall,
                        neverCrashLatch,
                        neverBlockedLatch);

        ChatModel neverModel = singleToolModel("c-never", "charge_card");
        var neverAdapter =
                SpringAiChatClientAdapter.builder(
                                b -> ChatClient.builder(neverModel).defaultToolCallbacks(neverTool))
                        .build();

        Path neverDb = tempDir.resolve("local-never.db");
        var neverSessionKey = new SessionKey("ns", "local-never");
        String neverTurnId;
        try (var backend = LocalBackend.open(neverDb);
                var r1 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", neverAdapter)
                                .leaseDuration(Duration.ofMillis(120))
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r1.start();
            var turn =
                    r1.createSession(neverSessionKey, SpringAiChatClientAdapter.HARNESS)
                            .mainThread()
                            .submit("req-n1", "charge");
            neverTurnId = turn.turnId();
            assertTrue(neverCrashLatch.await(5, TimeUnit.SECONDS));
        } finally {
            neverBlockedLatch.countDown();
        }
        crashNeverFirstCall.set(false);
        Thread.sleep(160);

        try (var backend = LocalBackend.open(neverDb);
                var r2 =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", neverAdapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            r2.start();
            var session = r2.getSession(neverSessionKey);
            var turn = session.mainThread().getTurn(neverTurnId);
            TurnView waiting = waitForStatus(turn, TurnStatus.WAITING);
            assertEquals(WaitCondition.NATIVE_TOOL_RECONCILIATION, waiting.waiting().key());
            assertEquals(1, neverExecCount.get());

            // Submit mismatched reconciliation signal -> rejected, stays WAITING.
            var badRec =
                    new LocalToolRecovery.Reconciliation(
                            "rec-bad",
                            "audit://bad",
                            List.of(
                                    new LocalToolRecovery.Outcome(
                                            "wrong-id", "charge_card", "SUCCEEDED", "nope")));
            badRec.submit(backend, new ThreadKey(neverSessionKey, "main"), neverTurnId);
            Thread.sleep(100);
            assertEquals(TurnStatus.WAITING, turn.status().status());

            // Submit valid host reconciliation -> completes Turn without re-executing tool.
            var goodRec =
                    new LocalToolRecovery.Reconciliation(
                            "rec-good",
                            "audit://ledger-99",
                            List.of(
                                    new LocalToolRecovery.Outcome(
                                            "c-never", "charge_card", "SUCCEEDED", "charged-99")));
            goodRec.submit(backend, new ThreadKey(neverSessionKey, "main"), neverTurnId);
            TurnView done =
                    turn.await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, done.status());
            assertEquals(1, neverExecCount.get());
            assertTrue(
                    done.output()
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText()
                            .contains("charged-99"));
        }
    }

    private static ChatModel singleToolModel(String callId, String toolName) {
        return prompt -> {
            ToolResponseMessage trm =
                    prompt.getInstructions().stream()
                            .filter(ToolResponseMessage.class::isInstance)
                            .map(ToolResponseMessage.class::cast)
                            .findFirst()
                            .orElse(null);
            if (trm == null) {
                return new ChatResponse(
                        List.of(
                                new Generation(
                                        AssistantMessage.builder()
                                                .toolCalls(
                                                        List.of(
                                                                new AssistantMessage.ToolCall(
                                                                        callId,
                                                                        "function",
                                                                        toolName,
                                                                        "{}")))
                                                .build())));
            }
            return new ChatResponse(
                    List.of(
                            new Generation(
                                    new AssistantMessage(
                                            "result="
                                                    + trm.getResponses().get(0).responseData()))));
        };
    }

    private static ToolCallback blockingCallback(
            String name,
            AtomicInteger count,
            AtomicBoolean crashFirstCall,
            CountDownLatch enteredLatch,
            CountDownLatch releaseLatch) {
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
                int n = count.incrementAndGet();
                if (crashFirstCall.get()) {
                    enteredLatch.countDown();
                    try {
                        releaseLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    // Simulate sudden process/thread loss before tool result commit.
                    throw new DurableException(
                            DurableException.Code.UNAVAILABLE, "simulated crash");
                }
                return "ok:" + n;
            }
        };
    }

    private static TurnView waitForStatus(
            io.agentscope.durable.DurableTurn turn, TurnStatus expected)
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
