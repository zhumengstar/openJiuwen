/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiResponsePart;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.ResponsePartKind;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A2UI response parsing helpers.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/parser.py}. The Java port
 * replaces the SDK's
 * {@code a2ui.parser.parser.parse_response} with a minimal
 * inline parser (text + tagged-JSON + raw-JSON + JSONL) so the
 * runtime doesn't need the A2UI SDK to assemble response parts.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Public functions (7): migrated with real bodies.</li>
 *   <li>SDK parse_response: replaced with inline implementation
 *       (matches the SDK behaviour for tagged-text + raw-JSON
 *       + JSONL; full SDK call deferred to when the A2UI SDK
 *       ships a Java port).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiParser {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiParser.class);

    /** Tagged-block open / close markers for the A2UI wire format. */
    public static final String A2UI_OPEN_TAG = "<a2ui_message>";
    public static final String A2UI_CLOSE_TAG = "</a2ui_message>";

    /** The 4 A2UI server-to-client message types. */
    private static final Set<String> A2UI_MESSAGE_KEYS = new LinkedHashSet<>(List.of(
            "beginRendering", "surfaceUpdate", "dataModelUpdate", "deleteSurface"));

    private A2uiParser() {
    }

    /**
     * Whether a value is exactly one A2UI server-to-client
     * message. Mirrors Python's {@code is_a2ui_message}.
     */
    public static boolean isA2uiMessage(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return false;
        }
        int hits = 0;
        for (Object key : map.keySet()) {
            if (A2UI_MESSAGE_KEYS.contains(String.valueOf(key))) {
                hits++;
            }
        }
        return hits == 1;
    }

    /**
     * Coerce a value into a list of A2UI messages (deep-copied).
     * Returns null when the value is not a valid A2UI message /
     * list. Mirrors Python's {@code coerce_message_list}.
     */
    public static List<Map<String, Object>> coerceMessageList(Object value) {
        if (value instanceof List<?> list
                && list.stream().allMatch(A2uiParser::isA2uiMessage)) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) item;
                out.add(deepCopy(cast));
            }
            return out;
        }
        if (isA2uiMessage(value)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) value;
            List<Map<String, Object>> single = new ArrayList<>();
            single.add(deepCopy(cast));
            return single;
        }
        return null;
    }

    /**
     * Iterate (block_index, body) for every {@code <a2ui_message>}
     * block in {@code text}. Mirrors Python's
     * {@code iter_tagged_block_bodies}.
     */
    public static List<int[]> iterTaggedBlockBodies(String text) {
        List<int[]> blocks = new ArrayList<>();
        if (text == null) {
            return blocks;
        }
        int cursor = 0;
        while (true) {
            int start = text.indexOf(A2UI_OPEN_TAG, cursor);
            if (start < 0) {
                return blocks;
            }
            int bodyStart = start + A2UI_OPEN_TAG.length();
            int end = text.indexOf(A2UI_CLOSE_TAG, bodyStart);
            if (end < 0) {
                blocks.add(new int[]{blocks.size(), bodyStart});
                return blocks;
            }
            blocks.add(new int[]{blocks.size(), bodyStart, end});
            cursor = end + A2UI_CLOSE_TAG.length();
        }
    }

    /**
     * Strip every tagged block from {@code text} and return the
     * remaining text. Mirrors Python's
     * {@code strip_tagged_a2ui_blocks}.
     */
    public static String stripTaggedA2uiBlocks(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (true) {
            int start = text.indexOf(A2UI_OPEN_TAG, cursor);
            if (start < 0) {
                out.append(text, cursor, text.length());
                break;
            }
            out.append(text, cursor, start);
            int end = text.indexOf(A2UI_CLOSE_TAG, start + A2UI_OPEN_TAG.length());
            if (end < 0) {
                break;
            }
            cursor = end + A2UI_CLOSE_TAG.length();
        }
        return out.toString().strip();
    }

    /**
     * Parse raw JSON (object or list) into a list of A2UI
     * messages. Returns null on parse failure or non-A2UI content.
     */
    public static List<Map<String, Object>> parseRawJson(String text) {
        if (text == null) {
            return null;
        }
        String stripped = text.strip();
        if (stripped.isEmpty() || (!stripped.startsWith("[") && !stripped.startsWith("{"))) {
            return null;
        }
        Object parsed;
        try {
            parsed = MiniJsonReader.read(stripped);
        } catch (Exception ex) {
            return null;
        }
        return coerceMessageList(parsed);
    }

    /**
     * Parse JSONL (one A2UI message per line) into a list of
     * A2UI messages. Returns null on parse failure.
     */
    public static List<Map<String, Object>> parseJsonl(String text) {
        if (text == null) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        if (lines.isEmpty()) {
            return null;
        }
        for (String line : lines) {
            if (!(line.startsWith("{") && line.endsWith("}"))) {
                return null;
            }
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        for (String line : lines) {
            Object parsed;
            try {
                parsed = MiniJsonReader.read(line);
            } catch (Exception ex) {
                return null;
            }
            if (!isA2uiMessage(parsed)) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) parsed;
            messages.add(cast);
        }
        return messages;
    }

    /**
     * Parse a model response into a list of response parts. Tries
     * JSONL → raw JSON → inline tagged blocks. Mirrors Python's
     * {@code parse_a2ui_response}.
     */
    public static List<A2uiResponsePart> parseA2uiResponse(String content) {
        String text = content == null ? "" : content;
        if (text.strip().isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> jsonlMessages = parseJsonl(text);
        if (jsonlMessages != null) {
            return List.of(new A2uiResponsePart(ResponsePartKind.A2UI, "",
                    new ArrayList<>(jsonlMessages)));
        }
        List<Map<String, Object>> rawJsonMessages = parseRawJson(text);
        if (rawJsonMessages != null) {
            return List.of(new A2uiResponsePart(ResponsePartKind.A2UI, "",
                    new ArrayList<>(rawJsonMessages)));
        }
        List<A2uiResponsePart> parts = new ArrayList<>();
        for (TaggedSegment seg : parseTaggedSegments(text)) {
            String partText = seg.text == null ? "" : seg.text.strip();
            if (!partText.isEmpty()) {
                parts.add(new A2uiResponsePart(ResponsePartKind.TEXT, partText, null));
            }
            List<Map<String, Object>> messages = coerceMessageList(seg.a2uiJson);
            if (messages != null) {
                parts.add(new A2uiResponsePart(ResponsePartKind.A2UI, "",
                        new ArrayList<>(messages)));
            }
        }
        if (parts.isEmpty()) {
            return List.of(new A2uiResponsePart(ResponsePartKind.TEXT, text, null));
        }
        return parts;
    }

    /**
     * Whether the content might contain A2UI output. Mirrors
     * Python's {@code may_contain_a2ui_content}.
     */
    public static boolean mayContainA2uiContent(String content) {
        String text = content == null ? "" : content;
        if (text.contains(A2UI_OPEN_TAG)) {
            return true;
        }
        if (parseJsonl(text) != null) {
            return true;
        }
        return parseRawJson(text) != null;
    }

    // ── Inline tagged-segment parser (replaces SDK parse_response) ──

    /** A single parsed text + optional inline-a2ui-json segment. */
    private record TaggedSegment(String text, Object a2uiJson) {
    }

    /**
     * Minimal inline parse_response replacement. Walks the text and
     * alternates plain text segments with tagged A2UI JSON
     * segments. The Python SDK's parse_response is replaced here
     * because the Java SDK is not in scope.
     */
    private static List<TaggedSegment> parseTaggedSegments(String text) {
        List<TaggedSegment> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        int cursor = 0;
        while (true) {
            int start = text.indexOf(A2UI_OPEN_TAG, cursor);
            if (start < 0) {
                if (cursor < text.length()) {
                    out.add(new TaggedSegment(text.substring(cursor), null));
                }
                return out;
            }
            if (start > cursor) {
                out.add(new TaggedSegment(text.substring(cursor, start), null));
            }
            int bodyStart = start + A2UI_OPEN_TAG.length();
            int end = text.indexOf(A2UI_CLOSE_TAG, bodyStart);
            Object parsed = null;
            if (end < 0) {
                String body = text.substring(bodyStart);
                parsed = tryParseJson(body);
                out.add(new TaggedSegment(null, parsed));
                return out;
            }
            String body = text.substring(bodyStart, end);
            parsed = tryParseJson(body);
            out.add(new TaggedSegment(null, parsed));
            cursor = end + A2UI_CLOSE_TAG.length();
        }
    }

    private static Object tryParseJson(String body) {
        if (body == null) {
            return null;
        }
        try {
            return MiniJsonReader.read(body.strip());
        } catch (Exception ex) {
            LOG.debug("[A2uiParser] inline json parse failed: {}", ex.getMessage());
            return null;
        }
    }

    private static Map<String, Object> deepCopy(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) map;
            return deepCopy(cast);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(deepCopyValue(item));
            }
            return out;
        }
        return value;
    }
}
