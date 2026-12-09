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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agui.DurableAguiEventAdapter;
import io.agentscope.durable.claude.ClaudeEventAdapter;
import io.agentscope.durable.saa.common.ThinkingPolicy;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.sandbox.DirectSandboxExecutor;
import io.agentscope.extensions.durable.sandbox.SandboxOperation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/**
 * Real two-JVM process crash recovery test for {@link SpringAiChatClientAdapter} backed by SQLite
 * and {@link DirectSandboxExecutor}.
 */
@Timeout(60)
class SpringAiChatClientProcessRecoveryTest {
    private static final SessionKey SESSION_KEY = new SessionKey("ns-proc", "s-proc");
    private static final String TOOL_CALL_ID = "call-proc-1";

    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"during-tool", "finish-while-down"})
    void replacementJvmRecoversOriginalTurnExecutionAndMultiTurnHistory(String mode)
            throws Exception {
        Path dbFile = directory.resolve("brain.db");
        Path workspace = Files.createDirectories(directory.resolve("sandbox"));
        Path modelCallsFile = directory.resolve("model-calls.log");
        Path stateFile = directory.resolve("handoff-state.txt");
        Path readyMarker = directory.resolve("brain1-ready.txt");
        Path brain1Log = directory.resolve("brain1.log");
        Path brain2Log = directory.resolve("brain2.log");

        String classpath =
                System.getProperty(
                        "surefire.test.class.path", System.getProperty("java.class.path"));
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        Process brain1 = null;
        Process brain2 = null;
        try {
            brain1 =
                    new ProcessBuilder(
                                    javaBin,
                                    "-cp",
                                    classpath,
                                    SpringAiChatClientProcessRecoveryTest.class.getName(),
                                    "brain1",
                                    dbFile.toString(),
                                    workspace.toString(),
                                    modelCallsFile.toString(),
                                    stateFile.toString(),
                                    readyMarker.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(brain1Log.toFile())
                            .start();

            awaitFile(readyMarker, Duration.ofSeconds(20));
            awaitFile(workspace.resolve("started"), Duration.ofSeconds(20));
            assertFalse(
                    Files.exists(workspace.resolve("effect")),
                    "Side effect must not fire before allow gate");

            // Simulate sudden crash (SIGKILL) of Brain JVM 1 while Turn 1 is WAITING on sandbox.
            brain1.destroyForcibly();
            assertTrue(brain1.waitFor(10, TimeUnit.SECONDS));

            if ("finish-while-down".equals(mode)) {
                // Sandbox finishes while no Brain JVM is running.
                Files.writeString(workspace.resolve("allow"), "go");
                awaitFile(workspace.resolve("effect"), Duration.ofSeconds(15));
                // Give durable-executions.py a moment to flush terminal journal state before
                // Brain2.
                Thread.sleep(200);
            }

            brain2 =
                    new ProcessBuilder(
                                    javaBin,
                                    "-cp",
                                    classpath,
                                    SpringAiChatClientProcessRecoveryTest.class.getName(),
                                    "brain2",
                                    dbFile.toString(),
                                    workspace.toString(),
                                    modelCallsFile.toString(),
                                    stateFile.toString(),
                                    readyMarker.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(brain2Log.toFile())
                            .start();

            if ("during-tool".equals(mode)) {
                // Release the sandbox gate after Brain JVM 2 has already started takeover polling.
                Thread.sleep(300);
                Files.writeString(workspace.resolve("allow"), "go");
            }

            assertTrue(
                    brain2.waitFor(30, TimeUnit.SECONDS),
                    () -> "Brain JVM 2 timed out. Log:\n" + readLogQuietly(brain2Log));
            assertEquals(
                    0,
                    brain2.exitValue(),
                    () -> "Brain JVM 2 failed. Log:\n" + readLogQuietly(brain2Log));

            List<String> lines = Files.readAllLines(stateFile);
            assertTrue(lines.size() >= 2, () -> "Unexpected handoff state: " + lines);
            String[] phase1 = lines.get(0).split(",");
            String[] phase2 = lines.get(lines.size() - 1).split(",");
            assertEquals("brain1", phase1[0]);
            assertEquals("brain2", phase2[0]);
            // Original Turn ID and Hands executionId are preserved across JVM crash & takeover.
            assertEquals(phase1[1], phase2[1], "Turn ID must match across JVMs");
            assertEquals(phase1[2], phase2[2], "executionId must match across JVMs");

            // Side effect executed strictly once and committed LLM round 1 never re-ran.
            assertEquals("once", Files.readString(workspace.resolve("effect")));
            List<String> modelCalls = Files.readAllLines(modelCallsFile);
            assertEquals(
                    List.of("turn1-round1", "turn1-round2", "turn2-round1"),
                    modelCalls,
                    () -> "Expected exact 3 LLM calls across 2 turns, got: " + modelCalls);

            // Inspect persisted Turn state and verify AG-UI / Claude event projection
            // compatibility.
            try (var backend = LocalBackend.open(dbFile);
                    var observerRuntime =
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness(
                                            SpringAiChatClientAdapter.HARNESS,
                                            "1.0",
                                            adapterFor(
                                                    workspace,
                                                    modelCallsFile,
                                                    Duration.ofSeconds(15)))
                                    .checkpoints(
                                            SpringAiChatClientAdapter.HARNESS,
                                            ChatClientCheckpoints::restore)
                                    .build()) {
                var session = observerRuntime.getSession(SESSION_KEY);
                TurnView t1 = session.getTurn(phase1[1]).status();
                assertEquals(TurnStatus.SUCCEEDED, t1.status());
                assertEquals(
                        "Sandbox completed: recovered_ok",
                        t1.output().path("content").get(0).path("text").asText());
                assertEquals(
                        ToolExecutionStatus.SUCCEEDED,
                        session.getTurn(phase1[1]).getToolCall(TOOL_CALL_ID).status());

                var turn2View = session.mainThread().getTurn(phase2[3]).status();
                assertEquals(TurnStatus.SUCCEEDED, turn2View.status());
                assertTrue(
                        turn2View
                                .output()
                                .path("content")
                                .get(0)
                                .path("text")
                                .asText()
                                .contains("history_ok"));

                var events = session.mainThread().listEvents(null, 100);
                assertFalse(events.events().isEmpty());

                var projection = new EventProjection(SESSION_KEY);
                var agui = new DurableAguiEventAdapter();
                var claude = new ClaudeEventAdapter();
                var aguiEvents = new ArrayList<AguiEvent>();
                var claudeEvents = new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                for (var pub : events.events()) {
                    projection.accept(pub);
                    assertNotNull(projection.value());
                    var streamEvent = new SessionStreamEvent.Committed(pub);
                    aguiEvents.addAll(agui.map(streamEvent));
                    claudeEvents.addAll(claude.map(streamEvent));
                }
                assertFalse(aguiEvents.isEmpty(), "Expected AG-UI projected events");
                assertFalse(claudeEvents.isEmpty(), "Expected Claude projected events");
            }
        } finally {
            if (brain1 != null) {
                brain1.destroyForcibly();
            }
            if (brain2 != null) {
                brain2.destroyForcibly();
            }
            // Ensure detached sandbox command can terminate cleanly if a failure aborted early.
            if (Files.exists(workspace.resolve("started"))
                    && !Files.exists(workspace.resolve("allow"))) {
                Files.writeString(workspace.resolve("allow"), "cleanup");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String role = args[0];
        Path dbFile = Path.of(args[1]);
        Path workspace = Path.of(args[2]);
        Path modelCallsFile = Path.of(args[3]);
        Path stateFile = Path.of(args[4]);
        Path readyMarker = Path.of(args[5]);

        var executor =
                new DirectSandboxExecutor(
                        "proc-sandbox",
                        (request, command) -> {
                            var proc =
                                    new ProcessBuilder("sh", "-c", command)
                                            .directory(workspace.toFile())
                                            .start();
                            String out =
                                    new String(
                                            proc.getInputStream().readAllBytes(),
                                            StandardCharsets.UTF_8);
                            if (!proc.waitFor(15, TimeUnit.SECONDS) || proc.exitValue() != 0) {
                                throw new IllegalStateException("Sandbox control failed: " + out);
                            }
                            return out;
                        });

        var adapter = adapterFor(workspace, modelCallsFile, Duration.ofSeconds(15));
        try (var backend = LocalBackend.open(dbFile);
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .checkpoints(
                                        SpringAiChatClientAdapter.HARNESS,
                                        ChatClientCheckpoints::restore)
                                .executor("sandbox", executor)
                                .leaseDuration(Duration.ofSeconds(1))
                                .pollInterval(Duration.ofMillis(20))
                                .build()) {
            runtime.start();
            var threadKey = new ThreadKey(SESSION_KEY, "main");
            if ("brain1".equals(role)) {
                var session = runtime.createSession(SESSION_KEY, SpringAiChatClientAdapter.HARNESS);
                var turn = session.submit("req-proc-1", "execute sandbox task");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (System.nanoTime() < deadline) {
                    if (turn.status().status() == TurnStatus.WAITING
                            && Files.exists(workspace.resolve("started"))
                            && turn.getToolCall(TOOL_CALL_ID) != null
                            && turn.getToolCall(TOOL_CALL_ID).executionId() != null) {
                        String execId = turn.getToolCall(TOOL_CALL_ID).executionId();
                        Files.writeString(
                                stateFile,
                                "brain1," + turn.turnId() + "," + execId + "\n",
                                StandardOpenOption.CREATE,
                                StandardOpenOption.APPEND);
                        Files.writeString(readyMarker, "ready\n");
                        Thread.sleep(60_000);
                        return;
                    }
                    Thread.sleep(20);
                }
                throw new IllegalStateException(
                        "brain1 timed out waiting for sandbox; failure="
                                + runtime.lastFailure(threadKey));
            }

            // brain2: take over Turn 1 and run follow-up Turn 2 on the same Thread.
            var session = runtime.getSession(SESSION_KEY);
            var turn1 = session.submit("req-proc-1", "execute sandbox task");
            TurnView done1 =
                    turn1.await(Duration.ofSeconds(20))
                            .toCompletableFuture()
                            .get(20, TimeUnit.SECONDS);
            if (done1.status() != TurnStatus.SUCCEEDED) {
                throw new IllegalStateException("Turn 1 recovery status: " + done1.status());
            }
            String execId = turn1.getToolCall(TOOL_CALL_ID).executionId();

            var turn2 = session.submit("req-proc-2", "verify prior turn context");
            TurnView done2 =
                    turn2.await(Duration.ofSeconds(15))
                            .toCompletableFuture()
                            .get(15, TimeUnit.SECONDS);
            if (done2.status() != TurnStatus.SUCCEEDED) {
                throw new IllegalStateException("Turn 2 failed: " + done2.status());
            }
            Files.writeString(
                    stateFile,
                    "brain2," + turn1.turnId() + "," + execId + "," + turn2.turnId() + "\n",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }

    private static SpringAiChatClientAdapter adapterFor(
            Path workspace, Path modelCallsFile, Duration timeout) {
        var toolBinding =
                SandboxOperation.EXEC.bind(
                        "sandbox.exec", "v1", "sandbox", "Run a command in sandbox");
        String cmd =
                "printf ready > started; while [ ! -f allow ]; do sleep 0.05; done; "
                        + "printf once >> effect; printf recovered_ok";
        String argsJson =
                DurableJson.value(Map.of("command", cmd, "timeout_seconds", timeout.toSeconds()))
                        .toString();

        ChatModel model =
                new ChatModel() {
                    @Override
                    public ChatResponse call(Prompt prompt) {
                        List<Message> history = prompt.getInstructions();
                        boolean hasTurn2 =
                                history.stream()
                                        .anyMatch(
                                                m ->
                                                        m instanceof UserMessage u
                                                                && "verify prior turn context"
                                                                        .equals(u.getText()));
                        if (hasTurn2) {
                            recordCall(modelCallsFile, "turn2-round1");
                            boolean sawTurn1User =
                                    history.stream()
                                            .anyMatch(
                                                    m ->
                                                            m instanceof UserMessage u
                                                                    && "execute sandbox task"
                                                                            .equals(u.getText()));
                            boolean sawTurn1Assistant =
                                    history.stream()
                                            .anyMatch(
                                                    m ->
                                                            m instanceof AssistantMessage a
                                                                    && "Sandbox completed: recovered_ok"
                                                                            .equals(a.getText()));
                            boolean sawToolOutput =
                                    findToolResponse(history) != null
                                            && findToolResponse(history)
                                                    .responseData()
                                                    .contains("recovered_ok");
                            String text =
                                    sawTurn1User && sawTurn1Assistant && sawToolOutput
                                            ? "history_ok"
                                            : "history_mismatch:u="
                                                    + sawTurn1User
                                                    + ",a="
                                                    + sawTurn1Assistant
                                                    + ",t="
                                                    + sawToolOutput;
                            return new ChatResponse(
                                    List.of(
                                            new Generation(
                                                    AssistantMessage.builder()
                                                            .content(text)
                                                            .build())));
                        }

                        ToolResponseMessage.ToolResponse tr = findToolResponse(history);
                        if (tr == null) {
                            recordCall(modelCallsFile, "turn1-round1");
                            return new ChatResponse(
                                    List.of(
                                            new Generation(
                                                    AssistantMessage.builder()
                                                            .content("")
                                                            .toolCalls(
                                                                    List.of(
                                                                            new AssistantMessage
                                                                                    .ToolCall(
                                                                                    TOOL_CALL_ID,
                                                                                    "function",
                                                                                    "sandbox.exec",
                                                                                    argsJson)))
                                                            .build())));
                        }
                        recordCall(modelCallsFile, "turn1-round2");
                        String out = DurableJson.parse(tr.responseData()).path("output").asText();
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                AssistantMessage.builder()
                                                        .content("Sandbox completed: " + out)
                                                        .build())));
                    }

                    @Override
                    public Flux<ChatResponse> stream(Prompt prompt) {
                        return Flux.defer(() -> Flux.just(call(prompt)));
                    }
                };

        return SpringAiChatClientAdapter.builder(b -> ChatClient.builder(model))
                .toolBindings(List.of(toolBinding))
                .thinkingPolicy(new ThinkingPolicy(true, true))
                .build();
    }

    private static void recordCall(Path callsFile, String label) {
        try {
            Files.writeString(
                    callsFile, label + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to write model call log", ex);
        }
    }

    private static ToolResponseMessage.ToolResponse findToolResponse(List<Message> messages) {
        for (Message message : messages) {
            if (message instanceof ToolResponseMessage trm) {
                for (var resp : trm.getResponses()) {
                    if (TOOL_CALL_ID.equals(resp.id())) {
                        return resp;
                    }
                }
            }
        }
        return null;
    }

    private static void awaitFile(Path path, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!Files.exists(path)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for file: " + path);
            }
            Thread.sleep(20);
        }
    }

    private static String readLogQuietly(Path log) {
        try {
            return Files.exists(log) ? Files.readString(log) : "<missing>";
        } catch (Exception ex) {
            return ex.toString();
        }
    }
}
