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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableProtocol;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

/**
 * Bidirectional conversion between Durable public messages/inputs and Spring AI 2.1 messages, plus
 * lossless private checkpoint envelopes preserving ordered {@link MessagePart} entries and opaque
 * provider payloads.
 */
public final class SpringAiMessages {
    private SpringAiMessages() {}

    /** Lossless private checkpoint envelope for one Spring AI {@link Message}. */
    public record StoredMessage(
            String kind,
            @JsonInclude(JsonInclude.Include.NON_NULL) String durableMessageId,
            JsonNode payload) {
        public StoredMessage {
            DurableJson.text(kind, "stored message kind");
            payload = DurableJson.copy(payload);
        }
    }

    private record MessagePayload(
            String text, List<MessagePart> parts, Map<String, Object> metadata) {}

    public static UserMessage fromDurableInput(JsonNode value) {
        if (value == null || value.isNull()) {
            throw new DurableException(DurableException.Code.INVALID, "Turn input is required");
        }
        if (value.isTextual()) {
            return UserMessage.builder().text(value.asText()).build();
        }
        DurableProtocol.validate("input", value);
        var input = DurableJson.convert(value, DurableMessages.Input.class);
        var parts = new ArrayList<MessagePart>(input.content().size());
        for (var block : input.content()) {
            if (block instanceof DurableMessages.Text text) {
                parts.add(TextPart.of(text.text()));
            } else if (block instanceof DurableMessages.Image image) {
                parts.add(MediaPart.of(toMedia(image.source(), "image/*")));
            } else if (block instanceof DurableMessages.Audio audio) {
                parts.add(MediaPart.of(toMedia(audio.source(), "audio/*")));
            } else if (block instanceof DurableMessages.Video video) {
                parts.add(MediaPart.of(toMedia(video.source(), "video/*")));
            } else {
                throw new DurableException(
                        DurableException.Code.INVALID, "Unsupported Durable content block");
            }
        }
        return UserMessage.builder().parts(parts).build();
    }

    public static DurableMessages.Message toPublicMessage(
            AssistantMessage message, String messageId, boolean saveThinking) {
        Objects.requireNonNull(message, "message");
        DurableJson.text(messageId, "messageId");
        var content = new ArrayList<DurableMessages.Content>();
        var parts = message.getParts();
        if (parts != null && !parts.isEmpty()) {
            for (var part : parts) {
                if (part instanceof TextPart textPart) {
                    if (textPart.text() != null && !textPart.text().isEmpty()) {
                        content.add(new DurableMessages.Text(textPart.text()));
                    }
                } else if (part instanceof MediaPart mediaPart) {
                    var mapped = fromMedia(mediaPart.media());
                    if (mapped != null) {
                        content.add(mapped);
                    }
                }
            }
        } else {
            String text = message.getText();
            if (text != null && !text.isEmpty()) {
                content.add(new DurableMessages.Text(text));
            }
            for (var media : message.getMedia()) {
                var mapped = fromMedia(media);
                if (mapped != null) {
                    content.add(mapped);
                }
            }
        }
        List<String> thinking = saveThinking ? extractThinking(message) : List.of();
        return new DurableMessages.Message("1", messageId, "assistant", content, thinking);
    }

    public static String extractText(AssistantMessage message) {
        if (message == null) {
            return "";
        }
        var parts = message.getParts();
        if (parts != null && !parts.isEmpty()) {
            var builder = new StringBuilder();
            for (var part : parts) {
                if (part instanceof TextPart textPart && textPart.text() != null) {
                    builder.append(textPart.text());
                }
            }
            if (!builder.isEmpty()) {
                return builder.toString();
            }
        }
        String text = message.getText();
        return text == null ? "" : text;
    }

