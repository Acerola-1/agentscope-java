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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

class DurableJacksonBridgeTest {

    @Test
    void roundTripsNestedObjectsArraysNullsAndNumbers() {
        var nested = new LinkedHashMap<String, Object>();
        nested.put("text", "hello");
        nested.put("count", 42);
        nested.put("ratio", 12.5d);
        nested.put("flag", true);
        nested.put("empty", null);
        nested.put("items", List.of(1, "two", false, Map.of("inner", 3)));

        var j2 = DurableJacksonBridge.toJackson2(nested);
        assertEquals("hello", j2.get("text").asText());
        assertEquals(42, j2.get("count").asInt());
        assertEquals(12.5d, j2.get("ratio").asDouble());
        assertTrue(j2.get("flag").asBoolean());
        assertTrue(j2.get("empty").isNull());

        var j3Tree = DurableJacksonBridge.toJackson3Tree(j2);
        assertEquals("hello", j3Tree.get("text").asString());
        assertEquals(3, j3Tree.get("items").get(3).get("inner").asInt());

        Map<String, Object> backToPojo =
                DurableJacksonBridge.fromJackson2(j2, new TypeReference<>() {});
        var rebridged = DurableJacksonBridge.toJackson2(backToPojo);

        assertEquals(DurableJson.hash(j2), DurableJson.hash(rebridged));
        assertNull(backToPojo.get("empty"));
    }

    @Test
    void rejectsNonPortableNumbersBeforeCommit() {
        for (double bad :
                new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            var error =
                    assertThrows(
                            DurableException.class,
                            () -> DurableJacksonBridge.toJackson2(Map.of("bad", bad)));
            assertEquals(DurableException.Code.INVALID, error.code());
        }

        var unportableLong =
                assertThrows(
                        DurableException.class,
                        () -> DurableJacksonBridge.toJackson2(Map.of("big", 9007199254740993L)));
        assertEquals(DurableException.Code.INVALID, unportableLong.code());

        var unportableDecimal =
                assertThrows(
                        DurableException.class,
                        () ->
                                DurableJacksonBridge.toJackson2(
                                        Map.of(
                                                "precise",
                                                new BigDecimal("0.100000000000000005551115123"))));
        assertEquals(DurableException.Code.INVALID, unportableDecimal.code());
    }
}
