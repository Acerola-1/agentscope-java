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
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.CheckpointRestore;
import io.agentscope.durable.DurableTypes.CheckpointView;
import io.agentscope.durable.DurableTypes.CommitReceipt;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.codec.NativeCheckpointCodec;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Backend-only checkpoint restore/fork restorer for {@link SpringAiChatClientAdapter} for use with
 * {@link DurableRuntime.Builder#checkpoints(String, java.util.function.BiFunction)}.
 *
 * <p>Validates checkpoint digests, compatibility, and settlement without instantiating {@code
 * ChatClient} or invoking any model.
 */
public final class ChatClientCheckpoints {
    private static final ChatClientCheckpointCodec CODEC = new ChatClientCheckpointCodec();

    private ChatClientCheckpoints() {}

    /** Returns the shared {@link NativeCheckpointCodec} for {@code spring-ai-chatclient}. */
    public static ChatClientCheckpointCodec codec() {
        return CODEC;
    }

    /**
     * Validates a settled source checkpoint, rebinds its {@code SessionKey}/{@code ThreadKey} to
     * the target, and installs it atomically through {@link SessionBackend#restore(Restoration)}.
     */
    public static CommitReceipt restore(SessionBackend backend, CheckpointRestore request) {
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(request, "request");

        ThreadSpec target = Objects.requireNonNull(request.target(), "target");
        validateTargetSpec(target);

        CheckpointView snapshot = backend.checkpoint(request.source(), request.position());
        if (snapshot == null) {
            throw new DurableException(
                    DurableException.Code.NOT_FOUND,
                    "Checkpoint not found at position " + request.position());
        }
        if (!snapshot.settled()) {
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "Checkpoint at position "
                            + request.position()
                            + " is not settled and cannot be restored or forked");
        }
        if (snapshot.checkpoint() == null || snapshot.checkpoint().isNull()) {
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "Checkpoint payload at position " + request.position() + " is missing");
        }
        if (snapshot.metadata() == null) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Checkpoint metadata at position " + request.position() + " is missing");
        }
        snapshot.metadata().verify(snapshot.definition(), snapshot.checkpoint());
        validateCompatibility(request.source(), snapshot.definition(), target);

        ThreadKey targetKey = target.key();
        boolean isFork = !Objects.equals(request.source(), targetKey);
        NativeCheckpointCodec.Baseline baseline =
                CODEC.baseline(
                        snapshot.checkpoint().toString(),
                        targetKey.session().sessionId(),
                        targetKey.threadId(),
                        null,
                        isFork,
                        Map.of("namespace", targetKey.session().namespace()));
        JsonNode reboundCheckpoint = DurableJson.parse(baseline.payloadJson());
        var resources = backend.checkpointResources(request.source(), request.position());
        return backend.restore(
                new Restoration(
                        request.requestId(),
                        request.expectedPosition(),
                        target,
                        reboundCheckpoint,
                        List.of(),
                        resources,
                        request.createSession()));
    }

    private static void validateTargetSpec(ThreadSpec target) {
        if (!SpringAiChatClientAdapter.HARNESS.equals(target.harness())) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Unsupported harness for ChatClient restoration: " + target.harness());
        }
        if (!ChatClientCheckpoint.FORMAT.equals(target.stateVersion())) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Unsupported stateVersion for ChatClient restoration: "
                            + target.stateVersion());
        }
    }

    private static void validateCompatibility(
            ThreadKey sourceKey, ThreadSpec sourceSpec, ThreadSpec targetSpec) {
        if (sourceSpec == null
                || !Objects.equals(sourceSpec.harness(), targetSpec.harness())
                || !Objects.equals(sourceSpec.definitionVersion(), targetSpec.definitionVersion())
                || !Objects.equals(sourceSpec.stateVersion(), targetSpec.stateVersion())) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Checkpoint definition is incompatible with target thread specification");
        }
        if (!Objects.equals(
                sourceKey.session().namespace(), targetSpec.key().session().namespace())) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Cross-namespace checkpoint restoration or fork is not allowed");
        }
    }
}
