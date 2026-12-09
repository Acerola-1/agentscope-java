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
package io.agentscope.durable.saa.common;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.SessionBackend;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Per-tool replay policies for local in-process tools and host-authorized reconciliation for
 * interrupted {@link Replay#NEVER} executions parked as {@code UNKNOWN}.
 */
public final class LocalToolRecovery {
    private static final Set<String> TERMINAL_STATUSES =
            Set.of("SUCCEEDED", "FAILED", "CANCELLED", "DENIED");

    private LocalToolRecovery() {}

    public enum Replay {
        SAFE,
        NEVER
    }

    /** Verified terminal outcome for one uncertain local tool call. */
    public record Outcome(String callId, String name, String status, String responseData) {
        public Outcome {
            DurableJson.text(callId, "callId");
            DurableJson.text(name, "name");
            DurableJson.text(status, "status");
            if (!TERMINAL_STATUSES.contains(status)) {
                throw new IllegalArgumentException(
                        "Verified terminal tool status required, got: " + status);
            }
            responseData = responseData == null ? "" : responseData;
        }
    }

    /** Host-authorized outcomes submitted to unblock {@link WaitCondition#NATIVE_TOOL_RECONCILIATION}. */
    public record Reconciliation(String requestId, String evidenceRef, List<Outcome> outcomes) {
        public Reconciliation {
            DurableJson.text(requestId, "requestId");
            if (evidenceRef == null || evidenceRef.isBlank() || evidenceRef.length() > 2048) {
                throw new IllegalArgumentException("A verified evidence reference is required");
            }
            outcomes = List.copyOf(outcomes);
            if (outcomes.isEmpty()) {
                throw new IllegalArgumentException("Verified tool outcomes are required");
            }
            var seen = new HashSet<String>();
            for (var outcome : outcomes) {
                if (!seen.add(outcome.callId())) {
                    throw new IllegalArgumentException(
                            "Duplicate callId in reconciliation: " + outcome.callId());
                }
            }
        }

        public void submit(SessionBackend backend, ThreadKey thread, String turnId) {
            backend.signal(
                    thread,
                    turnId,
                    new Signal(
                            signalId(),
                            WaitCondition.NATIVE_TOOL_RECONCILIATION,
                            DurableJson.value(this)));
        }

        public String signalId() {
            return "native-tool-reconciliation:" + DurableJson.hash(requestId);
        }
    }
}
