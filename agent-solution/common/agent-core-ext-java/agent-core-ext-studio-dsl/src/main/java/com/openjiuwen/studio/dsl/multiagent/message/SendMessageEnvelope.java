/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.message;

import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Send envelope queued by {@code StandaloneRunner#sendMessage} (Python
 * {@code core/common/message_type.py:SendMessageEnvelope}). Carries the fresh response future and
 * the per-send {@link StreamHandler}; both are excluded from serialization and reset to null on
 * restore.
 *
 * @since 0.1.1
 */
public final class SendMessageEnvelope extends MessageEnvelope {
    /**
     * Python {@code to_dict} discriminator value.
     *
     * @since 0.1.1
     */
    public static final String ENVELOPE_TYPE = "SendMessageEnvelope";

    private StreamHandler streamHandler;

    /**
     * Full field constructor (future included).
     *
     * @param message payload
     * @param sender sender id
     * @param recipient recipient id
     * @param streamHandler per-send stream handler, may be null
     * @param messageId envelope id
     * @param future response future
     * @since 0.1.1
     */
    public SendMessageEnvelope(Object message, Object sender, Object recipient, StreamHandler streamHandler,
            String messageId, CompletableFuture<Object> future) {
        super(message, sender, recipient, null, messageId, future);
        this.streamHandler = streamHandler;
    }

    /**
     * Convenience constructor — auto id, no future (used by restored/queued envelopes).
     *
     * @param message payload
     * @param sender sender id
     * @param recipient recipient id
     * @param streamHandler per-send stream handler, may be null
     * @since 0.1.1
     */
    public SendMessageEnvelope(Object message, Object sender, Object recipient, StreamHandler streamHandler) {
        this(message, sender, recipient, streamHandler, null, null);
    }

    /**
     * streamHandler.
     *
     * @return per-send stream handler, may be null
     * @since 0.1.1
     */
    public StreamHandler getStreamHandler() {
        return streamHandler;
    }

    @Override
    protected String envelopeType() {
        return ENVELOPE_TYPE;
    }

    @Override
    public Map<String, Object> toDict() {
        return super.toDict();
    }

    /**
     * Python {@code SendMessageEnvelope.from_dict} parity — future/streamHandler reset to null.
     *
     * @param data serialized map
     * @return restored envelope
     * @since 0.1.1
     */
    public static SendMessageEnvelope fromDict(Map<String, Object> data) {
        Object message = data == null ? null
                : deserializeMessage(asEncodedMap(data.get("message"))).orElse(null);
        Object sender = data == null ? null : data.get("sender");
        Object recipient = data == null ? null : data.get("recipient");
        Object messageId = data == null ? null : data.get("message_id");
        Object metadata = data == null ? null : data.get("metadata");
        EnvelopeMetadata restored = metadata instanceof Map<?, ?> metadataMap
                ? EnvelopeMetadata.fromDict(castMap(metadataMap)) : null;
        SendMessageEnvelope envelope = new SendMessageEnvelope(message, sender, recipient, null,
                messageId == null ? null : String.valueOf(messageId), null);
        envelope.metadata = restored;
        return envelope;
    }

    private static Map<String, Object> asEncodedMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return castMap(map);
        }
        Map<String, Object> encoded = new java.util.LinkedHashMap<>();
        encoded.put("type", "primitive");
        encoded.put("data", value);
        return encoded;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
