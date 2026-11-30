/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Format A2UI responses into plain text for fallback paths.
 *
 * <p>Mirrors the four functions in Python's
 * {@code jiuwenswarm/server/runtime/a2ui/text_formatter.py}:
 * three private static helpers ({@link #literalValue},
 * {@link #extractComponentText}, {@link #summarizeMessages}) and
 * one public entry point ({@link #formatForTextChannel}).</p>
 *
 * <p>The text formatter is intentionally decoupled from the A2UI
 * SDK: the only SDK touchpoint is the literal
 * {@code <a2ui_message>...</a2ui_message>} opening tag, which
 * Python imports from {@code a2ui.schema.constants.A2UI_OPEN_TAG}.
 * The Java port inlines that string literal so the formatter can
 * compile in isolation. If the A2UI SDK is later ported, this
 * string should be replaced with the SDK constant.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Four functions: migrated.</li>
 *   <li>The caller ({@code A2uiProtocolSpec.format_for_text_channel})
 *       and the {@code A2UI_OPEN_TAG} import from the A2UI SDK:
 *       still blocked-by-implementation.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiTextFormatter {

    /**
     * The opening tag used to wrap A2UI JSON blocks in assistant
     * responses. Mirrors Python's
     * {@code a2ui.schema.constants.A2UI_OPEN_TAG}. Inlined here so
     * the formatter compiles without the A2UI SDK.
     */
    static final String A2UI_OPEN_TAG = "<a2ui_message>";

    private A2uiTextFormatter() {
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    /**
     * Pull the first recognised literal value out of a wire node.
     * Mirrors Python's {@code _literal_value}. Returns {@code null}
     * if the input is not a dict or carries no recognised literal
     * key.
     */
    static String literalValue(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        String[] keys = {
                "literalString", "literalNumber", "literalBoolean",
                "valueString", "valueNumber", "valueBoolean",
        };
        for (String key : keys) {
            if (map.containsKey(key)) {
                return String.valueOf(map.get(key));
            }
        }
        return null;
    }

    /**
     * Extract human-readable text snippets from one A2UI component
     * node. Mirrors Python's {@code _extract_component_text}. The
     * returned list is empty when the input is not a component
     * dict; otherwise it contains the {@code Text} / labelled
     * field / {@code MultipleChoice} option / {@code Button} action
     * snippets in declaration order.
     */
    static List<String> extractComponentText(Map<String, Object> componentNode) {
        List<String> snippets = new ArrayList<>();
        if (!(componentNode.get("component") instanceof Map<?, ?> component)) {
            return snippets;
        }
        for (Map.Entry<?, ?> entry : component.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> props)) {
                continue;
            }
            String componentName = String.valueOf(entry.getKey());
            switch (componentName) {
                case "Text" -> {
                    String text = literalValue(props.get("text"));
                    if (text != null && !text.isEmpty()) {
                        snippets.add(text);
                    }
                }
                case "TextField", "CheckBox", "Slider" -> {
                    String label = literalValue(props.get("label"));
                    if (label != null && !label.isEmpty()) {
                        snippets.add(label);
                    }
                }
                case "MultipleChoice" -> {
                    Object optionsObj = props.get("options");
                    if (optionsObj instanceof List<?> options) {
                        for (Object option : options) {
                            if (option instanceof Map<?, ?> optMap) {
                                String label = literalValue(optMap.get("label"));
                                if (label != null && !label.isEmpty()) {
                                    snippets.add(label);
                                }
                            }
                        }
                    }
                }
                case "Button" -> {
                    Object actionObj = props.get("action");
                    if (actionObj instanceof Map<?, ?> action) {
                        Object name = action.get("name");
                        if (name != null) {
                            snippets.add("Action: " + name);
                        }
                    }
                }
                default -> {
                    /* Other component types contribute no text. */
                }
            }
        }
        return snippets;
    }

    /**
     * Summarise the {@code beginRendering}, {@code surfaceUpdate},
     * {@code dataModelUpdate} and {@code deleteSurface} messages
     * into a flat list of human-readable lines. Mirrors Python's
     * {@code _summarize_messages}.
     */
    static List<String> summarizeMessages(List<Map<String, Object>> messages) {
        List<String> lines = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            if (message.containsKey("beginRendering")) {
                Object beginObj = message.get("beginRendering");
                String surfaceId = "default";
                if (beginObj instanceof Map<?, ?> beginMap) {
                    Object sid = beginMap.get("surfaceId");
                    if (sid != null) {
                        surfaceId = String.valueOf(sid);
                    }
                }
                lines.add("A2UI surface: " + surfaceId);
            } else if (message.containsKey("surfaceUpdate")) {
                Object updateObj = message.get("surfaceUpdate");
                if (updateObj instanceof Map<?, ?> updateMap) {
                    Object componentsObj = updateMap.get("components");
                    if (componentsObj instanceof List<?> components) {
                        for (Object component : components) {
                            if (component instanceof Map<?, ?> componentMap) {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> typed = (Map<String, Object>) componentMap;
                                lines.addAll(extractComponentText(typed));
                            }
                        }
                    }
                }
            } else if (message.containsKey("dataModelUpdate")) {
                Object dataObj = message.get("dataModelUpdate");
                if (dataObj instanceof Map<?, ?> dataMap) {
                    Object contentsObj = dataMap.get("contents");
                    if (contentsObj instanceof List<?> contents) {
                        for (Object entry : contents) {
                            if (!(entry instanceof Map<?, ?> entryMap)) {
                                continue;
                            }
                            @SuppressWarnings("unchecked")
                            Map<String, Object> typed = (Map<String, Object>) entryMap;
                            String value = literalValue(typed);
                            if (value != null && !value.isEmpty()) {
                                Object keyObj = typed.get("key");
                                String key = keyObj == null ? "" : String.valueOf(keyObj);
                                lines.add(key + ": " + value);
                            }
                        }
                    }
                }
            } else if (message.containsKey("deleteSurface")) {
                Object delObj = message.get("deleteSurface");
                String surfaceId = "default";
                if (delObj instanceof Map<?, ?> delMap) {
                    Object sid = delMap.get("surfaceId");
                    if (sid != null) {
                        surfaceId = String.valueOf(sid);
                    }
                }
                lines.add("A2UI surface deleted: " + surfaceId);
            }
        }
        return lines;
    }

    // ------------------------------------------------------------------
    // Public entry point
    // ------------------------------------------------------------------

    /**
     * Functional shape of the {@code parse_response} callback.
     * Mirrors Python's
     * {@code Callable[[str], list[A2UIResponsePart]]}.
     */
    @FunctionalInterface
    public interface ResponseParser {
        List<A2uiTypes.A2uiResponsePart> parse(String content);
    }

    /**
     * Functional shape of the {@code validate_response} callback.
     * Mirrors Python's
     * {@code Callable[[str], A2UIValidationResult]}.
     */
    @FunctionalInterface
    public interface ResponseValidator {
        A2uiTypes.A2uiValidationResult validate(String content);
    }

    /**
     * Strip tagged A2UI blocks from {@code content} if the
     * response is invalid, then summarise the remaining segments
     * into a plain-text fallback. Mirrors Python's
     * {@code format_for_text_channel}.
     *
     * <p>The {@code parseResponse} / {@code validateResponse}
     * callbacks are injected so this class stays decoupled from
     * the A2UI parser / validator (which still depend on the
     * unported A2UI SDK). When the SDK lands, the caller can pass
     * the real {@code A2UIProtocolSpec.parse_response} /
     * {@code A2UIProtocolSpec.validate_response} as the
     * implementation.</p>
     *
     * @param content         The raw assistant response.
     * @param parseResponse   How to split {@code content} into
     *                        text / A2UI segments.
     * @param validateResponse How to validate a tagged block.
     * @return The plain-text summary, or an empty string when
     *         nothing usable can be extracted.
     */
    public static String formatForTextChannel(
            String content,
            ResponseParser parseResponse,
            ResponseValidator validateResponse) {
        if (content != null && content.contains(A2UI_OPEN_TAG)) {
            A2uiTypes.A2uiValidationResult validation = validateResponse.validate(content);
            if (!validation.valid()) {
                return stripTaggedA2uiBlocks(content);
            }
        }
        List<A2uiTypes.A2uiResponsePart> parts;
        try {
            parts = parseResponse.parse(content);
        } catch (Exception ex) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (A2uiTypes.A2uiResponsePart part : parts) {
            if (part.kind() == A2uiTypes.ResponsePartKind.TEXT) {
                if (part.text() != null && !part.text().strip().isEmpty()) {
                    lines.add(part.text().strip());
                }
                continue;
            }
            if (part.kind() != A2uiTypes.ResponsePartKind.A2UI) {
                continue;
            }
            List<String> summary = summarizeMessages(part.messages());
            if (!summary.isEmpty()) {
                lines.addAll(summary);
            }
        }
        StringBuilder joined = new StringBuilder();
        boolean first = true;
        for (String line : lines) {
            if (line == null || line.isEmpty()) {
                continue;
            }
            if (!first) {
                joined.append('\n');
            }
            joined.append(line);
            first = false;
        }
        return joined.toString().strip();
    }

    /**
     * Best-effort tagged-block stripper used by
     * {@link #formatForTextChannel} when the validator rejects a
     * tagged response. Mirrors Python's
     * {@code parser.strip_tagged_a2ui_blocks}. The Java port
     * drops every {@code <a2ui_message>...</a2ui_message>}
     * segment and returns whatever text remains.
     */
    static String stripTaggedA2uiBlocks(String content) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        return stripSimple(content, "<a2ui_message>", "</a2ui_message>");
    }

    private static String stripSimple(String content, String open, String close) {
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (cursor < content.length()) {
            int start = content.indexOf(open, cursor);
            if (start < 0) {
                out.append(content, cursor, content.length());
                break;
            }
            if (start > cursor) {
                out.append(content, cursor, start);
            }
            int end = content.indexOf(close, start + open.length());
            if (end < 0) {
                // Unterminated block: drop the open tag and everything after.
                cursor = content.length();
                break;
            }
            cursor = end + close.length();
        }
        return out.toString();
    }
}
