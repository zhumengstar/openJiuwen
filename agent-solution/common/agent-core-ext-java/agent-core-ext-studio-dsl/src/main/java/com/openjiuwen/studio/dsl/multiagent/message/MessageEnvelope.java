/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.message;

import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Type-tagged message envelope base (Python {@code core/common/message_type.py:MessageEnvelope}).
 *
 * <p>Serialization is map-based with a {@code type} discriminator; the {@code future} (and the
 * send envelope's {@code streamHandler}) are deliberately excluded and reset to null on
 * {@code fromDict}, mirroring the Python contract "Future 不参与序列化".</p>
 *
 * @since 0.1.1
 */
public abstract class MessageEnvelope {
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Payload, may be null.
     */
    protected Object message;

    /**
     * Sender id, may be null.
     */
    protected Object sender;

    /**
     * Recipient id.
     */
    protected Object recipient;

    /**
     * Envelope metadata, may be null.
     */
    protected EnvelopeMetadata metadata;

    /**
     * Envelope id.
     */
    protected String messageId;

    /**
     * Response future, not serialized.
     */
    protected CompletableFuture<Object> future;

    /**
     * Base envelope fields.
     *
     * @param message payload
     * @param sender sender id, may be null
     * @param recipient recipient id
     * @param metadata envelope metadata, may be null
     * @param messageId envelope id, auto-generated when null
     * @param future response future, not serialized
     * @since 0.1.1
     */
    protected MessageEnvelope(Object message, Object sender, Object recipient, EnvelopeMetadata metadata,
            String messageId, CompletableFuture<Object> future) {
        this.message = message;
        this.sender = sender;
        this.recipient = recipient;
        this.metadata = metadata;
        this.messageId = messageId == null ? randomMessageId() : messageId;
        this.future = future;
    }

    /**
     * Python {@code secrets.token_hex(24)} parity — 48 hex chars.
     *
     * @return fresh message id
     * @since 0.1.1
     */
    public static String randomMessageId() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * message.
     *
     * @return payload
     * @since 0.1.1
     */
    public Object getMessage() {
        return message;
    }

    /**
     * sender.
     *
     * @return sender id, may be null
     * @since 0.1.1
     */
    public Object getSender() {
        return sender;
    }

    /**
     * recipient.
     *
     * @return recipient id
     * @since 0.1.1
     */
    public Object getRecipient() {
        return recipient;
    }

    /**
     * metadata.
     *
     * @return envelope metadata, may be null
     * @since 0.1.1
     */
    public EnvelopeMetadata getMetadata() {
        return metadata;
    }

    /**
     * messageId.
     *
     * @return envelope id
     * @since 0.1.1
     */
    public String getMessageId() {
        return messageId;
    }

    /**
     * Response future; excluded from serialization.
     *
     * @return future, may be null on restored envelopes
     * @since 0.1.1
     */
    public CompletableFuture<Object> getFuture() {
        return future;
    }

    /**
     * Sets future.
     *
     * @param future response future
     * @since 0.1.1
     */
    public void setFuture(CompletableFuture<Object> future) {
        this.future = future;
    }

    /**
     * Python {@code to_dict} parity — writes the {@code type} discriminator and base fields.
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", envelopeType());
        map.put("message", serializeMessage(message));
        map.put("sender", sender);
        map.put("recipient", recipient);
        map.put("metadata", metadata == null ? null : metadata.toDict());
        map.put("message_id", messageId);
        return map;
    }

    /**
     * Envelope discriminator used by {@link #fromDict(Map)}.
     *
     * @return type string
     * @since 0.1.1
     */
    protected abstract String envelopeType();

    /**
     * Python {@code MessageEnvelope.create_envelope_from_dict} parity — dispatches on the
     * {@code type} discriminator.
     *
     * @param data serialized envelope map
     * @return restored envelope (future/streamHandler reset to null)
     * @since 0.1.1
     */
    public static MessageEnvelope fromDict(Map<String, Object> data) {
        Object type = data == null ? null : data.get("type");
        if (SendMessageEnvelope.ENVELOPE_TYPE.equals(type)) {
            return SendMessageEnvelope.fromDict(data);
        }
        if (ResponseMessageEnvelope.ENVELOPE_TYPE.equals(type)) {
            return ResponseMessageEnvelope.fromDict(data);
        }
        throw new IllegalArgumentException("Unknown envelope type: " + type);
    }

    /**
     * Python {@code _serialize_message} parity — type-tagged recursive encoding; unknown objects
     * degrade to their string form like the Python oracle.
     *
     * @param value value to encode
     * @return encoded map
     * @since 0.1.1
     */
    public static Map<String, Object> serializeMessage(Object value) {
        Map<String, Object> encoded = new LinkedHashMap<>();
        if (value instanceof List<?> list) {
            List<Object> items = new ArrayList<>();
            for (Object item : list) {
                items.add(item instanceof Map<?, ?> || item instanceof List<?> || item instanceof StreamData
                        || item instanceof Message ? serializeMessage(item) : item);
            }
            encoded.put("type", "list");
            encoded.put("data", items);
            return encoded;
        }
        if (value instanceof Map<?, ?> map) {
            encoded.put("type", "dict");
            encoded.put("data", map);
            return encoded;
        }
        if (value instanceof StreamData streamData) {
            encoded.put("type", "StreamData");
            encoded.put("data", streamData.toDict());
            return encoded;
        }
        if (value instanceof Message message) {
            encoded.put("type", "Message");
            encoded.put("data", message.toDict());
            return encoded;
        }
        encoded.put("type", "primitive");
        encoded.put("data", value);
        return encoded;
    }

    /**
     * Python {@code _deserialize_message} parity — recurses for lists, returns raw data for
     * dicts, primitives and custom tags; empty when the encoded map is null.
     *
     * @param encoded encoded map
     * @return decoded value, or empty for a null encoded map
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static Optional<Object> deserializeMessage(Map<String, Object> encoded) {
        if (encoded == null || !"list".equals(encoded.get("type"))) {
            return encoded == null ? Optional.empty() : Optional.ofNullable(encoded.get("data"));
        }
        Object data = encoded.get("data");
        if (!(data instanceof List<?> items)) {
            return Optional.ofNullable(data);
        }
        List<Object> decoded = new ArrayList<>();
        for (Object item : items) {
            decoded.add(deserializeItem(item));
        }
        return Optional.of(decoded);
    }

    @SuppressWarnings("unchecked")
    private static Object deserializeItem(Object item) {
        if (!(item instanceof Map<?, ?> itemMap)) {
            return item;
        }
        Object innerType = itemMap.get("type");
        Map<String, Object> itemData = (Map<String, Object>) itemMap.get("data");
        if ("StreamData".equals(innerType)) {
            return StreamData.fromDict(itemData);
        }
        if ("Message".equals(innerType)) {
            return Message.fromDict(itemData);
        }
        return deserializeMessage((Map<String, Object>) itemMap).orElse(null);
    }

    /**
     * Envelope metadata (Python {@code EnvelopeMetadata}: {@code created_at} + {@code extra}).
     *
     * @since 0.1.1
     */
    public static final class EnvelopeMetadata {
        private final String createdAt;
        private final Map<String, Object> extra;

        /**
         * Metadata with defaults — UTC ISO timestamp, empty extra map.
         *
         * @since 0.1.1
         */
        public EnvelopeMetadata() {
            this(java.time.Instant.now().toString(), new LinkedHashMap<>());
        }

        /**
         * Metadata with explicit fields.
         *
         * @param createdAt ISO timestamp
         * @param extra extra map
         * @since 0.1.1
         */
        public EnvelopeMetadata(String createdAt, Map<String, Object> extra) {
            this.createdAt = createdAt;
            this.extra = extra == null ? new LinkedHashMap<>() : extra;
        }

        /**
         * created_at.
         *
         * @return ISO timestamp
         * @since 0.1.1
         */
        public String getCreatedAt() {
            return createdAt;
        }

        /**
         * extra.
         *
         * @return extra map
         * @since 0.1.1
         */
        public Map<String, Object> getExtra() {
            return extra;
        }

        /**
         * Python {@code to_dict} parity.
         *
         * @return serializable map
         * @since 0.1.1
         */
        public Map<String, Object> toDict() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("created_at", createdAt);
            map.put("extra", extra);
            return map;
        }

        /**
         * Python {@code from_dict} parity.
         *
         * @param map serializable map
         * @return restored metadata
         * @since 0.1.1
         */
        @SuppressWarnings("unchecked")
        public static EnvelopeMetadata fromDict(Map<String, Object> map) {
            if (map == null) {
                return new EnvelopeMetadata();
            }
            Object createdAt = map.get("created_at");
            Object extra = map.get("extra");
            return new EnvelopeMetadata(createdAt == null ? java.time.Instant.now().toString()
                    : String.valueOf(createdAt), extra instanceof Map<?, ?> extraMap
                    ? new LinkedHashMap<>((Map<String, Object>) extraMap) : new LinkedHashMap<>());
        }
    }
}
