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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.codec.NativeCheckpointCodec;
import java.util.Map;
import java.util.Objects;

/**
 * Backend-only {@link NativeCheckpointCodec} for {@link SpringAiChatClientAdapter} checkpoints.
 *
 * <p>Interprets serialized {@link ChatClientCheckpoint} snapshots without instantiating {@code
 * ChatClient}, Spring AI advisors, or any {@code ChatModel}.
 */
public final class ChatClientCheckpointCodec implements NativeCheckpointCodec {
    public static final String HARNESS = SpringAiChatClientAdapter.HARNESS;
    public static final String STATE_VERSION = ChatClientCheckpoint.FORMAT;

    private static final String NAMESPACE_METADATA_KEY = "namespace";

    @Override
    public String harnessType() {
        return HARNESS;
    }

    @Override
    public Inspection inspect(Event event) {
        Objects.requireNonNull(event, "event");
        if (!isCheckpointEventType(event.type()) || event.payloadJson() == null) {
            return new Inspection(false, false, null, false, Map.of(), Map.of());
        }
        JsonNode node = parsePayload(event.payloadJson());
        ChatClientCheckpoint parsed = parseCheckpoint(node);
        return new Inspection(
                true, false, parsed.toJson().toString(), parsed.isSettled(), Map.of(), Map.of());
    }

    @Override
    public Baseline baseline(
            String payloadJson,
            String sessionId,
            String threadId,
            String userId,
            boolean fork,
            Map<String, Object> metadata) {
        Objects.requireNonNull(payloadJson, "payloadJson");
        DurableJson.text(sessionId, "sessionId");
        DurableJson.text(threadId, "threadId");
        JsonNode node = parsePayload(payloadJson);
        ChatClientCheckpoint parsed = parseCheckpoint(node);
        if (!parsed.isSettled() || parsed.turnState() != null) {
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "Checkpoint is not settled (turnState must be null)");
        }
        String namespace = resolveNamespace(metadata, parsed);
        ThreadKey target = new ThreadKey(new SessionKey(namespace, sessionId), threadId);
        ChatClientCheckpoint rebound = parsed.rebind(target);
        return new Baseline(STATE_VERSION, rebound.toJson().toString());
    }

    private static boolean isCheckpointEventType(String type) {
        return STATE_VERSION.equals(type) || "checkpoint".equals(type);
    }

    private static JsonNode parsePayload(String payloadJson) {
        try {
            return DurableJson.parse(payloadJson);
        } catch (RuntimeException ex) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Invalid ChatClient checkpoint JSON", ex);
        }
    }

    private static ChatClientCheckpoint parseCheckpoint(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Checkpoint payload is empty");
        }
        try {
            ChatClientCheckpoint parsed = ChatClientCheckpoint.fromJson(node);
            if (!STATE_VERSION.equals(parsed.format())) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Unsupported ChatClient checkpoint format: " + parsed.format());
            }
            return parsed;
        } catch (DurableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Unable to decode ChatClient checkpoint",
                    ex);
        }
    }

    private static String resolveNamespace(
            Map<String, Object> metadata, ChatClientCheckpoint checkpoint) {
        if (metadata != null && metadata.get(NAMESPACE_METADATA_KEY) instanceof String ns) {
            if (!ns.isBlank()) {
                return ns;
            }
        }
        return checkpoint.namespace();
    }
}
