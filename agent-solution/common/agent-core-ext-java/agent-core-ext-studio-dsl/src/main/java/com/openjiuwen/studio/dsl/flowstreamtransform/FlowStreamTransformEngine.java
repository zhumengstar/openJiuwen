/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowstreamtransform;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.util.DictStreamTransformConfig;
import com.openjiuwen.studio.dsl.util.DictStreamTransformer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Strict 1:1 of Python {@code flow_stream_transform.FlowStreamTransform}.
 *
 * <p>Async Python streams map to JVM {@link Iterable}/{@link Iterator}. {@link #collect} /
 * {@link #transform} call {@link #resolveStreamInputs} then invoke / yield frames like Python.
 *
 * @since 2026-08-26
 */
public final class FlowStreamTransformEngine {
    /**
     * * * Python USER_FIELDS.
     */
    public static final String USER_FIELDS = "userFields";

    /**
     * * * Python STREAM_TYPE_PARTIAL_CONTENT.
     */
    public static final String STREAM_TYPE_PARTIAL_CONTENT = "end node stream";

    /**
     * * * Python STREAM_TYPE_MESSAGE_END.
     */
    public static final String STREAM_TYPE_MESSAGE_END = "message_end";

    /**
     * * * Python CONFIG_ERROR.
     */
    public static final int CONFIG_ERROR = 101170;

    /**
     * * * Python INPUT_INVALID.
     */
    public static final int INPUT_INVALID = 101171;

    /**
     * * * Python TRANSFORMER_CONFIG_ERROR.
     */
    public static final int TRANSFORMER_CONFIG_ERROR = 101172;

    /**
     * * * Canonical IR type reported by every emitted stream frame — Python
     * {@code ir_converter.py:2442-2448} passes {@code node["type"]} into {@code WorkflowMetadata},
     * which is always {@code "jiuwen.streamTransform"} for this component.
     */
    public static final String IR_NODE_TYPE = "jiuwen.streamTransform";

    private static final ObjectMapper MAPPER =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final String nodeId;
    private final Map<String, Object> transformerConf;
    private final boolean parseJsonStrings;
    private final String sourceField;
    private final String outputField;
    private final boolean directAssignOutput;
    private final StreamMetadata metadata;

    /**
     * Build engine from node configs (Python {@code FlowStreamTransform.__init__}).
     *
     * @param nodeId node id
     * @param conf node configs
     */

    @SuppressWarnings("unchecked")
    public FlowStreamTransformEngine(String nodeId, Map<String, Object> conf) {
        this.nodeId = nodeId == null ? "" : nodeId;
        Map<String, Object> confMap = conf == null ? Map.of() : conf;

        Object transformerRaw = confMap.get("transformer");
        if (transformerRaw == null) {
            this.transformerConf = Map.of();
        } else if (transformerRaw instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            this.transformerConf = copy;
        } else {
            throw buildError(
                    nodeId,
                    CONFIG_ERROR,
                    "flow_stream_transform config error, reason: 'transformer' must be a dict");
        }

        Object parseFlag;
        if (confMap.containsKey("parse_json_strings")) {
            parseFlag = confMap.get("parse_json_strings");
        } else if (confMap.containsKey("parseJsonStrings")) {
            parseFlag = confMap.get("parseJsonStrings");
        } else {
            parseFlag = Boolean.TRUE;
        }
        this.parseJsonStrings =
                parseFlag instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(parseFlag));

        String src = "_input";
        String out = "";
        boolean direct = true;
        Object ufCfg = confMap.get("userFields");
        if (ufCfg instanceof Map<?, ?> ufMap) {
            Object inputs = ufMap.get("inputs");
            if (inputs instanceof List<?> list && list.size() == 1) {
                Object first = list.get(0);
                if (first instanceof Map<?, ?> firstMap && firstMap.containsKey("id")) {
                    src = String.valueOf(firstMap.get("id"));
                }
            }
            Object outputs = ufMap.get("outputs");
            if (outputs instanceof List<?> list && list.size() == 1) {
                Object first = list.get(0);
                if (first instanceof Map<?, ?> firstMap && firstMap.containsKey("id")) {
                    out = String.valueOf(firstMap.get("id"));
                    direct = false;
                }
            }
        }
        this.sourceField = src;
        this.outputField = out;
        this.directAssignOutput = direct;
        this.metadata = StreamMetadata.fromConfigs(nodeId, conf);
    }

    /**
     * sourceField.
     *
     * @return result
     * @since 0.1.0
     */
    public String sourceField() {
        return sourceField;
    }

    /**
     * outputField.
     *
     * @return result
     * @since 0.1.0
     */
    public String outputField() {
        return outputField;
    }

    /**
     * directAssignOutput.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean directAssignOutput() {
        return directAssignOutput;
    }

    /**
     * parseJsonStrings.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean parseJsonStrings() {
        return parseJsonStrings;
    }
    public Map<String, Object> transformerConf() {
        return transformerConf;
    }

    /**
     * metadata.
     *
     * @return result
     * @since 0.1.0
     */
    public StreamMetadata metadata() {
        return metadata;
    }

    /**
     * Python {@code invoke}.
     *
     * @param inputs inputs
     * @param session session
     * @param context context (unused; parity signature)
     * @return result map with userFields
     */
    public Map<String, Object> invoke(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> uf = userFieldsOf(inputs);
        Object originStream = uf.get(sourceField);

        if (originStream == null) {
            return buildResult(null);
        }
        if (!isIterableStream(originStream)) {
            throw buildError(
                    nodeId,
                    INPUT_INVALID,
                    "flow_stream_transform input invalid, reason: '"
                            + sourceField
                            + "' must be an async iterable");
        }

        DictStreamTransformConfig cfg = parseTransformerConfig();
        List<Map<String, Object>> dictFrames = iterDictFrames(toIterator(originStream));
        List<Map<String, Object>> outFrames = new DictStreamTransformer(cfg).transform(dictFrames);
        Map<String, Object> last = handleStreaming(outFrames, session);
        return buildResult(last);
    }

    /**
     * Python {@code collect} — resolve stream inputs then {@link #invoke}.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return invoke result
     */
    public Map<String, Object> collect(Object inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> resolved = resolveStreamInputs(inputs);
        return invoke(resolved, session, context);
    }

    /**
     * Python {@code transform} — resolve, then yield OutputSchema frames (no session write).
     *
     * @param inputs inputs
     * @param session session (unused for writes; parity signature)
     * @param context context
     * @return OutputSchema iterator
     */
    public Iterator<Object> transform(Object inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> resolved = resolveStreamInputs(inputs);
        Map<String, Object> uf = userFieldsOf(resolved);
        Object originStream = uf.get(sourceField);
        if (originStream == null) {
            return Collections.emptyIterator();
        }
        if (!isIterableStream(originStream)) {
            throw buildError(
                    nodeId,
                    INPUT_INVALID,
                    "flow_stream_transform input invalid, reason: '"
                            + sourceField
                            + "' must be an async iterable");
        }

        DictStreamTransformConfig cfg = parseTransformerConfig();
        List<Map<String, Object>> dictFrames = iterDictFrames(toIterator(originStream));
        List<Map<String, Object>> outFrames = new DictStreamTransformer(cfg).transform(dictFrames);

        List<Object> schemas = new ArrayList<>();
        int idx = 0;
        Map<String, Object> prev = null;
        for (Map<String, Object> frame : outFrames) {
            if (prev != null) {
                schemas.add(new OutputSchema(
                        STREAM_TYPE_PARTIAL_CONTENT, idx, getDataOfStreamingWithMetadata(prev, metadata, null)));
                idx++;
            }
            prev = frame;
        }
        if (prev != null) {
            schemas.add(new OutputSchema(
                    STREAM_TYPE_MESSAGE_END, idx, getDataOfStreamingWithMetadata(prev, metadata, null)));
        }
        return schemas.iterator();
    }

    /**
     * Python {@code _resolve_stream_inputs}.
     *
     * <p>Top-level Iterable values (AsyncGenerator analogue) are joined to a string; nested streams
     * under {@code userFields} are left intact for invoke/transform.
     *
     * @param inputs raw inputs
     * @return resolved map
     */

    @SuppressWarnings("unchecked")
    public static Map<String, Object> resolveStreamInputs(Object inputs) {
        return resolveStreamInputs(inputs, false);
    }

    /**
     * Resolve stream inputs. When {@code preserveGenerators} is true (Python Message/Card
     * {@code preserve_generators=True}), Iterator/Iterable values are kept for
     * {@code render_stream}-style progressive emission.
     *
     * @param inputs inputs
     * @param preserveGenerators keep stream analogues instead of joining
     * @return resolved map
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> resolveStreamInputs(Object inputs, boolean preserveGenerators) {
        if (inputs == null) {
            return new LinkedHashMap<>();
        }
        if (!(inputs instanceof Map<?, ?>)) {
            if (isIterableStream(inputs)) {
                return resolveIterableNonMap(inputs);
            }
            return new LinkedHashMap<>();
        }

        Map<String, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) inputs).entrySet()) {
            String key = String.valueOf(e.getKey());
            Object value = e.getValue();
            if (isAsyncGeneratorAnalogue(value)) {
                resolved.put(key, preserveGenerators ? value : joinAsyncChunks(value));
            } else {
                resolved.put(key, value);
            }
        }
        return resolved;
    }

    private static Map<String, Object> resolveIterableNonMap(Object inputs) {
        List<Map<String, Object>> collected = new ArrayList<>();
        Iterator<?> it = toIterator(inputs);
        while (it.hasNext()) {
            Object chunk = it.next();
            if (chunk instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                collected.add(copy);
            }
        }
        if (collected.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return collected.get(collected.size() - 1);
    }

    private static String joinAsyncChunks(Object value) {
        StringBuilder chunks = new StringBuilder();
        Iterator<?> it = toIterator(value);
        while (it.hasNext()) {
            Object frame = it.next();
            if (frame instanceof String s) {
                chunks.append(s);
            } else if (frame instanceof Map<?, ?> fm) {
                Object resp = fm.containsKey("response") ? fm.get("response") : fm.get("answer");
                if (resp != null && !String.valueOf(resp).isEmpty()) {
                    chunks.append(String.valueOf(resp));
                }
            } else if (frame != null) {
                chunks.append(String.valueOf(frame));
            } else {
                String.valueOf(Boolean.FALSE);
            }
        }
        return chunks.toString();
    }

    /**
     * Python {@code get_data_of_streaming_with_metadata}.
     *
     * @param answer answer
     * @param metadata metadata
     * @param outputs optional user-field outputs
     * @return payload
     */
    public static Map<String, Object> getDataOfStreamingWithMetadata(
            Object answer, StreamMetadata metadata, Map<String, Object> outputs) {
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("answer", answer);
        base.put("node_id", metadata.nodeId());
        base.put("node_name", metadata.nodeName());
        base.put("node_type", metadata.nodeType());
        base.put("should_interrupt", metadata.shouldInterrupt());
        if (outputs != null && !outputs.isEmpty()) {
            base.put("outputs", Map.of(USER_FIELDS, outputs));
        }
        return base;
    }

    /**
     * Build NodeExecutionException mirroring Python FlowStreamTransform errors.
     *
     * @param nodeId nodeId
     * @param errorCode python error code
     * @param message message
     * @return exception
     */
    public static NodeExecutionException buildError(String nodeId, int errorCode, String message) {
        NodeCauseCode cause =
                errorCode == INPUT_INVALID ? NodeCauseCode.NODE_INVOKE_FAILED : NodeCauseCode.NODE_CONFIG_INVALID;
        return new NodeExecutionException(
                nodeId,
                IR_NODE_TYPE,
                cause,
                message + " [pythonErrorCode=" + errorCode + "]",
                errorCode);
    }

    private DictStreamTransformConfig parseTransformerConfig() {
        try {
            return DictStreamTransformConfig.fromDict(transformerConf);
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            throw buildError(
                    nodeId,
                    TRANSFORMER_CONFIG_ERROR,
                    "flow_stream_transform transformer config error, reason: " + e.getMessage());
        }
    }

    private Map<String, Object> buildResult(Map<String, Object> value) {
        Map<String, Object> wrap = new LinkedHashMap<>();
        if (directAssignOutput) {
            wrap.put(USER_FIELDS, value);
        } else {
            Map<String, Object> nested = new LinkedHashMap<>();
            nested.put(outputField, value);
            wrap.put(USER_FIELDS, nested);
        }
        return wrap;
    }

    private Map<String, Object> handleStreaming(List<Map<String, Object>> outStream, NodeSessionApi session) {
        int idx = 0;
        Map<String, Object> prev = null;
        for (Map<String, Object> frame : outStream) {
            if (prev != null) {
                writeFrame(session, STREAM_TYPE_PARTIAL_CONTENT, idx, prev);
                idx++;
            }
            prev = frame;
        }
        if (prev != null) {
            writeFrame(session, STREAM_TYPE_MESSAGE_END, idx, prev);
        }
        return prev;
    }

    private void writeFrame(NodeSessionApi session, String type, int index, Map<String, Object> answer) {
        if (session == null) {
        return;
    }
        OutputSchema schema =
                new OutputSchema(type, index, getDataOfStreamingWithMetadata(answer, metadata, null));
        try {
            session.writeStream(schema);
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock session without stream writer
        }
    }

    List<Map<String, Object>> iterDictFrames(Iterator<?> origin) {
        List<Map<String, Object>> frames = new ArrayList<>();
        while (origin.hasNext()) {
            Object item = origin.next();
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> asMap = new LinkedHashMap<>();
                map.forEach((k, v) -> asMap.put(String.valueOf(k), v));
                frames.add(asMap);
                continue;
            }

            Object dataAttr = tryGetDataAttribute(item).orElse(null);
            if (dataAttr instanceof Map<?, ?> dataMap) {
                Object ans = dataMap.get("answer");
                if (ans instanceof Map<?, ?> ansMap) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    ansMap.forEach((k, v) -> out.put(String.valueOf(k), v));
                    frames.add(out);
                    continue;
                }
                if (ans instanceof String || ans instanceof byte[]) {
                    item = ans;
                }
            }

            if (!parseJsonStrings) {
                continue;
            }

            if (item instanceof byte[] bytes) {
                item = new String(bytes, StandardCharsets.UTF_8);
            }

            if (item instanceof String str) {
                String s = str.strip();
                if (s.startsWith("data:")) {
                    s = s.substring(5).strip();
                }
                // Python: literal_eval failure / non-dict result → continue (no frame emitted)
                parseLiteralOrJson(s).ifPresent(frames::add);
            }
        }
        return frames;
    }

    /**
     * * JSON first, then Python {@code ast.literal_eval} compatible literal.
     *
     * <p>Python parity ({@code flow_stream_transform._iter_dict_frames}): when {@code literal_eval}
     * raises, or yields something that is not a dict, the frame is dropped. Callers must therefore
     * skip an empty result instead of emitting a frame.
     *
     * @param s frame text (already stripped of any {@code data:} prefix)
     * @return parsed dict, or {@link Optional#empty()} when the text is not a parsable dict
     * @since 0.1.0
     */
    static Optional<Map<String, Object>> parseLiteralOrJson(String s) {
        if (s == null || s.isBlank()) {
            return Optional.empty();
        }
        Optional<Map<String, Object>> json =
                readJsonValue(s).flatMap(FlowStreamTransformEngine::asStringKeyMap);
        if (json.isPresent()) {
            return json;
        }
        return tryPythonLiteralMap(s);
    }

    /**
     * * Python literal dict ({@code {'a': "x"}}, {@code True}/{@code False}/{@code None}) or JSON.
     *
     * @param s s
     * @return dict, empty when the text is not a dict literal
     * @since 0.1.0
     */
    private static Optional<Map<String, Object>> tryPythonLiteralMap(String s) {
        if (s == null || s.isBlank() || !s.strip().startsWith("{")) {
            return Optional.empty();
        }
        return readJsonValue(pythonLiteralToJson(s)).flatMap(FlowStreamTransformEngine::asStringKeyMap);
    }

    /**
     * * Read text as JSON.
     *
     * @param s json text
     * @return parsed value, or {@link Optional#empty()} when the text is not valid JSON
     * @since 0.1.0
     */
    private static Optional<Object> readJsonValue(String s) {
        try {
            return Optional.ofNullable(MAPPER.readValue(s, Object.class));
        } catch (JsonProcessingException ignored) {
            return Optional.empty();
        }
    }

    /**
     * * Copy a parsed value into a map with string keys.
     *
     * @param value parsed value
     * @return dict, or {@link Optional#empty()} when the value is not a map (Python: not a dict →
     *     skipped)
     * @since 0.1.0
     */
    private static Optional<Map<String, Object>> asStringKeyMap(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            return Optional.empty();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return Optional.of(out);
    }

    /**
     * * Rewrite a Python literal into JSON: string quotes are normalised (mixed quoting included) and
     * bare {@code True}/{@code False}/{@code None} become {@code true}/{@code false}/{@code null}.
     *
     * <p>Like {@code ast.literal_eval}, quotes and identifiers inside string literals are kept as-is.
     *
     * @param s python literal text
     * @return JSON text (invalid JSON when the literal uses Python-only syntax)
     * @since 0.1.0
     */
    private static String pythonLiteralToJson(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\'' || c == '"') {
                i = appendJsonString(s, i, out);
                continue;
            }
            if (Character.isLetter(c)) {
                int start = i;
                while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
                    i++;
                }
                switch (s.substring(start, i)) {
                    case "True" -> out.append("true");
                    case "False" -> out.append("false");
                    case "None" -> out.append("null");
                    default -> out.append(s, start, i);
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /**
     * * Copy the string literal starting at {@code start} (its quote character) into {@code out} as a
     * JSON string.
     *
     * @param s source text
     * @param start index of the opening quote
     * @param out JSON output buffer
     * @return index just past the closing quote (or the end of the text when unterminated)
     * @since 0.1.0
     */
    private static int appendJsonString(String s, int start, StringBuilder out) {
        char quote = s.charAt(start);
        out.append('"');
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char escaped = s.charAt(i + 1);
                if (escaped == '\'') {
                    out.append('\'');
                } else if (escaped == '"') {
                    out.append("\\\"");
                } else {
                    out.append(c).append(escaped);
                }
                i += 2;
                continue;
            }
            if (c == quote) {
                out.append('"');
                return i + 1;
            }
            if (c == '"') {
                out.append("\\\"");
            } else {
                out.append(c);
            }
            i++;
        }
        out.append('"');
        return i;
    }

    private static Optional<Object> tryGetDataAttribute(Object item) {
        if (item == null) {
            return Optional.empty();
        }
        try {
            var m = item.getClass().getMethod("getData");
            return Optional.ofNullable(m.invoke(item));
        } catch (ReflectiveOperationException ignored) {
            try {
                var f = item.getClass().getField("data");
                return Optional.ofNullable(f.get(item));
            } catch (ReflectiveOperationException ignored2) {
                return Optional.empty();
            }
        }
    }

    private static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
        if (inputs == null) {
            return new LinkedHashMap<>();
        }
        Object uf = inputs.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>(inputs);
    }

    /**
     * * Top-level AsyncGenerator analogue: Iterable/Iterator/array that is not CharSequence and not Map.
     *
     * @param value value
     * @return result
     * @since 0.1.0
     */
    private static boolean isAsyncGeneratorAnalogue(Object value) {
        if (value == null || value instanceof Map<?, ?> || value instanceof CharSequence) {
        return false;
    }
        return isIterableStream(value);
    }

    static boolean isIterableStream(Object originStream) {
        if (originStream instanceof Iterator<?>
                || originStream instanceof Iterable<?>
                || (originStream != null && originStream.getClass().isArray())) {
            return !(originStream instanceof CharSequence);
        }
        return false;
    }

    static Iterator<?> toIterator(Object originStream) {
        if (originStream instanceof Iterator<?> it) {
            return it;
        }
        if (originStream != null && originStream.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(originStream);
            List<Object> list = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                list.add(java.lang.reflect.Array.get(originStream, i));
            }
            return list.iterator();
        }
        if (originStream instanceof Iterable<?> it) {
            return it.iterator();
        }
        throw new IllegalArgumentException("not iterable");
    }

    /**
     * Node stream metadata (Python {@code WorkflowMetadata}).
     *
     * @param nodeId nodeId
     * @param nodeType nodeType
     * @param nodeName nodeName
     * @param shouldInterrupt shouldInterrupt
     */
    public record StreamMetadata(String nodeId, String nodeType, String nodeName, boolean shouldInterrupt) {

        /**
         * fromConfigs.
         *
         * @param nodeId node id
         * @param configs node configs
         * @return metadata
         */

        @SuppressWarnings("unchecked")
        public static StreamMetadata fromConfigs(String nodeId, Map<String, Object> configs) {
            Map<String, Object> cfg = configs == null ? Map.of() : configs;
            Object metaObj = cfg.get("metadata");
            Map<String, Object> meta = Map.of();
            if (metaObj instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                meta = copy;
            }
            String nodeIdVal = firstNonBlank(meta.get("node_id"), cfg.get("node_id"), nodeId);
            String nodeType = firstNonBlank(
                    meta.get("node_type"),
                    cfg.get("node_type"),
                    cfg.get("nodeType"),
                    IR_NODE_TYPE);
            String nodeName = firstNonBlank(
                    meta.get("node_name"),
                    cfg.get("node_name"),
                    cfg.get("nodeName"),
                    cfg.get("name"),
                    nodeId);
            boolean shouldInterrupt = bool(
                    meta.getOrDefault(
                            "should_interrupt",
                            cfg.getOrDefault("should_interrupt", cfg.get("shouldInterrupt"))),
                    false);
            return new StreamMetadata(nodeIdVal, nodeType, nodeName, shouldInterrupt);
        }

        private static String firstNonBlank(Object... vals) {
            for (Object v : vals) {
                if (v != null && !String.valueOf(v).isBlank()) {
                    return String.valueOf(v);
                }
            }
            return "";
        }

        private static boolean bool(Object v, boolean def) {
            if (v == null) {
                return def;
            }
            if (v instanceof Boolean b) {
                return b;
            }
            return Boolean.parseBoolean(String.valueOf(v));
        }
    }
}
