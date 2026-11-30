/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.message;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Response envelope enqueued by member dispatch to resolve the sender's future (Python
 * {@code core/common/message_type.py:ResponseMessageEnvelope}). Carries the
 * {@code original_message_id} linking back to the send envelope.
 *
 * @since 0.1.1
 */
public final class ResponseMessageEnvelope extends MessageEnvelope {
    /**
     * Python {@code to_dict} discriminator value.
     *
     * @since 0.1.1
     */
    public static final String ENVELOPE_TYPE = "ResponseMessageEnvelope";

    private String originalMessageId;

    /**
     * Full constructor.
     *
     * @param message member-produced control-flow messages
     * @param sender responding member id
     * @param recipient original sender id
     * @param originalMessageId id of the send envelope this responds to
     * @param future sender future to complete
     * @since 0.1.1
     */
    public ResponseMessageEnvelope(Object message, Object sender, Object recipient, String originalMessageId,
            CompletableFuture<Object> future) {
        super(message, sender, recipient, null, null, future);
        this.originalMessageId = originalMessageId;
    }

    /**
     * originalMessageId.
     *
     * @return id of the originating send envelope
     * @since 0.1.1
     */
    public String getOriginalMessageId() {
        return originalMessageId;
    }

    @Override
    protected String envelopeType() {
        return ENVELOPE_TYPE;
    }

    @Override
    public Map<String, Object> toDict() {
        Map<String, Object> map = super.toDict();
        map.put("original_message_id", originalMessageId);
        return map;
    }

    /**
     * Python {@code ResponseMessageEnvelope.from_dict} parity — future reset to null.
     *
     * @param data serialized map
     * @return restored envelope
     * @since 0.1.1
     */
    public static ResponseMessageEnvelope fromDict(Map<String, Object> data) {
        Object message = data == null ? null
                : deserializeMessage(asEncodedMap(data.get("message"))).orElse(null);
        Object sender = data == null ? null : data.get("sender");
        Object recipient = data == null ? null : data.get("recipient");
        Object originalMessageId = data == null ? null : data.get("original_message_id");
        Object messageId = data == null ? null : data.get("message_id");
        ResponseMessageEnvelope envelope = new ResponseMessageEnvelope(message, sender, recipient,
                originalMessageId == null ? null : String.valueOf(originalMessageId), null);
        envelope.messageId = messageId == null ? envelope.messageId : String.valueOf(messageId);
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
