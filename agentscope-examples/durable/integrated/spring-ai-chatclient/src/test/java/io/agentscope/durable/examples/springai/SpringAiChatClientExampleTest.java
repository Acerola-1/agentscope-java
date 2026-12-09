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
package io.agentscope.durable.examples.springai;

import static org.assertj.core.api.Assertions.assertThat;

import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.TurnStatus;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

@Timeout(30)
class SpringAiChatClientExampleTest {
    @TempDir Path directory;

    @Test
    void recoversTurnAndDetachedSandboxExecutionWithSingleSideEffect() throws Exception {
        var properties = new SpringAiChatClientExampleProperties();
        properties.setDataDirectory(directory.resolve("saa-example"));
        properties.setNamespace("test");
        properties.setSessionId("saa");
        properties.setRequestId("req-example");
        properties.setTimeout(Duration.ofSeconds(10));

        var started =
                new SpringAiChatClientExample(properties)
                        .execute(SpringAiChatClientExampleProperties.Phase.START);
        var resumed =
                new SpringAiChatClientExample(properties)
                        .execute(SpringAiChatClientExampleProperties.Phase.RESUME);

        assertThat(started.turnStatus()).isEqualTo(TurnStatus.WAITING);
        assertThat(started.executionState()).isEqualTo(ExecutionState.RUNNING);
        assertThat(started.modelInvocations()).isEqualTo(1);
        assertThat(started.sideEffectPresent()).isFalse();

        assertThat(resumed.turnId()).isEqualTo(started.turnId());
        assertThat(resumed.executionId()).isEqualTo(started.executionId());
        assertThat(resumed.turnStatus()).isEqualTo(TurnStatus.SUCCEEDED);
        assertThat(resumed.executionState()).isEqualTo(ExecutionState.SUCCEEDED);
        assertThat(resumed.modelInvocations()).isEqualTo(2);
        assertThat(resumed.sideEffectPresent()).isTrue();
        assertThat(resumed.sideEffectContent()).isEqualTo("once");
        assertThat(resumed.answer()).isEqualTo(SpringAiChatClientExample.FINAL_ANSWER);
    }

    @Test
    void springConfigurationBindsProperties() {
        var source =
                new MapConfigurationPropertySource(
                        Map.of(
                                "durable.spring-ai.phase", "resume",
                                "durable.spring-ai.data-directory", "custom-data"));
        var properties =
                new Binder(source)
                        .bind(
                                "durable.spring-ai",
                                Bindable.of(SpringAiChatClientExampleProperties.class))
                        .orElseThrow(() -> new AssertionError("Example properties did not bind"));

        assertThat(properties.getPhase())
                .isEqualTo(SpringAiChatClientExampleProperties.Phase.RESUME);
        assertThat(properties.getDataDirectory()).isEqualTo(Path.of("custom-data"));
    }
}
