/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowcard;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine;
import com.openjiuwen.studio.dsl.util.TemplateRenderer;

import java.time.format.DateTimeFormatter;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Python {@code FlowCard} — template render, struct output, card_outputs, stream/collect/transform.
 *
 * @since 2026-08-26
 */
public final class FlowCardEngine {
    /**
     * CARD_OUTPUTS_KEY.
     *
     * @since 0.1.0
     */
    public static final String CARD_OUTPUTS_KEY = "card_outputs";

    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";

    /**
     * NODE_TYPE.
     *
     * @since 0.1.0
     */
    public static final String NODE_TYPE = "card";

    /**
     * JIUWEN_CARD_TYPE.
     *
     * @since 0.1.0
     */
    public static final String JIUWEN_CARD_TYPE = "jiuwen.card";

    private static final ZoneId BJ_ZONE = ZoneId.of("Asia/Shanghai");

    private final String nodeId;
    private final FlowCardConfig config;

    /**
     * FlowCardEngine.
     *
     * @param nodeId nodeId
     * @param config config
     * @since 0.1.0
     */
    public FlowCardEngine(String nodeId, FlowCardConfig config) {
        this.nodeId = nodeId;
        this.config = config;
    }

    /**
     * Batch invoke — Python {@code FlowCard.invoke}.
     *
     * @param inputs inputs
     * @param session session
     * @return map with at least {@code result}
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, NodeSessionApi session) {
        try {
            Map<String, Object> uf = extractUserFields(inputs);
            String rendered = renderTemplate(uf);
            collectCardOutput(rendered, session);
            return Map.of("result", rendered);
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return Map.of("result", config.template());
        }
    }

    /**
     * Stream — Python {@code FlowCard.stream} (chunked + partial/message_end).
     *
     * @param inputs inputs
     * @param session session
     * @return frame iterator
     */
    public Iterator<Object> stream(Map<String, Object> inputs, NodeSessionApi session) {
        List<Object> frames = new ArrayList<>();
        try {
            Map<String, Object> uf = extractUserFields(inputs);
            if (TemplateRenderer.hasIteratorVar(config.template(), uf)) {
                emitIteratorStreamFrames(uf, frames, session);
            } else {
                emitCharChunkStreamFrames(uf, frames, session);
            }
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            frames.add(
                    Map.of(
                            "type",
                            NODE_TYPE,
                            "index",
                            0,
                            "payload",
                            Map.of("response", config.template())));
        }
        return frames.iterator();
    }

