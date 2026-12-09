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

import io.agentscope.durable.saa.common.DurableToolRouter;
import java.util.Collection;
import java.util.Objects;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/** Highest-precedence guard validating advisor compatibility and routed tool definitions. */
final class DurableAdvisorGuard implements CallAdvisor, StreamAdvisor {
    private final DurableToolRouter router;
    private final Collection<ToolCallback> effectiveCallbacks;

    DurableAdvisorGuard(DurableToolRouter router, Collection<ToolCallback> effectiveCallbacks) {
        this.router = Objects.requireNonNull(router, "router");
        this.effectiveCallbacks = Objects.requireNonNull(effectiveCallbacks, "effectiveCallbacks");
    }

    @Override
    public String getName() {
        return DurableAdvisorGuard.class.getSimpleName();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ConflictingAdvisorDetector.verifyNoConflict(chain.getCallAdvisors());
        router.validateRoutedTools(effectiveCallbacks);
        return chain.nextCall(request);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(
            ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(
                () -> {
                    ConflictingAdvisorDetector.verifyNoConflict(chain.getStreamAdvisors());
                    router.validateRoutedTools(effectiveCallbacks);
                    return chain.nextStream(request);
                });
    }
}
