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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.LiveEventInput;
import io.agentscope.durable.saa.common.SpringAiMessageEvents;
import io.agentscope.durable.saa.common.SpringAiMessages;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/**
 * Observes model responses immediately around {@code ChatModelCallAdvisor}/{@code
 * ChatModelStreamAdvisor}, publishing best-effort live deltas and capturing each round's complete
 * {@link org.springframework.ai.chat.model.ChatResponse}.
 */
final class DurableStreamPreviewAdvisor implements CallAdvisor, StreamAdvisor {
    private static final ChatClientMessageAggregator AGGREGATOR = new ChatClientMessageAggregator();

    private final DurableTurnExecution execution;

    DurableStreamPreviewAdvisor(DurableTurnExecution execution) {
        this.execution = Objects.requireNonNull(execution, "execution");
    }

    @Override
    public String getName() {
        return DurableStreamPreviewAdvisor.class.getSimpleName();
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ChatClientResponse response = chain.nextCall(request);
        if (response != null && response.chatResponse() != null) {
            execution.recordModelResponse(response.chatResponse());
        }
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(
            ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(
                () -> {
                    var started = new AtomicBoolean(false);
                    var chunkSeq = new AtomicLong();
                    String runId = execution.runId();
                    String stepId = execution.activeStepId();
                    String messageId = execution.activeMessageId();
                    long attempt = execution.activeAttempt();
                    long revision = execution.activeRevision();
                    Flux<ChatClientResponse> upstream =
                            chain.nextStream(request)
                                    .doOnNext(
                                            chunk ->
                                                    publishChunk(
                                                            chunk, started, chunkSeq, runId, stepId,
                                                            messageId, attempt, revision));
                    return AGGREGATOR.aggregateChatClientResponse(
                            upstream,
                            aggregated -> {
                                if (aggregated != null && aggregated.chatResponse() != null) {
                                    execution.recordModelResponse(aggregated.chatResponse());
                                }
                            });
                });
    }

    private void publishChunk(
            ChatClientResponse chunk,
            AtomicBoolean started,
            AtomicLong chunkSeq,
            String runId,
            String stepId,
            String messageId,
            long attempt,
            long revision) {
        if (chunk == null
                || chunk.chatResponse() == null
                || chunk.chatResponse().getResult() == null
                || messageId == null) {
            return;
        }
        AssistantMessage output = chunk.chatResponse().getResult().getOutput();
        if (output == null) {
            return;
        }
        long now = execution.context().now();
        var live = new ArrayList<LiveEventInput>();
        for (String thought : SpringAiMessages.extractThinking(output)) {
            if (execution.thinkingPolicy().preview()) {
                live.add(
                        SpringAiMessageEvents.thinkingDelta(
                                liveEventId(messageId, attempt, revision, chunkSeq),
                                now,
                                runId,
                                stepId,
                                messageId,
                                attempt,
                                revision,
                                thought,
                                null));
            }
        }
        String text = SpringAiMessages.extractText(output);
        if (!text.isEmpty()) {
            if (started.compareAndSet(false, true)) {
                live.add(
                        SpringAiMessageEvents.messageStarted(
                                liveEventId(messageId, attempt, revision, chunkSeq),
                                now,
                                runId,
                                stepId,
                                messageId,
                                attempt,
                                revision));
            }
            live.add(
                    SpringAiMessageEvents.messageDelta(
                            liveEventId(messageId, attempt, revision, chunkSeq),
                            now,
                            runId,
                            stepId,
                            messageId,
                            attempt,
                            revision,
                            text,
                            null));
        }
        if (output.hasToolCalls()) {
            for (var call : output.getToolCalls()) {
                if (call.arguments() != null && !call.arguments().isEmpty()) {
                    live.add(
                            SpringAiMessageEvents.toolArgumentsDelta(
                                    liveEventId(messageId, attempt, revision, chunkSeq),
                                    now,
                                    runId,
                                    stepId,
                                    messageId,
                                    attempt,
                                    revision,
                                    call.id(),
                                    call.name(),
                                    call.arguments()));
                }
            }
        }
        if (!live.isEmpty()) {
            execution.context().publish(live);
        }
    }

    private static String liveEventId(
            String messageId, long attempt, long revision, AtomicLong chunkSeq) {
        return "live:"
                + DurableJson.hash(
                        List.of(messageId, attempt, revision, chunkSeq.incrementAndGet()));
    }
}
