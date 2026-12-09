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

import io.agentscope.durable.DurableException;
import java.util.Collection;
import java.util.Set;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;

/** Rejects external Spring AI memory or session advisors that would diverge from Durable state. */
final class ConflictingAdvisorDetector {
    private static final Set<String> FORBIDDEN_SIMPLE_NAMES =
            Set.of(
                    "BaseChatMemoryAdvisor",
                    "MessageChatMemoryAdvisor",
                    "PromptChatMemoryAdvisor",
                    "VectorStoreChatMemoryAdvisor",
                    "ChatMemoryAdvisor",
                    "SessionMemoryAdvisor",
                    "SessionTurnAdvisor");
    private static final String SESSION_ADVISOR_PACKAGE = "org.springframework.ai.session.advisor.";

    private ConflictingAdvisorDetector() {}

    static void verifyNoConflict(Collection<? extends Advisor> advisors) {
        if (advisors == null || advisors.isEmpty()) {
            return;
        }
        for (Advisor advisor : advisors) {
            if (advisor == null) {
                continue;
            }
            if (isConflicting(advisor)) {
                throw new DurableException(
                        DurableException.Code.INVALID,
                        "External Spring AI memory or session advisor conflicts with Durable"
                                + " checkpointing: "
                                + advisor.getClass().getName());
            }
        }
    }

    static boolean isConflicting(Advisor advisor) {
        if (advisor instanceof MemoryAdvisor) {
            return true;
        }
        for (Class<?> type = advisor.getClass(); type != null; type = type.getSuperclass()) {
            if (matchesType(type)) {
                return true;
            }
            for (Class<?> iface : type.getInterfaces()) {
                if (matchesInterfaceHierarchy(iface)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesInterfaceHierarchy(Class<?> iface) {
        if (matchesType(iface)) {
            return true;
        }
        for (Class<?> parent : iface.getInterfaces()) {
            if (matchesInterfaceHierarchy(parent)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesType(Class<?> type) {
        String name = type.getName();
        return name.startsWith(SESSION_ADVISOR_PACKAGE)
                || FORBIDDEN_SIMPLE_NAMES.contains(type.getSimpleName());
    }
}
