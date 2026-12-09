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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableProtocol;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;

class SpringAiMessagesTest {

    @Test
    void convertsMultimodalDurableInputToUserMessage() {
        byte[] imageBytes = "png-bytes".getBytes(StandardCharsets.UTF_8);
        var input =
                new DurableMessages.Input(
                        "1",
                        List.of(
                                new DurableMessages.Text("Inspect these attachments"),
                                new DurableMessages.Image(
                                        new DurableMessages.Base64(
                                                "image/png",
                                                Base64.getEncoder().encodeToString(imageBytes))),
                                new DurableMessages.Audio(
                                        new DurableMessages.Url(
                                                "https://example.com/audio.mp3", "audio/mpeg")),
                                new DurableMessages.Video(
                                        new DurableMessages.Url(
                                                "https://example.com/clip.mp4", "video/mp4"))));

        UserMessage user = SpringAiMessages.fromDurableInput(DurableJson.value(input));
        assertEquals("Inspect these attachments", user.getText());
        assertEquals(4, user.getParts().size());
        assertEquals(3, user.getMedia().size());
        assertEquals(MimeTypeUtils.IMAGE_PNG, user.getMedia().get(0).getMimeType());
        assertArrayEquals(imageBytes, user.getMedia().get(0).getDataAsByteArray());
        assertEquals("audio/mpeg", user.getMedia().get(1).getMimeType().toString());
        assertEquals("https://example.com/audio.mp3", user.getMedia().get(1).getData().toString());
        assertEquals("video/mp4", user.getMedia().get(2).getMimeType().toString());
    }

    @Test
    void projectsAssistantOutputRespectingThinkingPolicyWithoutLeakingOpaquePayloads() {
        var signature = new OpaquePayload("anthropic", "thinking_signature", "sig-secret-123");
        var assistant =
                AssistantMessage.builder()
                        .parts(
                                List.of(
                                        new ReasoningPart(
                                                "internal step", "summary", signature, Map.of()),
                                        TextPart.of("Visible answer"),
                                        ToolCallPart.of(
                                                new AssistantMessage.ToolCall(
                                                        "call-1",
                                                        "function",
                                                        "lookup",
                                                        "{\"q\":\"x\"}"))))
                        .build();

        var withoutThinking = SpringAiMessages.toPublicMessage(assistant, "msg-1", false);
        DurableProtocol.validate("message", withoutThinking);
        assertEquals(List.of(), withoutThinking.thinking());
        assertEquals(1, withoutThinking.content().size());
        assertEquals(
                "Visible answer",
                assertInstanceOf(DurableMessages.Text.class, withoutThinking.content().get(0))
                        .text());

        var withThinking = SpringAiMessages.toPublicMessage(assistant, "msg-1", true);
        DurableProtocol.validate("message", withThinking);
        assertEquals(List.of("internal step"), withThinking.thinking());
        String serialized = DurableJson.value(withThinking).toString();
        assertFalse(serialized.contains("sig-secret-123"));
        assertFalse(serialized.contains("thinking_signature"));
    }

    @Test
    void roundTripsAllMessageKindsAndOpaquePartsLosslessly() {
        var signature = new OpaquePayload("google", "thought_signature", "opaque-gem-xyz");
        var reasoningPart =
                new ReasoningPart(
                        "deep thought", "short summary", signature, Map.of("provider", "google"));
        var toolCall = new AssistantMessage.ToolCall("c-1", "function", "calc", "{\"a\":1}");
        var imageBytes = new byte[] {1, 2, 3, 4};
        var mediaBytes =
                MediaPart.of(
                        Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(imageBytes).build());
        var mediaUri =
                MediaPart.of(
                        Media.builder()
                                .mimeType(MimeTypeUtils.IMAGE_JPEG)
                                .data(URI.create("https://example.com/a.jpg"))
                                .build());
        var unknownPart =
                new UnknownPart(
                        "custom", "custom_block", "{\"k\":\"v\"}", null, Map.of("tag", "u"));

        var assistant =
                AssistantMessage.builder()
                        .parts(
                                List.of(
                                        reasoningPart,
                                        TextPart.of("Answer"),
                                        ToolCallPart.of(toolCall),
                                        mediaBytes,
                                        unknownPart))
                        .properties(Map.of("traceId", "t-1"))
                        .build();
        var user =
                UserMessage.builder()
                        .parts(List.of(TextPart.of("Prompt"), mediaUri))
                        .metadata(Map.of("userKey", "u-1"))
                        .build();
        var system =
                SystemMessage.builder()
                        .text("System instructions")
                        .metadata(Map.of("sys", "s-1"))
                        .build();
        var tool =
                ToolResponseMessage.builder()
                        .responses(
                                List.of(
                                        new ToolResponseMessage.ToolResponse(
                                                "c-1", "calc", "{\"sum\":2}")))
                        .metadata(Map.of("toolMeta", "m-1"))
                        .build();

        for (var entry :
                List.of(
                        Map.entry(user, "m-user"),
                        Map.entry(assistant, "m-assistant"),
                        Map.entry(system, "m-system"),
                        Map.entry(tool, "m-tool"))) {
            var encoded = SpringAiMessages.encode(entry.getKey(), entry.getValue());
            String persistedJson = DurableJson.value(encoded).toString();
            var reloadedEnvelope =
                    DurableJson.convert(
                            DurableJson.parse(persistedJson), SpringAiMessages.StoredMessage.class);
            var decoded = SpringAiMessages.decode(reloadedEnvelope);
            assertEquals(entry.getKey().getMessageType(), decoded.getMessageType());
            assertEquals(entry.getKey().getText(), decoded.getText());
            assertEquals(entry.getKey().getMetadata(), decoded.getMetadata());
            if (entry.getKey() instanceof AssistantMessage expectedAssistant) {
                var actualAssistant = assertInstanceOf(AssistantMessage.class, decoded);
                assertEquals(
                        expectedAssistant.getParts().size(), actualAssistant.getParts().size());
                var decodedReasoning =
                        assertInstanceOf(ReasoningPart.class, actualAssistant.getParts().get(0));
                assertEquals(signature, decodedReasoning.payload());
                assertEquals(Map.of("provider", "google"), decodedReasoning.attributes());
                assertEquals(List.of(toolCall), actualAssistant.getToolCalls());
                var decodedMedia =
                        assertInstanceOf(MediaPart.class, actualAssistant.getParts().get(3));
                assertArrayEquals(imageBytes, decodedMedia.media().getDataAsByteArray());
                assertInstanceOf(UnknownPart.class, actualAssistant.getParts().get(4));
            } else if (entry.getKey() instanceof ToolResponseMessage expectedTool) {
                var actualTool = assertInstanceOf(ToolResponseMessage.class, decoded);
                assertEquals(expectedTool.getResponses(), actualTool.getResponses());
            } else if (entry.getKey() instanceof UserMessage expectedUser) {
                var actualUser = assertInstanceOf(UserMessage.class, decoded);
                assertEquals(expectedUser.getMedia().size(), actualUser.getMedia().size());
                assertTrue(
                        actualUser
                                .getMedia()
                                .get(0)
                                .getData()
                                .toString()
                                .contains("https://example.com/a.jpg"));
            }
        }
    }
}
