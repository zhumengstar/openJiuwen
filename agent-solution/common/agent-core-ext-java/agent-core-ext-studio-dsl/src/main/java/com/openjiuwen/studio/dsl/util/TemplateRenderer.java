/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Simple ${key} / ${a.b} / {{key}} substitution from a flat or nested map (Studio message templates).
 *
 * <p>H12: Iterator/Iterable values (stream chunks from upstream LLM) are drained and joined as text,
 * matching FlowEnd {@code expandTemplateChunks} / Python {@code render_stream} consumption — not
 * {@code String.valueOf(iterator)} object-reference garbage. {@link #expandTemplateChunks} supports
 * progressive PARTIAL_CONTENT emission for Message/Card stream paths.
 *
 * <p>Semantics follow the Python oracle {@code TemplateUtils.render_template}
 * ({@code openjiuwen/core/workflow/components/flow/end_comp.py}): the template is rendered with
 * {@code string.Template.safe_substitute}, so an unresolved placeholder survives instead of
 * collapsing to an empty string. The oracle rewrites {@code {{}} → $} before substituting, so a
 * miss keeps the <em>rewritten</em> form ({@code render_template("尊敬的{{name}}", {})} returns
 * {@code '尊敬的$name'}); Java reproduces that rewriting on a miss (PR#756 review), keeping both
 * sides byte-identical — the raw group is preserved, so {@code {{ name }}} survives as
 * {@code $ name } exactly like CPython (the space breaks the Template identifier pattern). Values
 * are rendered with Python {@code str()} formatting, and a dict value is first normalized through
 * {@code Message._extract_stream_piece} ({@code flow_message.py}) to its preferred display field.
 *
 * @since 2026-08-17
 */
public final class TemplateRenderer {
    private static final Pattern DOLLAR = Pattern.compile("\\$\\{([^}]+)}");

    /**
     * Studio / Python {@code {{key}}} placeholders (message / QA / end).
     */
    private static final Pattern MUSTACHE = Pattern.compile("\\{\\{([^{}]+?)}}");

    /** Python {@code USER_FIELDS}; the envelope key unwrapped first by {@code _extract_stream_piece}. */
    private static final String USER_FIELDS = "userFields";

    /** {@code _extract_stream_piece}: display fields inside the {@code userFields} container. */
    private static final String[] USER_FIELD_KEYS = {"raw_output", "answer", "response", "result", "content"};

    /** {@code _extract_stream_piece}: display fields at the top level ({@code raw_output} is last here). */
    private static final String[] DIRECT_KEYS = {"answer", "response", "result", "content", "raw_output"};

    private TemplateRenderer() {}

    /**
     * render.
     *
     * @param template template
     * @param fields fields
     * @return result
     */
    public static String render(String template, Map<String, Object> fields) {
        if (template == null) {
            return "";
        }
        String step1 = substitute(DOLLAR, template, fields, false);
        return substitute(MUSTACHE, step1, fields, true);
    }

    /**
     * Segment a template into progressive-output pieces — Python {@code TemplateProcessor.render_stream}
     * ({@code openjiuwen/core/workflow/components/flow/end_comp.py:356-441}), the source of the
     * {@code partial_content} frames of a message node.
     *
     * <p>The template is split on {@code {{var}}} exactly like the oracle's
     * {@code render_template_to_list} regex ({@code r'(\{\{[^}]+\}\})'} with empty pieces dropped):
     * each static piece yields one element, each variable yields one element after the same
     * normalization {@link #render} applies (M31: dict → {@code _extract_stream_piece} display field,
     * Python {@code str()} formatting). A variable whose value is a live {@link Iterator} — the Java
     * analogue of Python's {@code AsyncGenerator} — expands to one element per chunk, mirroring
     * {@code render_stream}'s {@code async for frame in value} loop.
     *
     * <p>M31 (PR#756) holds here too: a missing or null variable keeps the oracle's rewritten
     * {@code $name} form, so {@code String.join("", renderSegments(t, f))} equals
     * {@link #render}(t, f) for every template whose values carry no live iterator (the oracle's
     * stream path skips the segment instead, which would make its frames disagree with its own
     * rendered result).
     *
     * <p>Java-side widening: the {@code ${var}} form is substituted by the same first pass
     * {@link #render} uses, so it also segments; the oracle splits {@code {{var}}} only.
     *
     * @param template template
     * @param fields fields
     * @return one piece per frame, in template order
     * @since 0.1.2
     */
    public static List<String> renderSegments(String template, Map<String, Object> fields) {
        List<String> pieces = new ArrayList<>();
        if (template == null) {
            return pieces;
        }
        String step1 = substitute(DOLLAR, template, fields, false);
        Matcher m = MUSTACHE.matcher(step1);
        int cursor = 0;
        while (m.find()) {
            if (m.start() > cursor) {
                pieces.add(step1.substring(cursor, m.start()));
            }
            addVariablePiece(pieces, m, fields);
            cursor = m.end();
        }
        if (cursor < step1.length()) {
            pieces.add(step1.substring(cursor));
        }
        return pieces;
    }

    /**
     * Resolve one {@code {{var}}} segment to its frame text(s).
     *
     * @param pieces output accumulator
     * @param m matcher positioned on the variable segment
     * @param fields fields
     */
    private static void addVariablePiece(List<String> pieces, Matcher m, Map<String, Object> fields) {
        Optional<Object> value = PathResolver.get(fields, m.group(1).trim());
        if (value.isEmpty()) {
            // M31 (PR#756): an unresolved (or null) variable keeps the oracle's rewritten
            // "$name" form — render_template rewrites {{}} → $ before safe_substitute, and the
            // join-equals-render invariant holds because render() emits the same form.
            pieces.add("$" + m.group(1));
            return;
        }
        Object resolved = value.get();
        if (resolved instanceof Iterator<?> chunks) {
            while (chunks.hasNext()) {
                pieces.add(streamPieceText(chunks.next()));
            }
            return;
        }
        pieces.add(renderValue(resolved));
    }

    /**
     * One live-stream chunk as display text — Python {@code Message._extract_stream_piece}
     * ({@code flow_message.py:242-260}), which maps {@code None} to the empty string rather than to
     * {@code str(None)}.
     *
     * @param chunk one frame read from the variable's iterator
     * @return display text
     */
    private static String streamPieceText(Object chunk) {
        return chunk == null ? "" : renderValue(chunk);
    }

    /**
     * Whether {@code template} references a {@link Iterator}/{@link Iterable} field via {@code {{key}}}.
     *
     * @param template template
     * @param vars field map
     * @return true when progressive chunk expand applies
     */
    public static boolean hasIteratorVar(String template, Map<String, Object> vars) {
        if (template == null || template.isBlank() || vars == null || vars.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            Object val = e.getValue();
            if ((val instanceof Iterator || val instanceof Iterable)
                    && !(val instanceof CharSequence)
                    && !(val instanceof Map)
                    && template.contains("{{" + e.getKey() + "}}")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Expand {@code {{var}}} segments in order; Iterator/Iterable vars yield one piece per element
     * (FlowEnd / Python {@code render_stream} semantics).
     *
     * @param template template
     * @param vars field map
     * @return ordered text pieces (may be empty)
     */
    public static List<String> expandTemplateChunks(String template, Map<String, Object> vars) {
        List<String> parts = new ArrayList<>();
        if (template == null || template.isEmpty()) {
            return parts;
        }
        Map<String, Object> fields = vars == null ? Map.of() : vars;
        String remaining = template;
        while (!remaining.isEmpty()) {
            int start = remaining.indexOf("{{");
            if (start < 0) {
                parts.add(remaining);
                break;
            }
            if (start > 0) {
                parts.add(remaining.substring(0, start));
            }
            int end = remaining.indexOf("}}", start);
            if (end < 0) {
                parts.add(remaining.substring(start));
                break;
            }
            String var = remaining.substring(start + 2, end).trim();
            Object val = fields.get(var);
            if (val instanceof Iterator<?> it) {
                while (it.hasNext()) {
                    Object next = it.next();
                    parts.add(next == null ? "" : String.valueOf(next));
                }
            } else if (val instanceof Iterable<?> iterable
                    && !(val instanceof CharSequence)
                    && !(val instanceof Map)) {
                for (Object o : iterable) {
                    parts.add(o == null ? "" : String.valueOf(o));
                }
            } else {
                parts.add(val == null ? "" : String.valueOf(val));
            }
            remaining = remaining.substring(end + 2);
        }
        return parts;
    }

    /**
     * Progressive pieces for stream/invoke: expand when iterator vars present, else one full render.
     *
     * <p>M31 note: in the iterator branch a missing variable yields an empty piece here while
     * {@link #render} keeps its placeholder literal, so the join-equals-render property only holds
     * when every referenced variable resolves; {@link #renderSegments} keeps the two consistent.
     *
     * @param template template
     * @param fields fields
     * @return ordered pieces whose join equals {@link #render}
     */
    public static List<String> renderStreamPieces(String template, Map<String, Object> fields) {
        Map<String, Object> vars = fields == null ? Map.of() : fields;
        if (hasIteratorVar(template, vars)) {
            return expandTemplateChunks(template, vars);
        }
        return List.of(render(template, vars));
    }

    /**
     * Substitute one placeholder family.
     *
     * @param pattern placeholder pattern ({@link #DOLLAR} or {@link #MUSTACHE})
     * @param template template text
     * @param fields fields
     * @param mustacheRewriteOnMiss true for the {@code {{var}}} family: a miss keeps the
     *     oracle's rewritten {@code $name} form ({@code render_template} replaces
     *     {@code {{}}→$} before {@code safe_substitute}); false for the {@code ${var}} family,
     *     which is already Python's braced form and survives untouched
     * @return template with resolved placeholders
     */
    private static String substitute(
            Pattern pattern, String template, Map<String, Object> fields, boolean mustacheRewriteOnMiss) {
        Matcher m = pattern.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Optional<Object> value = PathResolver.get(fields, m.group(1).trim());
            // safe_substitute (M31): an unresolved key — or a null value, which flow_card.py skips
            // the same way — keeps the placeholder (in the oracle's rewritten $name form for the
            // mustache family). H12: a live Iterator / Iterable stream value is drained and joined
            // instead of stringified as an object reference; other values normalize through
            // renderValue (dict display field, Python str).
            String replacement = value.isEmpty()
                    ? (mustacheRewriteOnMiss ? "$" + m.group(1) : m.group())
                    : stringifyValue(value.get());
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Normalize one resolved placeholder value to display text.
     *
     * @param value resolved value
     * @return display text
     */
    private static String renderValue(Object value) {
        return renderPython(extractStreamPiece(value));
    }

    /**
     * Python {@code Message._extract_stream_piece} — unwrap a dict to its preferred display field.
     *
     * <p>Order: {@code userFields.raw_output/answer/response/result/content}, then top-level
     * {@code answer/response/result/content/raw_output}, then the whole value.
     *
     * @param value resolved value
     * @return preferred field value, or the input unchanged when it is not a dict / has no known field
     */
    private static Object extractStreamPiece(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return value;
        }
        Object userFields = map.get(USER_FIELDS);
        if (userFields instanceof Map<?, ?> inner) {
            Optional<Object> nested = firstDisplayField(inner, USER_FIELD_KEYS);
            if (nested.isPresent()) {
                return nested.get();
            }
        }
        return firstDisplayField(map, DIRECT_KEYS).orElse(value);
    }

    private static Optional<Object> firstDisplayField(Map<?, ?> map, String[] keys) {
        for (String key : keys) {
            Object candidate = map.get(key);
            // Python skips None and async-iterable (live stream) values; Java's analogue of the
            // latter is a lazy Iterator, which must not be stringified mid-stream.
            if (candidate != null && !(candidate instanceof Iterator<?>)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code str()} formatting for one value (parity oracle: {@code safe_substitute} calls
     * {@code str(value)}).
     *
     * <p>Divergence from Java {@code String.valueOf}: {@code True}/{@code False} instead of
     * {@code true}/{@code false}, and dict/list literals use Python repr ({@code {'k': 1}},
     * {@code ['a', 'b']}).
     *
     * <p>Residual divergences from CPython: numeric values keep Java formatting, so Python's
     * exponent notation ({@code 1e+16}) is not reproduced; string repr escapes only
     * {@code \}, quotes and {@code \n\r\t}, so other non-printable characters ({@code \x07} and
     * friends) are emitted raw rather than escaped as CPython's {@code repr} would; and a Jackson
     * {@code JsonNode} is neither a {@code Map} nor a {@code List}, so it bypasses both
     * {@code _extract_stream_piece} extraction and Python repr (see the {@code List} narrowing
     * below).
     *
     * @param value value to format
     * @return Python-style text
     */
    public static String renderPython(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean bool) {
            return bool ? "True" : "False";
        }
        if (value instanceof Map<?, ?> map) {
            return pythonReprMap(map);
        }
        if (value instanceof List<?> list) {
            return pythonReprList(list);
        }
        // Narrowed from Iterable to List on purpose: Jackson ObjectNode/ArrayNode implement
        // Iterable, and element-wise rendering would silently degrade them to a bracketed list of
        // their element strings. Other collections (Set, Queue, JsonNode, domain types) keep their
        // Java toString, since Python has no carrier that maps onto them unambiguously.
        return String.valueOf(value);
    }

    private static String pythonReprMap(Map<?, ?> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(pythonRepr(entry.getKey())).append(": ").append(pythonRepr(entry.getValue()));
        }
        return sb.append('}').toString();
    }

    private static String pythonReprList(List<?> list) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Object item : list) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(pythonRepr(item));
        }
        return sb.append(']').toString();
    }

    /**
     * Python {@code repr()} of a container element: strings get quoted, everything else is
     * {@code str()}-formatted.
     *
     * @param value element value
     * @return repr text
     */
    private static String pythonRepr(Object value) {
        if (value instanceof String text) {
            return pythonReprString(text);
        }
        return renderPython(value);
    }

    /**
     * Python {@code repr()} of a string: single quotes unless that would need escaping and double
     * quotes would not.
     *
     * @param text text to quote
     * @return quoted literal
     */
    private static String pythonReprString(String text) {
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder sb = new StringBuilder(text.length() + 2).append(quote);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' || c == quote) {
                sb.append('\\');
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else {
                sb.append(c);
            }
        }
        return sb.append(quote).toString();
    }

    /**
     * Stringify a template value for the flat {@link #render} path. Iterator/Iterable stream
     * analogues are consumed and joined (H12); every other value normalizes through
     * {@link #renderValue} (M31: dict → {@code _extract_stream_piece} display field, Python
     * {@code str()} formatting).
     *
     * @param value field value
     * @return text for placeholder replacement
     */
    static String stringifyValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Iterator<?> it) {
            return joinIterator(it);
        }
        if (value instanceof Iterable<?> iterable
                && !(value instanceof CharSequence)
                && !(value instanceof Map)) {
            return joinIterator(iterable.iterator());
        }
        return renderValue(value);
    }

    private static String joinIterator(Iterator<?> it) {
        StringBuilder sb = new StringBuilder();
        while (it.hasNext()) {
            Object next = it.next();
            if (next != null) {
                sb.append(String.valueOf(next));
            }
        }
        return sb.toString();
    }
}
