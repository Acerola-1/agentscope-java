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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agui.DurableAguiEventAdapter;
import io.agentscope.durable.claude.ClaudeEventAdapter;
import io.agentscope.durable.saa.common.SpringAiMessageEvents;
import io.agentscope.durable.saa.common.ThinkingPolicy;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

class SpringAiChatClientBasicTest {

    @TempDir Path tempDir;

    @Test
    void supportsConcurrentIsolatedSessionsAndMultiTurnContinuity() throws Exception {
        var modelCalls = new AtomicInteger();
        ChatModel model =
                prompt -> {
                    modelCalls.incrementAndGet();
                    List<String> users =
                            prompt.getInstructions().stream()
                                    .filter(UserMessage.class::isInstance)
                                    .map(Message::getText)
                                    .toList();
                    String reply =
                            prompt.getInstructions().stream()
                                    .map(m -> m.getMessageType().name() + ":" + m.getText())
                                    .collect(Collectors.joining("|"));
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            AssistantMessage.builder()
                                                    .parts(
                                                            List.of(
                                                                    TextPart.of(
                                                                            "turn="
                                                                                    + users.size()
                                                                                    + ";"
                                                                                    + reply)))
                                                    .build())));
                };

        var seenBindings = new CopyOnWriteArrayList<ChatClientBinding>();
        var adapter =
                SpringAiChatClientAdapter.builder(
                                binding -> {
                                    seenBindings.add(binding);
                                    return ChatClient.builder(model);
                                })
                        .build();

        assertEquals(
                HarnessAdapter.RecoveryBoundary.TOOL_BOUNDARY,
                adapter.capabilities().recoveryBoundary());
        assertEquals(HarnessAdapter.EventDelivery.DELTA, adapter.capabilities().eventDelivery());
        assertTrue(adapter.capabilities().externalTools());
        assertEquals("spring-ai-chatclient-v1", adapter.capabilities().stateVersion());
        assertEquals(
                List.of("text", "image", "audio", "video"),
                adapter.capabilities().inputContentTypes());

        try (var backend = LocalBackend.open(tempDir.resolve("concurrent.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var s1 =
                    runtime.createSession(
                            new SessionKey("ns", "s1"), SpringAiChatClientAdapter.HARNESS);
            var s2 =
                    runtime.createSession(
                            new SessionKey("ns", "s2"), SpringAiChatClientAdapter.HARNESS);

            var f1 =
                    s1.mainThread()
                            .submit("r1", "alpha")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture();
            var f2 =
                    s2.mainThread()
                            .submit("r2", "beta")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture();

            var v1 = f1.get(5, TimeUnit.SECONDS);
            var v2 = f2.get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, v1.status());
            assertEquals(TurnStatus.SUCCEEDED, v2.status());
            String t1Text = v1.output().path("content").get(0).path("text").asText();
            String t2Text = v2.output().path("content").get(0).path("text").asText();
            assertEquals("turn=1;USER:alpha", t1Text);
            assertEquals("turn=1;USER:beta", t2Text);
            assertEquals(2, seenBindings.size());

            var v1b =
                    s1.mainThread()
                            .submit("r3", "gamma")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, v1b.status());
            String t1bText = v1b.output().path("content").get(0).path("text").asText();
            assertEquals("turn=2;USER:alpha|ASSISTANT:turn=1;USER:alpha|USER:gamma", t1bText);
            assertEquals(3, modelCalls.get());
        }
    }

    @Test
    void streamsDeltasAndThinkingPolicyWithCustomAdvisorsAndProtocolAdapters() throws Exception {
        ChatModel streamingModel =
                new ChatModel() {
                    @Override
                    public ChatResponse call(Prompt prompt) {
                        throw new UnsupportedOperationException("Expected stream");
                    }

                    @Override
                    public Flux<ChatResponse> stream(Prompt prompt) {
                        var signature = new OpaquePayload("openai", "rs_sig", "opaque-secret-9");
                        return Flux.just(
                                new ChatResponse(
                                        List.of(
                                                new Generation(
                                                        AssistantMessage.builder()
                                                                .parts(
                                                                        List.of(
                                                                                new ReasoningPart(
                                                                                        "step-by-step",
                                                                                        "",
                                                                                        signature,
                                                                                        Map.of())))
                                                                .build()))),
                                new ChatResponse(
                                        List.of(
                                                new Generation(
                                                        AssistantMessage.builder()
                                                                .parts(List.of(TextPart.of("Hel")))
                                                                .build()))),
                                new ChatResponse(
                                        List.of(
                                                new Generation(
                                                        AssistantMessage.builder()
                                                                .parts(List.of(TextPart.of("lo!")))
                                                                .build()))));
                    }
                };

        var customStreamAdvisorHits = new AtomicInteger();
        StreamAdvisor customStreamAdvisor =
                new StreamAdvisor() {
                    @Override
                    public String getName() {
                        return "CustomAuditStreamAdvisor";
                    }

                    @Override
                    public int getOrder() {
                        return Ordered.HIGHEST_PRECEDENCE + 500;
                    }

                    @Override
                    public Flux<ChatClientResponse> adviseStream(
                            ChatClientRequest request, StreamAdvisorChain chain) {
                        customStreamAdvisorHits.incrementAndGet();
                        var enriched = new ArrayList<Message>(request.prompt().getInstructions());
                        return chain.nextStream(
                                request.mutate()
                                        .prompt(
                                                request.prompt()
                                                        .mutate()
                                                        .messages(enriched)
                                                        .build())
                                        .build());
                    }
                };

        var adapter =
                SpringAiChatClientAdapter.builder(
                                binding ->
                                        ChatClient.builder(streamingModel)
                                                .defaultAdvisors(customStreamAdvisor))
                        .thinkingPolicy(new ThinkingPolicy(true, true))
                        .build();

        try (var backend = LocalBackend.open(tempDir.resolve("stream.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "stream"), SpringAiChatClientAdapter.HARNESS);

            var streamEvents = new CopyOnWriteArrayList<String>();
            var livePayloads = new CopyOnWriteArrayList<String>();
            var projection = new EventProjection(session.key());
            var agui = new DurableAguiEventAdapter();
            var claude = new ClaudeEventAdapter();
            var aguiCount = new AtomicInteger();
            var claudeCount = new AtomicInteger();
            var completedLatch = new CountDownLatch(1);

            EventStreamOptions options =
                    EventStreamOptions.builder()
                            .deltas(
                                    EventDeltaType.MESSAGE,
                                    EventDeltaType.THINKING,
                                    EventDeltaType.TOOL_ARGUMENTS)
                            .build();

            var streamedTurnId = new AtomicReference<String>();
            try (var sub =
                    session.mainThread()
                            .subscribeEvents(
                                    options,
                                    event -> {
                                        if (event instanceof SessionStreamEvent.PreviewStarted ps) {
                                            streamEvents.add(
                                                    "previewStarted:" + ps.previewType().name());
                                            livePayloads.add(ps.data().toString());
                                            assertFalse(ps.data().has("text"));
                                        } else if (event
                                                instanceof SessionStreamEvent.EventDelta delta) {
                                            streamEvents.add("delta:" + delta.deltaType().name());
                                            livePayloads.add(delta.data().toString());
                                        } else if (event
                                                instanceof SessionStreamEvent.Committed committed) {
                                            PublicEvent pub = committed.event();
                                            streamEvents.add(pub.type());
                                            projection.accept(pub);
                                            if ("turn.succeeded".equals(pub.type())) {
                                                completedLatch.countDown();
                                            }
                                        }
                                        aguiCount.addAndGet(agui.map(event).size());
                                        claudeCount.addAndGet(claude.map(event).size());
                                    })) {
                var turnView =
                        session.mainThread()
                                .submit("req-stream", "Hi")
                                .await(Duration.ofSeconds(5))
                                .toCompletableFuture()
                                .get(5, TimeUnit.SECONDS);
                streamedTurnId.set(turnView.turnId());
                assertEquals(TurnStatus.SUCCEEDED, turnView.status());
                assertTrue(completedLatch.await(3, TimeUnit.SECONDS));
            }

            assertEquals(1, customStreamAdvisorHits.get());
            assertTrue(streamEvents.contains("delta:THINKING"));
            assertTrue(streamEvents.contains("previewStarted:MESSAGE"));
            assertTrue(streamEvents.contains("delta:MESSAGE"));
            assertTrue(streamEvents.contains("message.completed"));
            assertTrue(aguiCount.get() > 0);
            assertTrue(claudeCount.get() > 0);
            assertTrue(
                    livePayloads.stream()
                            .noneMatch(payload -> payload.contains("opaque-secret-9")));

            var msgNode =
                    projection
                            .value()
                            .path("messages")
                            .path(SpringAiMessageEvents.messageId(streamedTurnId.get(), 0));
            assertEquals("Hello!", msgNode.path("text").asText());
            assertEquals("step-by-step", msgNode.path("message").path("thinking").get(0).asText());
        }
    }

    @Test
    void preservesCustomCallAdvisorAndRejectsExternalMemoryOrSessionAdvisorsFailFast()
            throws Exception {
        var modelCalls = new AtomicInteger();
        ChatModel syncModel =
                prompt -> {
                    modelCalls.incrementAndGet();
                    return new ChatResponse(
                            List.of(
                                    new Generation(
                                            new AssistantMessage(
                                                    prompt.getInstructions().stream()
                                                            .map(Message::getText)
                                                            .collect(Collectors.joining("|"))))));
                };

        var callAdvisorHits = new AtomicInteger();
        CallAdvisor auditAdvisor =
                new CallAdvisor() {
                    @Override
                    public String getName() {
                        return "AuditCallAdvisor";
                    }

                    @Override
                    public int getOrder() {
                        return 100;
                    }

                    @Override
                    public ChatClientResponse adviseCall(
                            ChatClientRequest request, CallAdvisorChain chain) {
                        callAdvisorHits.incrementAndGet();
                        var updated = new ArrayList<>(request.prompt().getInstructions());
                        updated.add(new UserMessage("from-advisor"));
                        return chain.nextCall(
                                request.mutate()
                                        .prompt(request.prompt().mutate().messages(updated).build())
                                        .build());
                    }
                };

        var okAdapter =
                SpringAiChatClientAdapter.builder(
                                binding ->
                                        ChatClient.builder(syncModel).defaultAdvisors(auditAdvisor))
                        .build();

        try (var backend = LocalBackend.open(tempDir.resolve("sync.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", okAdapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "sync-ok"), SpringAiChatClientAdapter.HARNESS);
            var view =
                    session.mainThread()
                            .submit("req-sync", "hello")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, view.status());
            assertEquals(1, callAdvisorHits.get());
            assertTrue(
                    view.output()
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText()
                            .contains("from-advisor"));
        }

        // Conflicting advisor scenarios (zero model invocations on each)
        var chatMemory =
                MessageWindowChatMemory.builder()
                        .chatMemoryRepository(new InMemoryChatMemoryRepository())
                        .build();
        List<Advisor> forbiddenAdvisors =
                List.of(
                        MessageChatMemoryAdvisor.builder(chatMemory).build(),
                        new CustomMemoryAdvisor(),
                        new SessionMemoryAdvisor(),
                        new SessionTurnAdvisor());

        int index = 0;
        for (Advisor forbidden : forbiddenAdvisors) {
            int callsBefore = modelCalls.get();
            var rejectingAdapter =
                    SpringAiChatClientAdapter.builder(
                                    binding ->
                                            ChatClient.builder(syncModel)
                                                    .defaultAdvisors(forbidden))
                            .build();
            try (var backend = LocalBackend.open(tempDir.resolve("reject-" + index++ + ".db"));
                    var runtime =
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness(
                                            SpringAiChatClientAdapter.HARNESS,
                                            "1.0",
                                            rejectingAdapter)
                                    .pollInterval(Duration.ofMillis(10))
                                    .build()) {
                runtime.start();
                var session =
                        runtime.createSession(
                                new SessionKey("ns", "reject"), SpringAiChatClientAdapter.HARNESS);
                var failedView =
                        session.mainThread()
                                .submit("req-bad", "hi")
                                .await(Duration.ofSeconds(5))
                                .toCompletableFuture()
                                .get(5, TimeUnit.SECONDS);
                assertEquals(TurnStatus.FAILED, failedView.status());
                assertEquals(callsBefore, modelCalls.get());
                assertTrue(failedView.error().contains(forbidden.getClass().getName()));
                var thrown = new AtomicReference<Throwable>();
                try {
                    ConflictingAdvisorDetector.verifyNoConflict(List.of(forbidden));
                } catch (DurableException ex) {
                    thrown.set(ex);
                }
                assertEquals(
                        DurableException.Code.INVALID, ((DurableException) thrown.get()).code());
            }
        }
    }

    static final class CustomMemoryAdvisor implements MemoryAdvisor, CallAdvisor {
        @Override
        public String getName() {
            return "CustomMemoryAdvisor";
        }

        @Override
        public int getOrder() {
            return 0;
        }

        @Override
        public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
            return chain.nextCall(request);
        }
    }

    static final class SessionMemoryAdvisor implements CallAdvisor {
        @Override
        public String getName() {
            return "SessionMemoryAdvisor";
        }

        @Override
        public int getOrder() {
            return 0;
        }

        @Override
        public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
            return chain.nextCall(request);
        }
    }

    static final class SessionTurnAdvisor implements CallAdvisor {
        @Override
        public String getName() {
            return "SessionTurnAdvisor";
        }

        @Override
        public int getOrder() {
            return 0;
        }

        @Override
        public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
            return chain.nextCall(request);
        }
    }

    @Test
    void preservesProviderToolCallingChatOptionsSubtypeAndClassifiesModelFailures()
            throws Exception {
        var sawProviderTag = new AtomicReference<String>();
        var echoTool =
                FunctionToolCallback.<Map<String, Object>, String>builder(
                                "ping_options", input -> "pong:" + input.getOrDefault("v", ""))
                        .description("Ping")
                        .inputType(Map.class)
                        .build();

        ChatModel strictOptionsModel =
                new ChatModel() {
                    @Override
                    public ChatResponse call(Prompt prompt) {
                        if (!(prompt.getOptions() instanceof ProviderCustomOptions custom)) {
                            throw new ClassCastException(
                                    "Expected ProviderCustomOptions but got "
                                            + (prompt.getOptions() == null
                                                    ? "null"
                                                    : prompt.getOptions().getClass().getName()));
                        }
                        sawProviderTag.set(custom.providerTag());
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
                                                                                    "c-opt",
                                                                                    "function",
                                                                                    "ping_options",
                                                                                    "{\"v\":\"1\"}")))
                                                            .build())));
                        }
                        return new ChatResponse(
                                List.of(
                                        new Generation(
                                                new AssistantMessage(
                                                        "ok:" + custom.providerTag()))));
                    }

                    @Override
                    public ChatOptions getOptions() {
                        return new ProviderCustomOptions(
                                "custom-provider-flag", List.of(), Map.of());
                    }
                };

        var adapter =
                SpringAiChatClientAdapter.builder(
                                b ->
                                        ChatClient.builder(strictOptionsModel)
                                                .defaultToolCallbacks(echoTool))
                        .build();

        try (var backend = LocalBackend.open(tempDir.resolve("provider-opts.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", adapter)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "opts-sub"), SpringAiChatClientAdapter.HARNESS);
            var view =
                    session.mainThread()
                            .submit("req-opt", "ping")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, view.status(), () -> "Error: " + view.error());
            assertEquals("custom-provider-flag", sawProviderTag.get());
            assertEquals(
                    "ok:custom-provider-flag",
                    view.output().path("content").get(0).path("text").asText());
        }

        // Transient 429 retries and succeeds; deterministic 404 fails with
        // DurableException.INVALID.
        var flakyAttempts = new AtomicInteger();
        ChatModel flakyModel =
                prompt -> {
                    if (flakyAttempts.incrementAndGet() == 1) {
                        throw new ProviderHttpStatusException(429, "rate limited");
                    }
                    return new ChatResponse(
                            List.of(new Generation(new AssistantMessage("recovered-after-429"))));
                };
        var flakyAdapter =
                SpringAiChatClientAdapter.builder(b -> ChatClient.builder(flakyModel)).build();
        try (var backend = LocalBackend.open(tempDir.resolve("retry-429.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", flakyAdapter)
                                .recoveryPolicy(new RecoveryPolicy(2, 20L, 50L))
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var session =
                    runtime.createSession(
                            new SessionKey("ns", "retry-429"), SpringAiChatClientAdapter.HARNESS);
            var view =
                    session.mainThread()
                            .submit("req-429", "hi")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.SUCCEEDED, view.status());
            assertEquals(2, flakyAttempts.get());
            assertEquals(
                    "recovered-after-429",
                    view.output().path("content").get(0).path("text").asText());
        }

        var invalidAttempts = new AtomicInteger();
        ChatModel invalidModel =
                prompt -> {
                    invalidAttempts.incrementAndGet();
                    throw new ProviderHttpStatusException(404, "model not found");
                };
        var invalidAdapter =
                SpringAiChatClientAdapter.builder(b -> ChatClient.builder(invalidModel)).build();
        try (var backend = LocalBackend.open(tempDir.resolve("invalid-404.db"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(SpringAiChatClientAdapter.HARNESS, "1.0", invalidAdapter)
                                .recoveryPolicy(new RecoveryPolicy(3, 10L, 20L))
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.start();
            var key = new SessionKey("ns", "invalid-404");
            var session = runtime.createSession(key, SpringAiChatClientAdapter.HARNESS);
            var view =
                    session.mainThread()
                            .submit("req-404", "hi")
                            .await(Duration.ofSeconds(5))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            assertEquals(TurnStatus.FAILED, view.status());
            assertEquals(1, invalidAttempts.get());
            var recorded = runtime.lastFailure(new ThreadKey(key, "main"));
            assertTrue(recorded instanceof DurableException);
            assertEquals(DurableException.Code.INVALID, ((DurableException) recorded).code());
        }
    }

    @SuppressWarnings("unused")
    static final class ProviderHttpStatusException extends RuntimeException {
        private final int code;

        ProviderHttpStatusException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int statusCode() {
            return code;
        }
    }

    static final class ProviderCustomOptions extends DefaultToolCallingChatOptions {
        private final String providerTag;

        ProviderCustomOptions(
                String providerTag,
                List<ToolCallback> toolCallbacks,
                Map<String, Object> toolContext) {
            super(
                    toolCallbacks,
                    toolContext,
                    "custom-model",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            this.providerTag = providerTag;
        }

        String providerTag() {
            return providerTag;
        }

        @Override
        public ToolCallingChatOptions.Builder<?> mutate() {
            return new ProviderCustomOptionsBuilder(this);
        }
    }

    static final class ProviderCustomOptionsBuilder
            extends DefaultToolCallingChatOptions.Builder<ProviderCustomOptionsBuilder> {
        private final String providerTag;

        ProviderCustomOptionsBuilder(ProviderCustomOptions source) {
            this.providerTag = source.providerTag();
            this.toolCallbacks(source.getToolCallbacks());
            this.toolContext(source.getToolContext());
            this.model(source.getModel());
        }

        @Override
        public ProviderCustomOptions build() {
            return new ProviderCustomOptions(
                    providerTag,
                    this.toolCallbacks == null ? List.of() : this.toolCallbacks,
                    this.toolContext == null ? Map.of() : this.toolContext);
        }
    }
}
