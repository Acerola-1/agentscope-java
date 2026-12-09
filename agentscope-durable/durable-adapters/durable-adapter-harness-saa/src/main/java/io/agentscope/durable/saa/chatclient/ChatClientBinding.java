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
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import java.util.Objects;

/** Per-invocation identity passed to a {@code ChatClient.Builder} factory. */
public record ChatClientBinding(
        ThreadSpec definition, SessionKey session, ThreadKey thread, String turnId, String runId) {
    public ChatClientBinding {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(thread, "thread");
        DurableJson.text(turnId, "turnId");
        if (runId != null) {
            DurableJson.text(runId, "runId");
        }
    }
}
