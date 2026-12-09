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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.saa.common.DurableJacksonBridge;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.function.FunctionToolCallback;

/**
 * Verifies zero {@code com.alibaba.cloud.ai.*} references across {@code
 * io.agentscope.durable.saa.common} and {@code io.agentscope.durable.saa.chatclient} via bytecode
 * constant-pool scanning and isolated classloader execution.
 */
class SpringAiClasspathIsolationTest {

    @Test
    void bytecodeContainsZeroSpringAiAlibabaReferences() throws Exception {
        Path classesRoot =
                Path.of(
                        SpringAiChatClientAdapter.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI());
        List<Path> classFiles = new ArrayList<>();
        for (String pkg :
                List.of(
                        "io/agentscope/durable/saa/common",
                        "io/agentscope/durable/saa/chatclient")) {
            Path dir = classesRoot.resolve(pkg);
            assertTrue(Files.isDirectory(dir), "Expected compiled package dir: " + dir);
            try (var stream = Files.walk(dir)) {
                stream.filter(p -> p.toString().endsWith(".class")).forEach(classFiles::add);
            }
        }
        assertFalse(classFiles.isEmpty(), "No compiled class files found to scan");

        for (Path classFile : classFiles) {
            byte[] bytes = Files.readAllBytes(classFile);
            for (String utf8 : readConstantPoolUtf8Strings(bytes)) {
                assertFalse(
                        utf8.contains("com/alibaba/cloud/ai")
                                || utf8.contains("com.alibaba.cloud.ai"),
                        () ->
                                "Unexpected com.alibaba.cloud.ai reference in "
                                        + classFile
                                        + ": "
                                        + utf8);
            }
        }
        // Sanity check that bridge class itself was part of the scanned set
        assertTrue(
                classFiles.stream()
                        .anyMatch(
                                p ->
                                        p.endsWith(
                                                DurableJacksonBridge.class.getSimpleName()
                                                        + ".class")));
    }

    @Test
    void runsEndToEndInClassLoaderExcludingSpringAiAlibaba() throws Exception {
        String[] entries = System.getProperty("java.class.path").split(File.pathSeparator);
        List<URL> urls = new ArrayList<>(entries.length);
        for (String entry : entries) {
            if (!entry.isBlank()) {
                urls.add(Path.of(entry).toUri().toURL());
            }
        }

        ClassLoader appLoader = SpringAiClasspathIsolationTest.class.getClassLoader();
        try (var isolated = new ExcludingSaaClassLoader(urls.toArray(URL[]::new), appLoader)) {
            assertThrows(
                    ClassNotFoundException.class,
                    () -> isolated.loadClass("com.alibaba.cloud.ai.agent.ReactAgent", false));

            Class<?> runnerClass = Class.forName(IsolationRunner.class.getName(), true, isolated);
            @SuppressWarnings("unchecked")
            Callable<String> runner =
                    (Callable<String>) runnerClass.getDeclaredConstructor().newInstance();

            ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(isolated);
            try {
                assertEquals("isolated-ok", runner.call());
            } finally {
                Thread.currentThread().setContextClassLoader(prevTccl);
            }
        }
    }

    /** Child-first classloader rejecting any {@code com.alibaba.cloud.ai.*} class or resource. */
    private static final class ExcludingSaaClassLoader extends URLClassLoader {
        private final ClassLoader hostLoader;

