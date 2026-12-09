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
package io.agentscope.durable.examples.springai;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.saa.chatclient.ChatClientCheckpoints;
import io.agentscope.durable.saa.chatclient.SpringAiChatClientAdapter;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.sandbox.DirectSandboxExecutor;
import io.agentscope.extensions.durable.sandbox.SandboxOperation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * Offline two-JVM recovery demonstration pairing {@link SpringAiChatClientAdapter}, {@link
 * LocalBackend}, and {@link DirectSandboxExecutor}.
 */
@Component
public final class SpringAiChatClientExample implements ApplicationRunner {
    static final String FINAL_ANSWER = "Sandbox result applied: recovered";
    private static final String HARNESS = SpringAiChatClientAdapter.HARNESS;
    private static final String TOOL_CALL_ID = "sandbox-1";
    private static final String PROMPT = "Run the sandbox command";

    /** Summary recorded after running one phase of the example. */
    public record Result(
            SpringAiChatClientExampleProperties.Phase phase,
            String turnId,
            String executionId,
            TurnStatus turnStatus,
            ExecutionState executionState,
            boolean sideEffectPresent,
            String sideEffectContent,
            int modelInvocations,
            String answer) {}

    private final SpringAiChatClientExampleProperties properties;

    public SpringAiChatClientExample(SpringAiChatClientExampleProperties properties) {
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        var result = execute(properties.getPhase());
        System.out.printf(
                "spring-ai-chatclient verified phase=%s turn=%s executionId=%s turnStatus=%s"
                    + " executionState=%s sideEffectPresent=%s sideEffect=%s modelInvocations=%d"
                    + " answer=%s%n",
                result.phase(),
                result.turnId(),
                result.executionId(),
                result.turnStatus(),
                result.executionState(),
                result.sideEffectPresent(),
                result.sideEffectContent(),
                result.modelInvocations(),
                result.answer());
    }

