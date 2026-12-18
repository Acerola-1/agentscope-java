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

import io.agentscope.core.formatter.JsonSchema;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.search.ToolSearchMode;
import io.agentscope.core.util.JsonUtils;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Cryptographic request-condition, ordered message-prefix, and streamed-output fingerprinting.
 * Only fixed-length SHA-256 digests and model capability metadata are retained; raw prompts,
 * arguments, and media payloads are never stored.
 */
final class ContextUsageFingerprint {

    private static final List<String> PROMPT_FORMAT_METADATA_KEYS =
            List.of(
                    MessageMetadataKeys.BYPASS_MULTIAGENT_HISTORY_MERGE,
                    MessageMetadataKeys.CACHE_CONTROL,
                    MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS,
                    PromptCacheMetadata.CACHE_CONTROL_PROJECTION,
                    MessageMetadataKeys.MODEL_PROVIDER,
                    MessageMetadataKeys.MODEL_NAME,
                    MessageMetadataKeys.MODEL_ENDPOINT,
                    MessageMetadataKeys.REASONING_REPLAY_RESET,
                    MessageMetadataKeys.STRUCTURED_OUTPUT_REMINDER,
                    MessageMetadataKeys.STRUCTURED_OUTPUT_REMINDER_TYPE,
                    MessageMetadataKeys.OUTPUT_LIMIT_REACHED,
                    MessageMetadataKeys.TOOL_RETURN_DIRECT);

    private static final byte TAG_NULL = 0;
    private static final byte TAG_PRESENT = 1;
    private static final byte TAG_OUTPUT_TEXT = 0x11;
    private static final byte TAG_OUTPUT_TOOL = 0x12;

    static final Digest256 INITIAL_PREFIX_CHAIN = initialPrefixChain();

    private ContextUsageFingerprint() {}

    record Digest256(long h0, long h1, long h2, long h3) {
        static Digest256 fromBytes(byte[] bytes) {
            if (bytes.length != 32) {
                throw new IllegalArgumentException("Expected 32-byte digest");
            }
            return new Digest256(
                    readLong(bytes, 0),
                    readLong(bytes, 8),
                    readLong(bytes, 16),
                    readLong(bytes, 24));
        }

        private static long readLong(byte[] b, int off) {
            return ((b[off] & 0xFFL) << 56)
                    | ((b[off + 1] & 0xFFL) << 48)
                    | ((b[off + 2] & 0xFFL) << 40)
                    | ((b[off + 3] & 0xFFL) << 32)
                    | ((b[off + 4] & 0xFFL) << 24)
                    | ((b[off + 5] & 0xFFL) << 16)
                    | ((b[off + 6] & 0xFFL) << 8)
                    | (b[off + 7] & 0xFFL);
        }
    }

    /**
     * Route identity bound to an active resolved {@link Model} instance (by weak identity) plus its
     * routing/capability traits so same-named routes cannot reuse each other's samples.
     */
    static final class ModelRouteIdentity {
        private final WeakReference<Model> modelRef;
        private final String modelName;
        private final int contextWindowSize;
        private final boolean nativeStructuredOutput;
        private final boolean nativeStructuredOutputWithTools;
        private final boolean toolChoiceSpecific;
        private final ToolSearchMode toolSearchMode;

        ModelRouteIdentity(Model model) {
            Objects.requireNonNull(model, "model");
            this.modelRef = new WeakReference<>(model);
            this.modelName = model.getModelName();
            this.contextWindowSize = model.getContextWindowSize();
            this.nativeStructuredOutput = model.supportsNativeStructuredOutput();
            this.nativeStructuredOutputWithTools = model.supportsNativeStructuredOutputWithTools();
            this.toolChoiceSpecific = model.supportsToolChoiceSpecific();
            this.toolSearchMode = model.getToolSearchMode();
        }

        String modelName() {
            return modelName;
        }

        int contextWindowSize() {
            return contextWindowSize;
        }

        boolean nativeStructuredOutput() {
            return nativeStructuredOutput;
        }

        boolean nativeStructuredOutputWithTools() {
            return nativeStructuredOutputWithTools;
        }

        boolean toolChoiceSpecific() {
            return toolChoiceSpecific;
        }

        ToolSearchMode toolSearchMode() {
            return toolSearchMode;
        }

