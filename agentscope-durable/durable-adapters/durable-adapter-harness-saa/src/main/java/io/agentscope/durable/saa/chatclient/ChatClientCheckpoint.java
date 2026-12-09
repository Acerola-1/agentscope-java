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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.saa.common.SpringAiMessages;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.messages.Message;

/** Serializable Durable checkpoint for {@link SpringAiChatClientAdapter}. */
public record ChatClientCheckpoint(
        String format,
        String sessionId,
        String threadId,
        String namespace,
        List<SpringAiMessages.StoredMessage> messages,
        @JsonInclude(JsonInclude.Include.NON_NULL) TurnState turnState) {
    public static final String FORMAT = "spring-ai-chatclient-v1";

    public ChatClientCheckpoint {
        DurableJson.text(format, "format");
        DurableJson.text(sessionId, "sessionId");
        DurableJson.text(threadId, "threadId");
        DurableJson.text(namespace, "namespace");
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    /** Per-message event counters used to ensure monotonic attempts and revisions across retries. */
    public record MessageVersion(
            long attempt,
            long revision,
            @JsonInclude(JsonInclude.Include.NON_NULL) String completedHash) {}

    /** Durable state for one tool call spanning HITL approval, Hands execution, or local replay. */
    public record PendingToolCall(
            String callId,
            String name,
            JsonNode arguments,
            String routeKind,
            @JsonInclude(JsonInclude.Include.NON_NULL) String executor,
            @JsonInclude(JsonInclude.Include.NON_NULL) String bindingDigest,
            @JsonInclude(JsonInclude.Include.NON_NULL) String interactionId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String replayPolicy,
            String state,
            @JsonInclude(JsonInclude.Include.NON_NULL) String responseData,
            @JsonInclude(JsonInclude.Include.NON_NULL) String outcomeStatus,
            boolean returnDirect) {
        public static final String ROUTE_EXTERNAL_HANDS = "EXTERNAL_HANDS";
        public static final String ROUTE_LOCAL = "LOCAL";

        public static final String STATE_AWAITING_APPROVAL = "AWAITING_APPROVAL";
        public static final String STATE_EXTERNAL_PENDING = "EXTERNAL_PENDING";
        public static final String STATE_LOCAL_PENDING = "LOCAL_PENDING";
        public static final String STATE_LOCAL_DISPATCHED = "LOCAL_DISPATCHED";
        public static final String STATE_COMPLETED = "COMPLETED";

        public PendingToolCall {
            DurableJson.text(callId, "callId");
            DurableJson.text(name, "name");
            arguments = DurableJson.copy(arguments);
            DurableJson.text(routeKind, "routeKind");
            DurableJson.text(state, "state");
        }

        public PendingToolCall withState(String nextState) {
            return new PendingToolCall(
                    callId,
                    name,
                    arguments,
                    routeKind,
                    executor,
                    bindingDigest,
                    interactionId,
                    replayPolicy,
                    nextState,
                    responseData,
                    outcomeStatus,
                    returnDirect);
        }

        public PendingToolCall withCompleted(String nextStatus, String nextResponseData) {
            return new PendingToolCall(
                    callId,
                    name,
                    arguments,
                    routeKind,
                    executor,
                    bindingDigest,
                    interactionId,
                    replayPolicy,
                    STATE_COMPLETED,
                    nextResponseData,
                    nextStatus,
                    returnDirect);
        }

        public PendingToolCall withRouteAndState(String nextRouteKind, String nextState) {
            return new PendingToolCall(
                    callId,
                    name,
                    arguments,
                    nextRouteKind,
                    executor,
                    bindingDigest,
                    interactionId,
                    replayPolicy,
                    nextState,
                    responseData,
                    outcomeStatus,
                    returnDirect);
        }
    }

    /** Mutable-between-commits Turn progress cleared once the Turn reaches a terminal state. */
    public record TurnState(
            String turnId,
            int settledMessageCount,
            int iteration,
            @JsonInclude(JsonInclude.Include.NON_NULL) String appliedInputMessageId,
            List<String> appliedSignalIds,
            Map<String, MessageVersion> messageVersions,
            List<PendingToolCall> pendingToolCalls) {
        public TurnState {
            DurableJson.text(turnId, "turnId");
            if (settledMessageCount < 0) {
                throw new IllegalArgumentException("Negative settledMessageCount");
            }
            if (iteration < 0) {
                throw new IllegalArgumentException("Negative iteration");
            }
            appliedSignalIds = appliedSignalIds == null ? List.of() : List.copyOf(appliedSignalIds);
            messageVersions = messageVersions == null ? Map.of() : Map.copyOf(messageVersions);
            pendingToolCalls = pendingToolCalls == null ? List.of() : List.copyOf(pendingToolCalls);
        }
    }

    public static ChatClientCheckpoint empty(ThreadKey thread) {
        Objects.requireNonNull(thread, "thread");
        return new ChatClientCheckpoint(
                FORMAT,
                thread.session().sessionId(),
                thread.threadId(),
                thread.session().namespace(),
                List.of(),
                null);
    }

    public static ChatClientCheckpoint fromJson(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            var parsed = DurableJson.convert(node, ChatClientCheckpoint.class);
            if (!FORMAT.equals(parsed.format())) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Unsupported ChatClient checkpoint format: " + parsed.format());
            }
            return parsed;
        } catch (DurableException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Malformed ChatClient checkpoint", error);
        }
    }

    public JsonNode toJson() {
        return DurableJson.value(this);
    }

    @JsonIgnore
    public boolean isSettled() {
        return turnState == null;
    }

    public List<Message> decodeMessages() {
        return messages.stream().map(SpringAiMessages::decode).toList();
    }

    public ChatClientCheckpoint withMessagesAndTurnState(
            List<SpringAiMessages.StoredMessage> nextMessages, TurnState nextTurnState) {
        return new ChatClientCheckpoint(
                format, sessionId, threadId, namespace, nextMessages, nextTurnState);
    }

    public ChatClientCheckpoint rebind(ThreadKey target) {
        Objects.requireNonNull(target, "target");
        return new ChatClientCheckpoint(
                FORMAT,
                target.session().sessionId(),
                target.threadId(),
                target.session().namespace(),
                messages,
                null);
    }
}