    /**
     * H12 / Python {@code render_stream}: one frame per template/iterator chunk.
     *
     * @param uf resolved userFields
     * @param frames mutable frame list to append
     * @param session node session (nullable)
     */
    private void emitIteratorStreamFrames(
            Map<String, Object> uf, List<Object> frames, NodeSessionApi session) {
        List<String> pieces = TemplateRenderer.expandTemplateChunks(config.template(), uf);
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < pieces.size(); i++) {
            String piece = pieces.get(i);
            joined.append(piece);
            frames.add(
                    Map.of(
                            "type",
                            NODE_TYPE,
                            "index",
                            i,
                            "payload",
                            Map.of("response", piece)));
            if (session != null) {
                writeStream(
                        session,
                        streamFrame(
                                StudioStreamFrames.PARTIAL_CONTENT,
                                i,
                                streamCustomData(piece, session)));
            }
        }
        String rendered = joined.toString();
        collectCardOutput(rendered, session);
        if (session != null) {
            Map<String, Object> custom = streamCustomData(rendered, session);
            writeStream(session, streamFrame(StudioStreamFrames.MESSAGE_NODE_END, pieces.size(), custom));
        }
    }

    /**
     * Legacy char-at-a-time chunking when no stream iterator vars (existing Card stream contract).
     *
     * @param uf resolved userFields
     * @param frames mutable frame list to append
     * @param session node session (nullable)
     */
    private void emitCharChunkStreamFrames(
            Map<String, Object> uf, List<Object> frames, NodeSessionApi session) {
        String rendered = renderTemplate(uf);
        String finalOutput = formatStructuredOutput(rendered, uf);

        for (int i = 0; i < finalOutput.length(); i++) {
            int idx = i;
            frames.add(
                    Map.of(
                            "type",
                            NODE_TYPE,
                            "index",
                            idx,
                            "payload",
                            Map.of("response", String.valueOf(finalOutput.charAt(i)))));
        }

        collectCardOutput(rendered, session);
        Map<String, Object> custom = streamCustomData(rendered, session);
        if (session != null) {
            writeStream(session, streamFrame(StudioStreamFrames.PARTIAL_CONTENT, 0, custom));
            writeStream(session, streamFrame(StudioStreamFrames.MESSAGE_NODE_END, 0, custom));
        }
    }

    /**
     * collect — Python {@code FlowCard.collect} ({@code preserve_generators=True}).
     *
     * @param inputs inputs
     * @param session session
     * @return invoke map
     * @since 0.1.0
     */
    public Map<String, Object> collect(Object inputs, NodeSessionApi session) {
        Map<String, Object> resolved = FlowStreamTransformEngine.resolveStreamInputs(inputs, true);
        return invoke(resolved, session);
    }

    /**
     * transform — Python {@code FlowCard.transform} ({@code preserve_generators=True}).
     *
     * @param inputs inputs
     * @param session session
     * @return stream iterator
     * @since 0.1.0
     */
    public Iterator<Object> transform(Object inputs, NodeSessionApi session) {
        Map<String, Object> resolved = FlowStreamTransformEngine.resolveStreamInputs(inputs, true);
        return stream(resolved, session);
    }

    /**
     * formatCardOutputRecord.
     *
     * @param output output
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> formatCardOutputRecord(String output) {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("node_type", NODE_TYPE);
        rec.put("output", output);
        rec.put(
                "time_stamp",
                ZonedDateTime.now(BJ_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        return rec;
    }

    /**
     * extractUserFields.
     *
     * @param inputs inputs
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> extractUserFields(Map<String, Object> inputs) {
        if (inputs == null) {
            return Map.of();
        }
        Object uf = inputs.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>(inputs);
    }

    String renderTemplate(Map<String, Object> variables) {
        Map<String, Object> vars = variables == null ? Map.of() : variables;
        try {
            return TemplateRenderer.render(config.template(), vars);
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return config.template();
        }
    }

    /**
     * formatStructuredOutput.
     *
     * @param originOutput originOutput
     * @param variables variables
     * @return result
     * @since 0.1.0
     */
    public String formatStructuredOutput(String originOutput, Map<String, Object> variables) {
        if (!config.enableStructMessage() || config.structOutputTemplate().isBlank()) {
        return originOutput;
    }
        try {
            Map<String, Object> all = new LinkedHashMap<>(variables == null ? Map.of() : variables);
            all.put("_NODE_OUTPUT", originOutput);
            return TemplateRenderer.render(config.structOutputTemplate(), all);
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return originOutput;
        }
    }

    void collectCardOutput(String output, NodeSessionApi session) {
        if (session == null) {
        return;
    }
        try {
            Object existing = session.getGlobalState(CARD_OUTPUTS_KEY);
            List<Object> list = new ArrayList<>();
            if (existing instanceof List<?> l) {
                list.addAll(l);
            }
            list.add(formatCardOutputRecord(output));
            session.updateGlobalState(Map.of(CARD_OUTPUTS_KEY, list));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock session
        }
    }

    private Map<String, Object> streamCustomData(String rendered, NodeSessionApi session) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answer", rendered);
        data.put("result", rendered);
        data.put("node_id", nodeId);
        data.put("node_name", config.name());
        data.put("node_type", JIUWEN_CARD_TYPE);
        data.put("should_interrupt", false);
        return data;
    }

    private static Map<String, Object> streamFrame(String type, int index, Map<String, Object> data) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", type);
        frame.put("index", index);
        frame.put("data", data);
        return frame;
    }

    @SuppressWarnings("unchecked")
    private static void writeStream(NodeSessionApi session, Map<?, ?> frame) {
        try {
            session.writeCustomStream((Map<String, Object>) frame);
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }
}