        boolean matches(ModelRouteIdentity other) {
            if (this == other) {
                return true;
            }
            if (other == null) {
                return false;
            }
            Model self = this.modelRef.get();
            Model that = other.modelRef.get();
            return self != null
                    && self == that
                    && Objects.equals(modelName, other.modelName)
                    && contextWindowSize == other.contextWindowSize
                    && nativeStructuredOutput == other.nativeStructuredOutput
                    && nativeStructuredOutputWithTools == other.nativeStructuredOutputWithTools
                    && toolChoiceSpecific == other.toolChoiceSpecific
                    && toolSearchMode == other.toolSearchMode;
        }
    }

    /**
     * Reusable length-framed SHA-256 hasher backed by a 4 KB scratch buffer to stream large text
     * and JSON payloads without allocating intermediate UTF-8 arrays.
     */
    static final class FramedHasher {
        private final MessageDigest md;
        private final CharsetEncoder utf8Encoder;
        private final byte[] scratch = new byte[4096];
        private final ByteBuffer scratchBuf = ByteBuffer.wrap(scratch);
        private long totalBytesHashed;

        FramedHasher() {
            try {
                this.md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
            this.utf8Encoder =
                    StandardCharsets.UTF_8
                            .newEncoder()
                            .onMalformedInput(CodingErrorAction.REPLACE)
                            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        }

        void reset() {
            md.reset();
        }

        long totalBytesHashed() {
            return totalBytesHashed;
        }

        void putByte(byte b) {
            scratch[0] = b;
            feed(scratch, 0, 1);
        }

        void putBoolean(boolean value) {
            putByte(value ? (byte) 1 : (byte) 0);
        }

        void putBoxedBoolean(Boolean value) {
            if (value == null) {
                putByte(TAG_NULL);
            } else {
                putByte(value ? (byte) 2 : (byte) 1);
            }
        }

        void putInt(int value) {
            scratch[0] = (byte) (value >>> 24);
            scratch[1] = (byte) (value >>> 16);
            scratch[2] = (byte) (value >>> 8);
            scratch[3] = (byte) value;
            feed(scratch, 0, 4);
        }

        void putBoxedInteger(Integer value) {
            if (value == null) {
                putByte(TAG_NULL);
            } else {
                putByte(TAG_PRESENT);
                putInt(value);
            }
        }

        void putLong(long value) {
            scratch[0] = (byte) (value >>> 56);
            scratch[1] = (byte) (value >>> 48);
            scratch[2] = (byte) (value >>> 40);
            scratch[3] = (byte) (value >>> 32);
            scratch[4] = (byte) (value >>> 24);
            scratch[5] = (byte) (value >>> 16);
            scratch[6] = (byte) (value >>> 8);
            scratch[7] = (byte) value;
            feed(scratch, 0, 8);
        }

        void putBoxedLong(Long value) {
            if (value == null) {
                putByte(TAG_NULL);
            } else {
                putByte(TAG_PRESENT);
                putLong(value);
            }
        }

        void putFloat(float value) {
            putInt(Float.floatToIntBits(value));
        }

        void putBoxedFloat(Float value) {
            if (value == null) {
                putByte(TAG_NULL);
            } else {
                putByte(TAG_PRESENT);
                putFloat(value);
            }
        }

        void putDouble(double value) {
            putLong(Double.doubleToLongBits(value));
        }

        void putBoxedDouble(Double value) {
            if (value == null) {
                putByte(TAG_NULL);
            } else {
                putByte(TAG_PRESENT);
                putDouble(value);
            }
        }

        void putEnum(Enum<?> value) {
            putString(value == null ? null : value.name());
        }

        void putDigest(Digest256 digest) {
            putLong(digest.h0());
            putLong(digest.h1());
            putLong(digest.h2());
            putLong(digest.h3());
        }

        void putString(String s) {
            if (s == null) {
                putByte(TAG_NULL);
                return;
            }
            putByte(TAG_PRESENT);
            putInt(s.length());
            if (!s.isEmpty()) {
                encodeUtf8(s);
            }
        }

        long putUtf8Raw(String s) {
            if (s == null || s.isEmpty()) {
                return 0L;
            }
            return encodeUtf8(s);
        }

        private long encodeUtf8(String s) {
            long bytes = 0L;
            utf8Encoder.reset();
            CharBuffer in = CharBuffer.wrap(s);
            CoderResult cr;
            do {
                scratchBuf.clear();
                cr = utf8Encoder.encode(in, scratchBuf, true);
                scratchBuf.flip();
                int len = scratchBuf.remaining();
                if (len > 0) {
                    feed(scratch, 0, len);
                    bytes += len;
                }
            } while (cr.isOverflow());

            while (true) {
                scratchBuf.clear();
                cr = utf8Encoder.flush(scratchBuf);
                scratchBuf.flip();
                int len = scratchBuf.remaining();
                if (len > 0) {
                    feed(scratch, 0, len);
                    bytes += len;
                }
                if (!cr.isOverflow()) {
                    break;
                }
            }
            return bytes;
        }

        void putStringMap(Map<String, String> map) {
            if (map == null) {
                putByte(TAG_NULL);
                return;
            }
            putByte(TAG_PRESENT);
            putInt(map.size());
            if (map.isEmpty()) {
                return;
            }
            List<Map.Entry<String, String>> entries = new ArrayList<>(map.entrySet());
            entries.sort(
                    Comparator.comparing(
                            Map.Entry::getKey, Comparator.nullsFirst(String::compareTo)));
            for (Map.Entry<String, String> entry : entries) {
                putString(entry.getKey());
                putString(entry.getValue());
            }
        }

        boolean putObject(Object value) {
            if (value == null) {
                putByte((byte) 0x20);
                return true;
            }
            if (value instanceof Boolean b) {
                putByte((byte) 0x21);
                putBoolean(b);
                return true;
            }
            if (value instanceof Byte
                    || value instanceof Short
                    || value instanceof Integer
                    || value instanceof Long) {
                putByte((byte) 0x22);
                putLong(((Number) value).longValue());
                return true;
            }
            if (value instanceof Float || value instanceof Double) {
                putByte((byte) 0x23);
                putDouble(((Number) value).doubleValue());
                return true;
            }
            if (value instanceof BigInteger || value instanceof BigDecimal) {
                putByte((byte) 0x24);
                putString(value.toString());
                return true;
            }
            if (value instanceof String s) {
                putByte((byte) 0x25);
                putString(s);
                return true;
            }
            if (value instanceof Enum<?> e) {
                putByte((byte) 0x26);
                putString(e.getDeclaringClass().getName());
                putString(e.name());
                return true;
            }
            if (value instanceof Collection<?> col) {
                putByte((byte) 0x27);
                putInt(col.size());
                for (Object item : col) {
                    if (!putObject(item)) {
                        return false;
                    }
                }
                return true;
            }
            if (value instanceof Map<?, ?> map) {
                putByte((byte) 0x28);
                putInt(map.size());
                if (!map.isEmpty()) {
                    List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
                    entries.sort(
                            Comparator.comparing(
                                    e -> e.getKey() == null ? null : String.valueOf(e.getKey()),
                                    Comparator.nullsFirst(String::compareTo)));
                    for (Map.Entry<?, ?> entry : entries) {
                        if (!putObject(entry.getKey()) || !putObject(entry.getValue())) {
                            return false;
                        }
                    }
                }
                return true;
            }
            try {
                putByte((byte) 0x29);
                putString(value.getClass().getName());
                putString(JsonUtils.getJsonCodec().toJson(value));
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }

        Digest256 finishDigest() {
            return Digest256.fromBytes(md.digest());
        }

        private void feed(byte[] buf, int off, int len) {
            md.update(buf, off, len);
            totalBytesHashed += len;
        }
    }

    private static Digest256 initialPrefixChain() {
        FramedHasher hasher = new FramedHasher();
        hasher.putString("agentscope.usage.prefix.chain.v1");
        return hasher.finishDigest();
    }

    static Digest256 extendPrefixChain(
            Digest256 prev, Digest256 messageDigest, FramedHasher hasher) {
        hasher.reset();
        hasher.putByte((byte) 0x50);
        hasher.putDigest(prev);
        hasher.putDigest(messageDigest);
        return hasher.finishDigest();
    }

    static Digest256 digestCondition(
            ModelRouteIdentity route,
            ModelCallInput input,
            List<String> canonicalToolJsons,
            FramedHasher hasher) {
        if (route == null || input == null) {
            return null;
        }
        hasher.reset();
        hasher.putByte((byte) 0x43);
        hasher.putString(route.modelName());
        hasher.putInt(route.contextWindowSize());
        hasher.putBoolean(route.nativeStructuredOutput());
        hasher.putBoolean(route.nativeStructuredOutputWithTools());
        hasher.putBoolean(route.toolChoiceSpecific());
        hasher.putEnum(route.toolSearchMode());

        List<ToolSchema> tools = input.tools() == null ? List.of() : input.tools();
        hasher.putInt(tools.size());
        for (int i = 0; i < tools.size(); i++) {
            String json;
            if (canonicalToolJsons != null) {
                json = canonicalToolJsons.get(i);
            } else {
                try {
                    json = JsonUtils.getJsonCodec().toJson(tools.get(i));
                } catch (RuntimeException e) {
                    return null;
                }
            }
            if (json == null) {
                return null;
            }
            hasher.putString(json);
        }

        GenerateOptions options = input.options();
        if (options == null) {
            hasher.putByte(TAG_NULL);
            return hasher.finishDigest();
        }
        hasher.putByte(TAG_PRESENT);
        hasher.putString(options.getApiKey());
        hasher.putString(options.getBaseUrl());
        hasher.putString(options.getEndpointPath());
        hasher.putString(options.getModelName());
        hasher.putBoxedBoolean(options.getStream());
        hasher.putBoxedDouble(options.getTemperature());
        hasher.putBoxedDouble(options.getTopP());
        hasher.putBoxedInteger(options.getMaxTokens());
        hasher.putBoxedInteger(options.getMaxCompletionTokens());
        hasher.putBoxedDouble(options.getFrequencyPenalty());
        hasher.putBoxedDouble(options.getPresencePenalty());
        hasher.putBoxedInteger(options.getThinkingBudget());
        hasher.putBoxedBoolean(options.getIncludeThoughts());
        hasher.putString(options.getReasoningEffort());
        // Intentionally exclude options.getExecutionConfig(): timeouts/retries do not alter prompt.
        if (!hashToolChoice(options.getToolChoice(), hasher)) {
            return null;
        }
        hasher.putBoxedInteger(options.getTopK());
        hasher.putBoxedLong(options.getSeed());
        hasher.putBoxedBoolean(options.getCacheControl());
        hasher.putBoxedBoolean(options.getParallelToolCalls());
        if (!hashResponseFormat(options.getResponseFormat(), hasher)) {
            return null;
        }
        hasher.putStringMap(options.getAdditionalHeaders());
        if (!hasher.putObject(options.getAdditionalBodyParams())) {
            return null;
        }
        hasher.putStringMap(options.getAdditionalQueryParams());
        return hasher.finishDigest();
    }

    private static boolean hashToolChoice(ToolChoice choice, FramedHasher hasher) {
        if (choice == null) {
            hasher.putByte((byte) 0);
            return true;
        }
        if (choice instanceof ToolChoice.Auto) {
            hasher.putByte((byte) 1);
            return true;
        }
        if (choice instanceof ToolChoice.None) {
            hasher.putByte((byte) 2);
            return true;
        }
        if (choice instanceof ToolChoice.Required) {
            hasher.putByte((byte) 3);
            return true;
        }
        if (choice instanceof ToolChoice.Specific specific) {
            hasher.putByte((byte) 4);
            hasher.putString(specific.toolName());
            return true;
        }
        return false;
    }

    private static boolean hashResponseFormat(ResponseFormat rf, FramedHasher hasher) {
        if (rf == null) {
            hasher.putByte(TAG_NULL);
            return true;
        }
        hasher.putByte(TAG_PRESENT);
        hasher.putString(rf.getType());
        JsonSchema js = rf.getJsonSchema();
        if (js == null) {
            hasher.putByte(TAG_NULL);
            return true;
        }
        hasher.putByte(TAG_PRESENT);
        hasher.putString(js.getName());
        hasher.putString(js.getDescription());
        if (!hasher.putObject(js.getSchema())) {
            return false;
        }
        hasher.putBoxedBoolean(js.getStrict());
        return true;
    }

    /**
     * Digests one message excluding ephemeral fields (message id, timestamp, non-format metadata,
     * and random media block ids). Returns {@code null} when the message contains unverifiable
     * content such as URL-backed media or unknown blocks.
     */
    static Digest256 digestMessage(Msg msg, FramedHasher hasher) {
        if (msg == null || msg.getRole() == null) {
            return null;
        }
        hasher.reset();
        hasher.putByte((byte) 0x4D);
        hasher.putString(msg.getRole().name());
        hasher.putString(msg.getName());

        Map<String, Object> metadata = msg.getMetadata();
        for (String key : PROMPT_FORMAT_METADATA_KEYS) {
            if (metadata != null && metadata.containsKey(key)) {
                hasher.putByte(TAG_PRESENT);
                hasher.putString(key);
                if (!hasher.putObject(metadata.get(key))) {
                    return null;
                }
            } else {
                hasher.putByte(TAG_NULL);
            }
        }

        List<ContentBlock> blocks = msg.getContent();
        hasher.putInt(blocks.size());
        for (ContentBlock block : blocks) {
            if (!hashContentBlock(block, hasher)) {
                return null;
            }
        }
        return hasher.finishDigest();
    }

    private static boolean hashContentBlock(ContentBlock block, FramedHasher hasher) {
        if (block instanceof TextBlock tb) {
            hasher.putByte((byte) 1);
            hasher.putString(tb.getText());
            return true;
        }
        if (block instanceof ThinkingBlock tb) {
            hasher.putByte((byte) 2);
            hasher.putString(tb.getThinking());
            return hasher.putObject(tb.getMetadata());
        }
        if (block instanceof HintBlock hb) {
            hasher.putByte((byte) 3);
            hasher.putString(hb.getId());
            hasher.putString(hb.getHint());
            hasher.putString(hb.getSource());
            return true;
        }
        if (block instanceof ToolUseBlock tub) {
            hasher.putByte((byte) 4);
            hasher.putString(tub.getId());
            hasher.putString(tub.getName());
            String argsJson;
            try {
                argsJson = JsonUtils.resolveToolCallArgsJson(tub);
            } catch (RuntimeException e) {
                return false;
            }
            hasher.putString(argsJson);
            if (!hasher.putObject(tub.getInput())) {
                return false;
            }
            hasher.putBoolean(tub.isServerTool());
            hasher.putBoolean(tub.hasMalformedArguments());
            hasher.putEnum(tub.getState());
            return hasher.putObject(tub.getMetadata());
        }
        if (block instanceof ToolResultBlock trb) {
            hasher.putByte((byte) 5);
            hasher.putString(trb.getId());
            hasher.putString(trb.getName());
            hasher.putEnum(trb.getState());
            hasher.putBoolean(trb.isServerTool());
            hasher.putBoolean(trb.hasUnknownOutcome());
            hasher.putString(trb.getSuspendReason());
            if (!hasher.putObject(trb.getMetadata())) {
                return false;
            }
            List<ContentBlock> outputs = trb.getOutput();
            hasher.putInt(outputs.size());
            for (ContentBlock output : outputs) {
                if (!hashContentBlock(output, hasher)) {
                    return false;
                }
            }
            return true;
        }
        if (block instanceof ImageBlock ib) {
            hasher.putByte((byte) 6);
            hasher.putBoxedInteger(ib.getMinPixels());
            hasher.putBoxedInteger(ib.getMaxPixels());
            return hashSource(ib.getSource(), hasher);
        }
        if (block instanceof AudioBlock ab) {
            hasher.putByte((byte) 7);
            return hashSource(ab.getSource(), hasher);
        }
        if (block instanceof VideoBlock vb) {
            hasher.putByte((byte) 8);
            hasher.putBoxedFloat(vb.getFps());
            hasher.putBoxedInteger(vb.getMaxFrames());
            hasher.putBoxedInteger(vb.getMinPixels());
            hasher.putBoxedInteger(vb.getMaxPixels());
            hasher.putBoxedInteger(vb.getTotalPixels());
            return hashSource(vb.getSource(), hasher);
        }
        if (block instanceof DataBlock db) {
            hasher.putByte((byte) 9);
            // DataBlock.id is randomly generated; digest logical name and source instead.
            hasher.putString(db.getName());
            return hashSource(db.getSource(), hasher);
        }
        if (block instanceof DocumentBlock doc) {
            hasher.putByte((byte) 10);
            // DocumentBlock.id is randomly generated; digest deterministic fields instead.
            hasher.putString(doc.getName());
            hasher.putString(doc.getMimeType());
            hasher.putBoxedLong(doc.getSizeBytes());
            if (!hasher.putObject(doc.getMetadata())) {
                return false;
            }
            return hashSource(doc.getSource(), hasher);
        }
        return false;
    }

    private static boolean hashSource(Source source, FramedHasher hasher) {
        if (source == null || source instanceof URLSource) {
            // Do not fetch URLs or read local media files to verify external content.
            return false;
        }
        if (source instanceof Base64Source b64) {
            hasher.putByte((byte) 1);
            hasher.putString(b64.getMediaType());
            hasher.putString(b64.getData());
            return true;
        }
        if (source instanceof FileIdSource fis) {
            hasher.putByte((byte) 2);
            hasher.putString(fis.getProvider());
            hasher.putString(fis.getFileId());
            return true;
        }
        return false;
    }

    /**
     * Produces the exact two-level digest of an unambiguous replayed assistant message
     * (optional single leading non-empty text block + ordered raw-json tool calls). Returns
     * {@code null} when the message cannot be matched 1:1 against streamed visible output events.
     */
    static Digest256 digestReplayedAssistantMessage(Msg msg, FramedHasher hasher) {
        if (msg == null || msg.getRole() != MsgRole.ASSISTANT) {
            return null;
        }
        Map<String, Object> metadata = msg.getMetadata();
        if (metadata != null) {
            for (String key : PROMPT_FORMAT_METADATA_KEYS) {
                Object val = metadata.get(key);
                if (val != null) {
                    if (MessageMetadataKeys.OUTPUT_LIMIT_REACHED.equals(key)
                            || MessageMetadataKeys.TOOL_RETURN_DIRECT.equals(key)) {
                        if (Boolean.TRUE.equals(val)) {
                            return null;
                        }
                    } else {
                        return null;
                    }
                }
            }
        }
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return null;
        }
        Digest256 textDigest = null;
        long textUtf8Bytes = 0L;
        boolean sawText = false;
        boolean sawTool = false;
        List<FinalizedToolCall> toolCalls = new ArrayList<>();
        Set<String> seenToolIds = new HashSet<>();

        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock tb) {
                if (sawText || sawTool) {
                    return null;
                }
                String text = tb.getText();
                if (text == null || text.isEmpty()) {
                    return null;
                }
                hasher.reset();
                textUtf8Bytes = hasher.putUtf8Raw(text);
                if (textUtf8Bytes <= 0L) {
                    return null;
                }
                textDigest = hasher.finishDigest();
                sawText = true;
            } else if (block instanceof ToolUseBlock tub) {
                sawTool = true;
                if (tub.isServerTool()
                        || tub.hasMalformedArguments()
                        || (tub.getMetadata() != null && !tub.getMetadata().isEmpty())) {
                    return null;
                }
                String id = tub.getId();
                String name = tub.getName();
                if (id == null || id.isEmpty() || name == null || name.isEmpty()) {
                    return null;
                }
                if (!seenToolIds.add(id)) {
                    return null;
                }
                String rawArgs = tub.getContent();
                if (rawArgs == null || rawArgs.isEmpty()) {
                    return null;
                }
                String resolvedArgs;
                try {
                    resolvedArgs = JsonUtils.resolveToolCallArgsJson(tub);
                } catch (RuntimeException e) {
                    return null;
                }
                if (!Objects.equals(rawArgs, resolvedArgs)) {
                    return null;
                }
                hasher.reset();
                long argsBytes = hasher.putUtf8Raw(resolvedArgs);
                if (argsBytes <= 0L) {
                    return null;
                }
                toolCalls.add(new FinalizedToolCall(id, name, hasher.finishDigest(), argsBytes));
            } else {
                // Reject ThinkingBlock, ToolResultBlock (server tool), and any non-replay block.
                return null;
            }
        }
        return finishOutputDigest(msg.getName(), textDigest, textUtf8Bytes, toolCalls, hasher);
    }

    private static Digest256 finishOutputDigest(
            String assistantName,
            Digest256 textDigest,
            long textUtf8Bytes,
            List<FinalizedToolCall> toolCalls,
            FramedHasher hasher) {
        if (textDigest == null && toolCalls.isEmpty()) {
            return null;
        }
        hasher.reset();
        hasher.putByte((byte) 0x4F);
        hasher.putString(assistantName);
        if (textDigest != null) {
            hasher.putByte(TAG_OUTPUT_TEXT);
            hasher.putDigest(textDigest);
            hasher.putLong(textUtf8Bytes);
        } else {
            hasher.putByte(TAG_NULL);
        }
        hasher.putInt(toolCalls.size());
        for (FinalizedToolCall tc : toolCalls) {
            hasher.putByte(TAG_OUTPUT_TOOL);
            hasher.putString(tc.id());
            hasher.putString(tc.name());
            hasher.putDigest(tc.argsDigest());
            hasher.putLong(tc.argsUtf8Bytes());
        }
        return hasher.finishDigest();
    }

    private record FinalizedToolCall(
            String id, String name, Digest256 argsDigest, long argsUtf8Bytes) {}

    /**
     * Incrementally hashes streamed text and tool-call argument chunks without buffering raw
     * payloads, using two-level block digests compatible with
     * {@link #digestReplayedAssistantMessage(Msg, FramedHasher)}.
     */
    static final class OutputDigestAccumulator {
        private final String assistantName;
        private final FramedHasher chunkHasher = new FramedHasher();
        private final Map<String, ToolCallHash> toolCalls = new LinkedHashMap<>();

        private boolean invalid;
        private boolean textStarted;
        private boolean textClosed;
        private Digest256 textDigest;
        private long textBytes;

        OutputDigestAccumulator(String assistantName) {
            this.assistantName = assistantName;
        }

        void invalidate() {
            this.invalid = true;
        }

        boolean isValid() {
            if (invalid) {
                return false;
            }
            if (textStarted && !textClosed) {
                return false;
            }
            if (textDigest == null && toolCalls.isEmpty()) {
                return false;
            }
            for (ToolCallHash tc : toolCalls.values()) {
                if (!tc.closed || tc.bytes <= 0L) {
                    return false;
                }
            }
            return true;
        }

        void onTextStart() {
            if (invalid || textStarted || !toolCalls.isEmpty()) {
                invalid = true;
                return;
            }
            textStarted = true;
            chunkHasher.reset();
            textBytes = 0L;
        }

        void onTextDelta(String delta) {
            if (invalid || !textStarted || textClosed) {
                invalid = true;
                return;
            }
            if (delta != null && !delta.isEmpty()) {
                textBytes += chunkHasher.putUtf8Raw(delta);
            }
        }

        void onTextEnd() {
            if (invalid || !textStarted || textClosed || textBytes <= 0L) {
                invalid = true;
                return;
            }
            textClosed = true;
            textDigest = chunkHasher.finishDigest();
        }

        void onToolStart(String toolCallId, String toolCallName) {
            if (invalid
                    || (textStarted && !textClosed)
                    || toolCallId == null
                    || toolCallId.isEmpty()
                    || toolCallName == null
                    || toolCallName.isEmpty()
                    || toolCalls.containsKey(toolCallId)) {
                invalid = true;
                return;
            }
            toolCalls.put(toolCallId, new ToolCallHash(toolCallId, toolCallName));
        }

        void onToolDelta(String toolCallId, String toolCallName, String delta) {
            if (invalid || toolCallId == null) {
                invalid = true;
                return;
            }
            ToolCallHash tc = toolCalls.get(toolCallId);
            if (tc == null || tc.closed || !Objects.equals(tc.name, toolCallName)) {
                invalid = true;
                return;
            }
            if (delta != null && !delta.isEmpty()) {
                tc.bytes += tc.hasher.putUtf8Raw(delta);
            }
        }

        void onToolEnd(String toolCallId, String toolCallName) {
            if (invalid || toolCallId == null) {
                invalid = true;
                return;
            }
            ToolCallHash tc = toolCalls.get(toolCallId);
            if (tc == null
                    || tc.closed
                    || !Objects.equals(tc.name, toolCallName)
                    || tc.bytes <= 0L) {
                invalid = true;
                return;
            }
            tc.closed = true;
            tc.finalDigest = tc.hasher.finishDigest();
        }

        Digest256 finishDigest() {
            if (!isValid()) {
                return null;
            }
            List<FinalizedToolCall> finalized = new ArrayList<>(toolCalls.size());
            for (ToolCallHash tc : toolCalls.values()) {
                finalized.add(new FinalizedToolCall(tc.id, tc.name, tc.finalDigest, tc.bytes));
            }
            return finishOutputDigest(
                    assistantName, textDigest, textBytes, finalized, new FramedHasher());
        }

        private static final class ToolCallHash {
            final String id;
            final String name;
            final FramedHasher hasher = new FramedHasher();
            long bytes;
            boolean closed;
            Digest256 finalDigest;

            ToolCallHash(String id, String name) {
                this.id = id;
                this.name = name;
            }
        }
    }
}