    public static List<String> extractThinking(AssistantMessage message) {
        if (message == null) {
            return List.of();
        }
        var result = new ArrayList<String>();
        for (var reasoning : message.getReasoning()) {
            String text = reasoning.text();
            if (text == null || text.isEmpty()) {
                text = reasoning.summary();
            }
            if (text != null && !text.isEmpty()) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    public static StoredMessage encode(Message message, String durableMessageId) {
        Objects.requireNonNull(message, "message");
        MessageType type = Objects.requireNonNull(message.getMessageType(), "messageType");
        List<MessagePart> parts;
        if (message instanceof AbstractMessage abstractMessage
                && abstractMessage.getParts() != null) {
            parts = List.copyOf(abstractMessage.getParts());
        } else if (message.getText() != null) {
            parts = List.of(TextPart.of(message.getText()));
        } else {
            parts = List.of();
        }
        var metadata = cleanMetadata(message.getMetadata());
        var payload = new MessagePayload(message.getText(), parts, metadata);
        return new StoredMessage(
                type.name(), durableMessageId, DurableJacksonBridge.toJackson2(payload));
    }

    public static Message decode(StoredMessage stored) {
        Objects.requireNonNull(stored, "stored");
        var payload = DurableJacksonBridge.fromJackson2(stored.payload(), MessagePayload.class);
        List<MessagePart> parts = payload.parts() == null ? List.of() : payload.parts();
        Map<String, Object> metadata = cleanMetadata(payload.metadata());
        return switch (stored.kind()) {
            case "USER" -> UserMessage.builder().parts(parts).metadata(metadata).build();
            case "ASSISTANT" ->
                    AssistantMessage.builder().parts(parts).properties(metadata).build();
            case "SYSTEM" -> {
                String text = payload.text() != null ? payload.text() : joinText(parts);
                yield SystemMessage.builder().text(text).metadata(metadata).build();
            }
            case "TOOL" -> ToolResponseMessage.builder().parts(parts).metadata(metadata).build();
            default ->
                    throw new DurableException(
                            DurableException.Code.INVALID,
                            "Unsupported stored message kind: " + stored.kind());
        };
    }

    private static Media toMedia(DurableMessages.Source source, String fallbackMime) {
        try {
            if (source instanceof DurableMessages.Url url) {
                MimeType mimeType =
                        url.mimeType() != null && !url.mimeType().isBlank()
                                ? MimeTypeUtils.parseMimeType(url.mimeType())
                                : MimeTypeUtils.parseMimeType(fallbackMime);
                return Media.builder().mimeType(mimeType).data(URI.create(url.url())).build();
            }
            if (source instanceof DurableMessages.Base64 base64) {
                MimeType mimeType = MimeTypeUtils.parseMimeType(base64.mimeType());
                byte[] bytes = Base64.getDecoder().decode(base64.data());
                return Media.builder().mimeType(mimeType).data(bytes).build();
            }
            throw new DurableException(
                    DurableException.Code.INVALID, "Unsupported Durable media source");
        } catch (IllegalArgumentException error) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Invalid Durable media source", error);
        }
    }

    private static DurableMessages.Content fromMedia(Media media) {
        if (media == null || media.getMimeType() == null) {
            return null;
        }
        String primaryType = media.getMimeType().getType();
        if (!"image".equals(primaryType)
                && !"audio".equals(primaryType)
                && !"video".equals(primaryType)) {
            return null;
        }
        DurableMessages.Source source;
        Object data = media.getData();
        if (data instanceof byte[] bytes) {
            source =
                    new DurableMessages.Base64(
                            media.getMimeType().toString(),
                            Base64.getEncoder().encodeToString(bytes));
        } else if (data instanceof URI || data instanceof URL || data instanceof String) {
            source = new DurableMessages.Url(data.toString(), media.getMimeType().toString());
        } else {
            return null;
        }
        return switch (primaryType) {
            case "image" -> new DurableMessages.Image(source);
            case "audio" -> new DurableMessages.Audio(source);
            case "video" -> new DurableMessages.Video(source);
            default -> null;
        };
    }

    private static Map<String, Object> cleanMetadata(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        var copy = new LinkedHashMap<String, Object>();
        source.forEach(
                (key, value) -> {
                    if (!AbstractMessage.MESSAGE_TYPE.equals(key)) {
                        copy.put(key, value);
                    }
                });
        return Map.copyOf(copy);
    }

    private static String joinText(List<MessagePart> parts) {
        var builder = new StringBuilder();
        for (var part : parts) {
            if (part instanceof TextPart textPart && textPart.text() != null) {
                builder.append(textPart.text());
            }
        }
        return builder.toString();
    }
}