        ExcludingSaaClassLoader(URL[] urls, ClassLoader hostLoader) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.hostLoader = hostLoader;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("com.alibaba.cloud.ai.") || "com.alibaba.cloud.ai".equals(name)) {
                throw new ClassNotFoundException("Excluded Spring AI Alibaba class: " + name);
            }
            // Keep JDK, JNI JDBC driver, and SLF4J bound to a single loader to avoid duplicate
            // native library registration inside the same JVM.
            if (name.startsWith("java.")
                    || name.startsWith("javax.")
                    || name.startsWith("jdk.")
                    || name.startsWith("sun.")
                    || name.startsWith("org.sqlite.")
                    || name.startsWith("org.slf4j.")) {
                return hostLoader.loadClass(name);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
                try {
                    Class<?> found = findClass(name);
                    if (resolve) {
                        resolveClass(found);
                    }
                    return found;
                } catch (ClassNotFoundException notOnAppUrls) {
                    return super.loadClass(name, resolve);
                }
            }
        }

        @Override
        public URL findResource(String name) {
            if (name != null && name.startsWith("com/alibaba/cloud/ai/")) {
                return null;
            }
            return super.findResource(name);
        }
    }

    /** Executes an end-to-end durable ChatClient turn strictly inside the isolated classloader. */
    public static final class IsolationRunner implements Callable<String> {
        public IsolationRunner() {}

        @Override
        public String call() throws Exception {
            Path tempDir = Files.createTempDirectory("saa-isolation-");
            try {
                var toolCalls = new AtomicInteger();
                var echoTool =
                        FunctionToolCallback.<Map<String, Object>, String>builder(
                                        "echo_isolated",
                                        input -> {
                                            toolCalls.incrementAndGet();
                                            return "echo:" + input.getOrDefault("v", "");
                                        })
                                .inputType(Map.class)
                                .build();

                var modelRound = new AtomicInteger();
                ChatModel model =
                        prompt -> {
                            int round = modelRound.incrementAndGet();
                            if (round == 1) {
                                return new ChatResponse(
                                        List.of(
                                                new Generation(
                                                        AssistantMessage.builder()
                                                                .content("")
                                                                .toolCalls(
                                                                        List.of(
                                                                                new AssistantMessage
                                                                                        .ToolCall(
                                                                                        "c-iso",
                                                                                        "function",
                                                                                        "echo_isolated",
                                                                                        "{\"v\":\"42\"}")))
                                                                .build())));
                            }
                            return new ChatResponse(
                                    List.of(
                                            new Generation(
                                                    AssistantMessage.builder()
                                                            .content("done-isolated")
                                                            .build())));
                        };

                var adapter =
                        SpringAiChatClientAdapter.builder(
                                        b ->
                                                ChatClient.builder(model)
                                                        .defaultToolCallbacks(echoTool))
                                .build();

                try (var backend = LocalBackend.open(tempDir.resolve("isolation.db"));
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
                    var session =
                            runtime.createSession(
                                    new SessionKey("ns", "isolated-sess"),
                                    SpringAiChatClientAdapter.HARNESS);
                    var thread = session.mainThread();
                    TurnView done =
                            thread.submit("req-iso", "run isolated")
                                    .await(Duration.ofSeconds(5))
                                    .toCompletableFuture()
                                    .get(5, TimeUnit.SECONDS);
                    assertEquals(TurnStatus.SUCCEEDED, done.status());
                    assertEquals(1, toolCalls.get());
                    assertEquals(
                            "done-isolated",
                            done.output().path("content").get(0).path("text").asText());

                    var cps = thread.checkpoints(0, 10);
                    assertFalse(cps.isEmpty());
                    var forked =
                            thread.fork(
                                    Long.parseLong(cps.get(cps.size() - 1).position()),
                                    new io.agentscope.durable.DurableTypes.ThreadKey(
                                            session.key(), "forked-iso"),
                                    "req-fork-iso");
                    assertEquals("forked-iso", forked.key().threadId());
                }
                return "isolated-ok";
            } finally {
                try (var walk = Files.walk(tempDir)) {
                    walk.sorted(Comparator.reverseOrder())
                            .forEach(
                                    p -> {
                                        try {
                                            Files.deleteIfExists(p);
                                        } catch (IOException ignored) {
                                        }
                                    });
                }
            }
        }
    }

    private static List<String> readConstantPoolUtf8Strings(byte[] classBytes) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(classBytes));
        int magic = in.readInt();
        if (magic != 0xCAFEBABE) {
            throw new IOException("Invalid class magic: 0x" + Integer.toHexString(magic));
        }
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
        int cpCount = in.readUnsignedShort();
        List<String> utf8s = new ArrayList<>();
        for (int i = 1; i < cpCount; i++) {
            int tag;
            try {
                tag = in.readUnsignedByte();
            } catch (EOFException eof) {
                break;
            }
            switch (tag) {
                case 1 -> {
                    int len = in.readUnsignedShort();
                    byte[] raw = in.readNBytes(len);
                    utf8s.add(new String(raw, StandardCharsets.UTF_8));
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> skipFully(in, 4);
                case 5, 6 -> {
                    skipFully(in, 8);
                    i++; // long/double occupy two constant pool slots
                }
                case 7, 8, 16, 19, 20 -> skipFully(in, 2);
                case 15 -> skipFully(in, 3);
                default -> throw new IOException("Unsupported constant pool tag: " + tag);
            }
        }
        return utf8s;
    }

    private static void skipFully(DataInputStream in, int bytes) throws IOException {
        int remaining = bytes;
        while (remaining > 0) {
            int skipped = in.skipBytes(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new EOFException("Unexpected EOF skipping constant pool entry");
                }
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
    }
}
