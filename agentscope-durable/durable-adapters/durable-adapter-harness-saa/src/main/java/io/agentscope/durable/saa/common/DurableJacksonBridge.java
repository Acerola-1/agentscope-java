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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import java.math.BigDecimal;
import java.util.Objects;
import org.springframework.ai.util.JacksonUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lossless JSON bridge between Spring AI 2.1's Jackson 3 ({@code tools.jackson.*}) and Durable's
 * Jackson 2 ({@code com.fasterxml.jackson.*}) with portable-number validation.
 */
public final class DurableJacksonBridge {
    private static final JsonMapper MAPPER = JacksonUtils.getDefaultJsonMapper();

    private DurableJacksonBridge() {}

    public static JsonMapper mapper() {
        return MAPPER;
    }

    public static com.fasterxml.jackson.databind.JsonNode toJackson2(Object value) {
        if (value == null) {
            return DurableJson.value(null);
        }
        if (value instanceof com.fasterxml.jackson.databind.JsonNode jackson2) {
            DurableJson.requirePortableNumbers(jackson2);
            return DurableJson.copy(jackson2);
        }
        try {
            JsonNode jackson3 = value instanceof JsonNode node ? node : MAPPER.valueToTree(value);
            requirePortableNumbers(jackson3);
            String json = MAPPER.writeValueAsString(jackson3);
            com.fasterxml.jackson.databind.JsonNode parsed = DurableJson.parse(json);
            DurableJson.requirePortableNumbers(parsed);
            return parsed;
        } catch (DurableException error) {
            throw error;
        } catch (JacksonException | IllegalArgumentException error) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Cannot bridge value to Durable JSON", error);
        }
    }

    public static JsonNode toJackson3Tree(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) {
            return MAPPER.nullNode();
        }
        DurableJson.requirePortableNumbers(node);
        try {
            return MAPPER.readTree(node.toString());
        } catch (JacksonException error) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Cannot parse Durable JSON in Jackson 3", error);
        }
    }

    public static <T> T fromJackson2(com.fasterxml.jackson.databind.JsonNode node, Class<T> type) {
        Objects.requireNonNull(type, "type");
        try {
            return MAPPER.readValue(toRawJson(node), type);
        } catch (JacksonException | IllegalArgumentException error) {
            throw new DurableException(
                    DurableException.Code.INVALID,
                    "Invalid " + type.getSimpleName() + " JSON payload",
                    error);
        }
    }

    public static <T> T fromJackson2(com.fasterxml.jackson.databind.JsonNode node, JavaType type) {
        Objects.requireNonNull(type, "type");
        try {
            return MAPPER.readValue(toRawJson(node), type);
        } catch (JacksonException | IllegalArgumentException error) {
            throw new DurableException(
                    DurableException.Code.INVALID,
                    "Invalid " + type.getRawClass().getSimpleName() + " JSON payload",
                    error);
        }
    }

    public static <T> T fromJackson2(
            com.fasterxml.jackson.databind.JsonNode node, TypeReference<T> type) {
        Objects.requireNonNull(type, "type");
        try {
            return MAPPER.readValue(toRawJson(node), type);
        } catch (JacksonException | IllegalArgumentException error) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Invalid typed JSON payload", error);
        }
    }

    public static void requirePortableNumbers(JsonNode node) {
        if (node == null) {
            return;
        }
        if (node.isNumber()) {
            double number = node.doubleValue();
            if (!Double.isFinite(number)
                    || BigDecimal.valueOf(number).compareTo(node.decimalValue()) != 0) {
                throw new DurableException(
                        DurableException.Code.INVALID,
                        "JSON number loses precision in canonical form; encode exact values as"
                                + " strings");
            }
        } else if (node.isContainer()) {
            for (JsonNode child : node) {
                requirePortableNumbers(child);
            }
        }
    }

    private static String toRawJson(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        return node.toString();
    }
}
