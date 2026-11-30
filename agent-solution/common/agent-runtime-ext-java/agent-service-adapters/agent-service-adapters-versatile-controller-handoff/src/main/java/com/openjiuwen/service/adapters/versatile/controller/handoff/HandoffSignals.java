/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Upstream not-in-scope signal (二级退回一级, spec 2.2/4.4): a controller handoff message
 * whose type is configured in {@code handoff.signal.handoff-types} produces NO outbound
 * call — the adapter answers its caller with this marker envelope. In a chained
 * invocation (L1&rarr;L2) the envelope rides the normal answer channel back to L1's
 * handoff executor, which detects it and re-runs its own controller for
 * re-recognition; addressed directly, the envelope is the end response and re-routing
 * is the caller's decision.
 *
 * <p>The companion signal {@link #TYPE_IN_SCOPE_INTENT_CHANGE} (领域内意图跳转) covers a
 * controller handoff whose {@code node_name} is "领域内意图跳转" and whose summary carries
 * the new intent name as a plain string (e.g. "领域内意图名称").
 * {@link #inScopeIntentChangeEnvelope} builds its marker; {@link #isInScopeIntentChange}
 * detects it as an else-if branch after {@link #isNotInScope} — the two types are
 * mutually exclusive.
 *
 * @since 2026-08-19
 */
public final class HandoffSignals {
    /** Envelope discriminator field value. */
    public static final String TYPE_NOT_IN_SCOPE = "versatile_handoff_not_in_scope";

    /** Envelope discriminator for an in-scope intent change (领域内意图跳转). */
    public static final String TYPE_IN_SCOPE_INTENT_CHANGE = "versatile_handoff_in_scope_intent_change";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Fallback marker pattern for results prefixed with non-JSON text. */
    private static final Pattern ENVELOPE_TYPE_MARKER = Pattern.compile(
            "\"type\"\\s*:\\s*\"" + TYPE_NOT_IN_SCOPE + "\"");

    /** Fallback marker pattern for the in-scope intent-change envelope. */
    private static final Pattern IN_SCOPE_INTENT_CHANGE_MARKER = Pattern.compile(
            "\"type\"\\s*:\\s*\"" + TYPE_IN_SCOPE_INTENT_CHANGE + "\"");

    private HandoffSignals() {
    }

    /**
     * Builds the marker envelope for a not-in-scope handoff.
     *
     * @param handoff the classified handoff message
     * @return JSON envelope string
     */
    public static String notInScopeEnvelope(IntentHandoff handoff) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", TYPE_NOT_IN_SCOPE);
        payload.put("handoff_type", handoff.handoffType());
        if (handoff.intentId() != null) {
            payload.put("intent", handoff.intentId());
        }
        if (handoff.businessDomain() != null) {
            payload.put("domain", handoff.businessDomain());
        }
        payload.put("message", "request not in this business domain");
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (IOException ex) {
            return "{\"type\":\"" + TYPE_NOT_IN_SCOPE + "\"}";
        }
    }

    /**
     * Builds the marker envelope for an in-scope intent change (领域内意图跳转). The
     * controller summary carries the new intent name as a plain string (e.g.
     * "领域内意图名称"); this builder stores it verbatim in the {@code intent} field,
     * mirroring {@link #notInScopeEnvelope}. Falls back to a bare
     * {@code {"type":...}} body when final serialization fails.
     *
     * @param handoff the classified handoff message whose {@code intentId} holds the
     *                summary (new intent name)
     * @return JSON envelope string
     */
    public static String inScopeIntentChangeEnvelope(IntentHandoff handoff) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", TYPE_IN_SCOPE_INTENT_CHANGE);
        payload.put("handoff_type", handoff.handoffType());
        if (handoff.intentId() != null) {
            payload.put("intent", handoff.intentId());
        }
        if (handoff.businessDomain() != null) {
            payload.put("domain", handoff.businessDomain());
        }
        payload.put("message", "request intent changed within business domain");
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (IOException ex) {
            return "{\"type\":\"" + TYPE_IN_SCOPE_INTENT_CHANGE + "\"}";
        }
    }

    /**
     * Detects the marker envelope in a downstream answer.
     *
     * <p>The result may carry more than the envelope: in streaming mode frames emitted
     * before the not-in-scope signal (e.g. partial business answers that bypass
     * result-node-name extraction) ride the same answer channel, and the caller's task
     * result is the concatenation of all business artifacts. The envelope must still
     * win, so this scans every top-level JSON value in the result instead of requiring
     * the whole string to be exactly one envelope object; results prefixed with
     * non-JSON text fall back to a delimited marker match.
     *
     * @param result the downstream {@code RemoteCallOutcome.result} (may be {@code null})
     * @return {@code true} when the result carries the not-in-scope marker
     */
    public static boolean isNotInScope(String result) {
        return envelopeTypeMatches(result, TYPE_NOT_IN_SCOPE, ENVELOPE_TYPE_MARKER);
    }

    /**
     * Detects the in-scope intent-change marker envelope in a downstream answer.
     * Else-if companion to {@link #isNotInScope}: scans the same result stream for
     * {@link #TYPE_IN_SCOPE_INTENT_CHANGE}. The two envelope types are mutually
     * exclusive — a result carrying the not-in-scope marker will not match here, and
     * vice versa.
     *
     * @param result the downstream {@code RemoteCallOutcome.result} (may be {@code null})
     * @return {@code true} when the result carries the in-scope intent-change marker
     */
    public static boolean isInScopeIntentChange(String result) {
        return envelopeTypeMatches(result, TYPE_IN_SCOPE_INTENT_CHANGE, IN_SCOPE_INTENT_CHANGE_MARKER);
    }

    /**
     * Shared envelope scanner: walks every top-level JSON object in the result and
     * tests its {@code type} field for an exact match; results prefixed with
     * non-JSON text fall back to a delimited marker match.
     *
     * @param result the downstream result string to scan (may be {@code null})
     * @param type   the envelope discriminator value to match against the {@code type} field
     * @param marker fallback regex pattern for non-JSON-text-prefixed results
     * @return {@code true} when the result carries an envelope matching the given type
     */
    private static boolean envelopeTypeMatches(String result, String type, Pattern marker) {
        if (result == null || result.isBlank()) {
            return false;
        }
        try (JsonParser parser = MAPPER.getFactory().createParser(result)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token != JsonToken.START_OBJECT) {
                    parser.skipChildren();
                    continue;
                }
                JsonNode node = parser.readValueAsTree();
                if (node.isObject() && type.equals(node.path("type").asText(null))) {
                    return true;
                }
            }
        } catch (IOException ex) {
            return marker.matcher(result).find();
        }
        return false;
    }
}
