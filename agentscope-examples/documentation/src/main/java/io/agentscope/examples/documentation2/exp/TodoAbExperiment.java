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
package io.agentscope.examples.documentation2.exp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.state.AgentState;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import reactor.core.publisher.Flux;

/** Live A/B experiment for todo_write receipt modes: baseline / keepFull (2A) / receipt (2B). */
public class TodoAbExperiment {

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String runId = args[1];
        System.setProperty("agentscope.exp.todoMode", mode);

        Path outDir =
                Path.of(
                        System.getProperty("user.home"),
                        "agentscope-3/docs/prefill-cache/ab-results");
        Path bodiesDir = outDir.resolve("bodies-" + mode + "-" + runId);
        Files.createDirectories(bodiesDir);
        Path ws = Files.createTempDirectory("todo-ab-ws-");

        RecordingTransport transport = new RecordingTransport(outDir, bodiesDir, mode, runId);
        Model model =
                OpenAIChatModel.builder()
                        .apiKey(System.getenv("EXP_API_KEY"))
                        .baseUrl(System.getenv("EXP_BASE_URL"))
                        .modelName(System.getenv().getOrDefault("EXP_MODEL", "qwen3.8-max"))
                        .stream(true)
                        .httpTransport(transport)
                        .build();

        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("todo-ab")
                        .model(model)
                        .workspace(ws)
                        .enableTaskList()
                        .maxIters(40)
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .build();

        String task =
                """
                Create exactly 6 files named mod-1.txt through mod-6.txt in the workspace. File \
                mod-N.txt must contain exactly one line: module N ok

                Mandatory process:
                1. First call todo_write once with 6 todos (one per file), the first in_progress.
                2. For each file in order: call write_file, then immediately call todo_write to \
                mark that file completed and the next one in_progress.
                3. After all 6 files exist and all todos are completed, reply exactly: DONE
                """;
        RuntimeContext ctx =
                RuntimeContext.builder().sessionId("s-" + mode + "-" + runId).userId("exp").build();
        long t0 = System.nanoTime();
        Msg result = null;
        String error = "";
        try {
            result =
                    agent.call(
                                    Msg.builder().role(MsgRole.USER).textContent(task).build(),
                                    ctx)
                            .block();
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        long totalMs = (System.nanoTime() - t0) / 1_000_000;

        long rev = -1;
        int filesOk = 0;
        try (var walk = Files.walk(ws)) {
            var files = walk.filter(p -> p.getFileName().toString().matches("mod-\\d\\.txt"))
                    .toList();
            for (Path f : files) {
                String name = f.getFileName().toString();
                int n = Character.getNumericValue(name.charAt(4));
                if (Files.readString(f).contains("module " + n + " ok")) {
                    filesOk++;
                }
            }
        } catch (IOException ignored) {
            // missing artifacts count as failed
        }
        transport.summary(totalMs, rev, filesOk, error, result);
        transport.close();
        System.exit(0);
    }

    static final class RecordingTransport implements HttpTransport {
        private static final ObjectMapper MAPPER = new ObjectMapper();
        private final HttpTransport delegate = new OkHttpTransport();
        private final Path jsonl;
        private final Path bodiesDir;
        private final String mode;
        private final String runId;
        private final List<int[]> lcpAndChars = new ArrayList<>();
        private String prevBody;
        private long promptSum = 0;
        private long cachedSum = 0;

        RecordingTransport(Path outDir, Path bodiesDir, String mode, String runId) {
            this.jsonl = outDir.resolve(mode + "-" + runId + ".jsonl");
            this.bodiesDir = bodiesDir;
            this.mode = mode;
            this.runId = runId;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            int s = begin(request.getBody());
            long start = System.nanoTime();
            HttpResponse resp = delegate.execute(request);
            end(s, start, -1, resp.getBody());
            return resp;
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            int s = begin(request.getBody());
            long start = System.nanoTime();
            AtomicLong ttft = new AtomicLong(-1);
            StringBuilder agg = new StringBuilder();
            return delegate.stream(request)
                    .doOnNext(
                            line -> {
                                ttft.compareAndSet(-1, (System.nanoTime() - start) / 1_000_000);
                                agg.append(line).append('\n');
                            })
                    .doOnComplete(() -> end(s, start, ttft.get(), agg.toString()))
                    .doOnError(e -> end(s, start, ttft.get(), agg + "\nERROR " + e))
                    .doOnCancel(() -> end(s, start, ttft.get(), agg.toString()));
        }

