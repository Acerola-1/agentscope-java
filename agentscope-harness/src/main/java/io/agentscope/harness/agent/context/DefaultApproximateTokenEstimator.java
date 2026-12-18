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
package io.agentscope.harness.agent.context;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.util.JsonUtils;

/**
 * Default approximate estimator retained for cold starts, unverified inputs, local tail slicing,
 * and comparison metrics.
 */
final class DefaultApproximateTokenEstimator implements ContextTokenEstimator {

    static final String METHOD = "mixed-text-2.5chars-media-2048-v1";
    static final DefaultApproximateTokenEstimator INSTANCE = new DefaultApproximateTokenEstimator();

    private DefaultApproximateTokenEstimator() {}

    static boolean isDefault(ContextTokenEstimator estimator) {
        return estimator == INSTANCE;
    }

    @Override
    public Estimate estimate(ModelCallInput input) {
        return new Estimate(saturatedAdd(messages(input), tools(input)), METHOD, false);
    }

    @Override
    public long estimateMessages(ModelCallInput input) {
        return messages(input);
    }

    long estimateMessage(Msg msg) {
        if (msg == null) {
            return 0;
        }
        long count = saturatedAdd(12L, text(msg.getName()));
        for (ContentBlock block : msg.getContent()) {
            count = saturatedAdd(count, block(block));
        }
        return count;
    }

    static long estimateToolJson(String json) {
        return saturatedAdd(16L, text(json));
    }

    static long saturatedAdd(long a, long b) {
        if (a <= 0L) {
            return Math.max(0L, b);
        }
        if (b <= 0L) {
            return a;
        }
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    private long messages(ModelCallInput input) {
        long count = 0;
        for (Msg msg : input.messages()) {
            count = saturatedAdd(count, estimateMessage(msg));
        }
        return count;
    }

    private static long tools(ModelCallInput input) {
        long count = 0;
        for (var tool : input.tools()) {
            count = saturatedAdd(count, estimateToolJson(JsonUtils.getJsonCodec().toJson(tool)));
        }
        return count;
    }

    private static long text(String value) {
        return value == null ? 0 : (long) Math.ceil(value.length() / 2.5);
    }

    private static long block(ContentBlock block) {
        if (block instanceof TextBlock text) {
            return text(text.getText());
        }
        if (block instanceof ThinkingBlock thinking) {
            return text(thinking.getThinking());
        }
        if (block instanceof ToolUseBlock use) {
            long tokens = saturatedAdd(12L, text(use.getId()));
            tokens = saturatedAdd(tokens, text(use.getName()));
            return saturatedAdd(tokens, text(JsonUtils.resolveToolCallArgsJson(use)));
        }
        if (block instanceof ToolResultBlock result) {
            long tokens = saturatedAdd(12L, text(result.getId()));
            tokens = saturatedAdd(tokens, text(result.getName()));
            for (ContentBlock output : result.getOutput()) {
                tokens = saturatedAdd(tokens, block(output));
            }
            return tokens;
        }
        // Explicitly approximate: media cost depends on provider, resolution and duration.
        return 2048;
    }
}