    Result execute(SpringAiChatClientExampleProperties.Phase phase) throws Exception {
        Path data = Files.createDirectories(properties.getDataDirectory().toAbsolutePath());
        Path modelCalls = data.resolve("model-calls");
        Path sandboxDir = Files.createDirectories(data.resolve("sandbox"));
        var tool =
                SandboxOperation.EXEC.bind(
                        "sandbox.exec", "v1", "hands", "Run a command in the durable sandbox");
        var executor =
                new DirectSandboxExecutor(
                        "sandbox-demo",
                        (request, command) -> {
                            var process =
                                    new ProcessBuilder("sh", "-c", command)
                                            .directory(sandboxDir.toFile())
                                            .start();
                            String output =
                                    new String(
                                            process.getInputStream().readAllBytes(),
                                            StandardCharsets.UTF_8);
                            if (!process.waitFor(
                                            Math.max(10, properties.getTimeout().toSeconds()),
                                            TimeUnit.SECONDS)
                                    || process.exitValue() != 0) {
                                throw new IllegalStateException(
                                        "Sandbox control failed: " + output);
                            }
                            return output;
                        });

        try (var backend = LocalBackend.open(data.resolve("brain"));
                var handsRecords = JdbcRecordStore.sqlite(data.resolve("hands.db"));
                var worker =
                        WorkerRuntime.builder()
                                .recordStore(handsRecords)
                                .executor("hands", executor)
                                .build();
                var runtime = runtime(backend, worker, tool, modelCalls)) {
            var key = new SessionKey(properties.getNamespace(), properties.getSessionId());
            var thread = new ThreadKey(key, "main");
            var session =
                    phase == SpringAiChatClientExampleProperties.Phase.START
                            ? runtime.createSession(key, HARNESS)
                            : runtime.getSession(key);
            var turn = session.submit(properties.getRequestId(), PROMPT);
            if (phase == SpringAiChatClientExampleProperties.Phase.START) {
                awaitWaitingTurn(runtime, turn, thread, properties.getTimeout());
                awaitStartedExecution(runtime, worker, thread, sandboxDir, properties.getTimeout());
                if (Files.exists(sandboxDir.resolve("count"))) {
                    throw new IllegalStateException("Sandbox side-effect gate was bypassed");
                }
                var view = turn.status();
                String executionId = turn.getToolCall(TOOL_CALL_ID).executionId();
                if (view.status() != TurnStatus.WAITING || worker.statistics(10).pending() != 1) {
                    throw new IllegalStateException(
                            "Brain or Hands did not suspend cleanly with sandbox execution active");
                }
                return new Result(
                        phase,
                        turn.turnId(),
                        executionId,
                        view.status(),
                        ExecutionState.RUNNING,
                        false,
                        "none",
                        modelInvocationCount(modelCalls),
                        null);
            }

            String executionId = turn.getToolCall(TOOL_CALL_ID).executionId();
            Files.writeString(sandboxDir.resolve("continue"), "continue");
            long deadline = System.nanoTime() + properties.getTimeout().toNanos();
            while (!turn.status().status().terminal()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Recovered Brain Turn did not settle");
                }
                worker.tick();
                runtime.tick(thread);
                Thread.sleep(20);
            }
            var result = turn.result();
            String countContent =
                    Files.exists(sandboxDir.resolve("count"))
                            ? Files.readString(sandboxDir.resolve("count"))
                            : "";
            if (result.status() != TurnStatus.SUCCEEDED
                    || worker.statistics(10).pending() != 0
                    || !"once".equals(countContent)) {
                throw new IllegalStateException(
                        "Brain or Sandbox side effect did not complete exactly once: count="
                                + countContent);
            }
            String answer = result.output().path("content").get(0).path("text").asText();
            if (!FINAL_ANSWER.equals(answer) || modelInvocationCount(modelCalls) != 2) {
                throw new IllegalStateException(
                        "Brain did not resume cleanly from the Hands result: answer=" + answer);
            }
            return new Result(
                    phase,
                    turn.turnId(),
                    executionId,
                    result.status(),
                    ExecutionState.SUCCEEDED,
                    true,
                    countContent,
                    modelInvocationCount(modelCalls),
                    answer);
        }
    }

    private DurableRuntime runtime(
            SessionBackend backend, WorkerRuntime worker, ToolBinding tool, Path modelCalls) {
        ChatModel model = offlineModel(modelCalls);
        var adapter =
                SpringAiChatClientAdapter.builder(b -> ChatClient.builder(model))
                        .toolBindings(List.of(tool))
                        .build();
        return DurableRuntime.builder()
                .backend(backend)
                .harness(HARNESS, "1.0", adapter)
                .checkpoints(HARNESS, ChatClientCheckpoints::restore)
                .executor("hands", worker.localExecutor())
                .build();
    }

    private ChatModel offlineModel(Path calls) {
        String command =
                "printf ready > launched; while [ ! -f continue ]; do sleep 0.05; done; "
                        + "printf once >> count; printf recovered";
        String argumentsJson =
                DurableJson.value(
                                Map.of(
                                        "command",
                                        command,
                                        "timeout_seconds",
                                        Math.max(10, properties.getTimeout().toSeconds())))
                        .toString();
        return new ChatModel() {
            @Override
            public ChatResponse call(org.springframework.ai.chat.prompt.Prompt prompt) {
                try {
                    Files.writeString(
                            calls, "call\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (Exception error) {
                    throw new IllegalStateException("Failed to record model invocation", error);
                }
                ToolResponseMessage.ToolResponse applied =
                        findAppliedResponse(prompt.getInstructions());
                AssistantMessage reply;
                if (applied == null) {
                    reply =
                            AssistantMessage.builder()
                                    .content("")
                                    .toolCalls(
                                            List.of(
                                                    new AssistantMessage.ToolCall(
                                                            TOOL_CALL_ID,
                                                            "function",
                                                            "sandbox.exec",
                                                            argumentsJson)))
                                    .build();
                } else {
                    String answer =
                            isRecovered(applied.responseData())
                                    ? FINAL_ANSWER
                                    : "Unexpected sandbox output: " + applied.responseData();
                    reply = AssistantMessage.builder().content(answer).build();
                }
                return new ChatResponse(List.of(new Generation(reply)));
            }

            @Override
            public Flux<ChatResponse> stream(org.springframework.ai.chat.prompt.Prompt prompt) {
                return Flux.defer(() -> Flux.just(call(prompt)));
            }
        };
    }

    private static ToolResponseMessage.ToolResponse findAppliedResponse(List<Message> history) {
        for (Message message : history) {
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

    private static boolean isRecovered(String responseData) {
        if (responseData == null) {
            return false;
        }
        try {
            return "recovered".equals(DurableJson.parse(responseData).path("output").asText());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static void awaitWaitingTurn(
            DurableRuntime runtime, DurableTurn turn, ThreadKey thread, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            var status = turn.status().status();
            if (status == TurnStatus.WAITING) {
                return;
            }
            if (status.terminal()) {
                throw new IllegalStateException(
                        "Brain finished before producing the Sandbox tool call: " + status);
            }
            runtime.tick(thread);
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "Brain did not suspend for the Sandbox tool call",
                        runtime.lastFailure(thread));
            }
            Thread.sleep(20);
        }
    }

    private static void awaitStartedExecution(
            DurableRuntime runtime,
            WorkerRuntime worker,
            ThreadKey thread,
            Path sandboxDir,
            Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        Path launched = sandboxDir.resolve("launched");
        while (!Files.exists(launched) || worker.statistics(10).pending() != 1) {
            runtime.tick(thread);
            worker.tick();
            if (Files.exists(launched) && worker.statistics(10).pending() == 1) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "Sandbox execution did not enter running state before timeout");
            }
            Thread.sleep(20);
        }
    }

    private static int modelInvocationCount(Path calls) throws Exception {
        return Files.exists(calls) ? Files.readAllLines(calls).size() : 0;
    }
}