        private synchronized int begin(String body) {
            int s = lcpAndChars.size() + 1;
            lcpAndChars.add(new int[] {lcp(prevBody, body), body == null ? 0 : body.length()});
            prevBody = body;
            try {
                Files.writeString(
                        bodiesDir.resolve(String.format("%02d.json", s)),
                        body == null ? "" : body,
                        StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return s;
        }

        private void end(int s, long start, long ttft, String payload) {
            long totalMs = (System.nanoTime() - start) / 1_000_000;
            long prompt = -1;
            long cached = -1;
            long completion = -1;
            boolean error = payload.contains("\nERROR ");
            for (String line : payload.split("\n")) {
                String t = line.trim();
                if (!t.startsWith("{") || !t.contains("\"usage\"")) {
                    continue;
                }
                try {
                    JsonNode usage = MAPPER.readTree(t).get("usage");
                    if (usage == null || usage.isNull()) {
                        continue;
                    }
                    prompt = usage.path("prompt_tokens").asLong(-1);
                    completion = usage.path("completion_tokens").asLong(-1);
                    cached =
                            usage.path("prompt_tokens_details").path("cached_tokens").asLong(-1);
                } catch (Exception ignored) {
                    // keep scanning other lines
                }
            }
            synchronized (this) {
                if (prompt > 0) {
                    promptSum += prompt;
                }
                if (cached > 0) {
                    cachedSum += cached;
                }
                int[] lc = lcpAndChars.get(s - 1);
                String row =
                        "{\"seq\":"
                                + s
                                + ",\"ttftMs\":"
                                + ttft
                                + ",\"totalMs\":"
                                + totalMs
                                + ",\"lcp\":"
                                + lc[0]
                                + ",\"bodyChars\":"
                                + lc[1]
                                + ",\"promptTokens\":"
                                + prompt
                                + ",\"cachedTokens\":"
                                + cached
                                + ",\"completionTokens\":"
                                + completion
                                + ",\"error\":"
                                + error
                                + "}";
                append(row);
                System.out.println("CALL " + row);
            }
        }

        void summary(long totalMs, long rev, int filesOk, String error, Msg result) {
            String text = result == null ? "" : result.getTextContent();
            String row =
                    "{\"summary\":true,\"mode\":\""
                            + mode
                            + "\",\"run\":\""
                            + runId
                            + "\",\"totalMs\":"
                            + totalMs
                            + ",\"todoWrites\":"
                            + rev
                            + ",\"filesOk\":"
                            + filesOk
                            + ",\"calls\":"
                            + lcpAndChars.size()
                            + ",\"promptSum\":"
                            + promptSum
                            + ",\"cachedSum\":"
                            + cachedSum
                            + ",\"error\":\""
                            + escape(error)
                            + "\"}";
            append(row);
            System.out.println("SUMMARY " + row);
            System.out.println("FINAL " + (text == null ? "" : text.replace('\n', ' ')));
        }

        private synchronized void append(String row) {
            try {
                Files.writeString(
                        jsonl,
                        row + "\n",
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void close() {
            delegate.close();
        }

        private static int lcp(String a, String b) {
            if (a == null || b == null) {
                return 0;
            }
            int n = Math.min(a.length(), b.length());
            int i = 0;
            while (i < n && a.charAt(i) == b.charAt(i)) {
                i++;
            }
            return i;
        }

        private static String escape(String s) {
            if (s == null) {
                return "";
            }
            String out = s.replace('\\', ' ').replace('"', '\'').replace('\n', ' ');
            return out.length() > 200 ? out.substring(0, 200) : out;
        }
    }
}
