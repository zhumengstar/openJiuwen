/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.flowend.FlowEndEngine;
import com.openjiuwen.studio.dsl.flowend.FlowEndGeneratorSupport;
import com.openjiuwen.studio.dsl.flowend.FlowEndMixCoordinator;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Public end node — strict 1:1 with Python end.py.
 *
 * @since 0.1.1
 */
public final class FlowEndNode extends AbstractStudioNode
        implements com.openjiuwen.core.graph.Vertex.MixConfigurable {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.end";

    private final Map<String, Object> configs;
    private volatile Map<String, Object> streamOutput;
    private volatile boolean pendingMix;
    private volatile Boolean pendingExpectMix;

    /**
     * Construct an end node from IR configs.
     *
     * @param nodeId node id
     * @param configs IR configs (nullable)
     */
    public FlowEndNode(String nodeId, Map<String, Object> configs) {
        super(nodeId, IR_TYPE);
        this.configs = copyConfigs(configs);
        applyExceptionProcess(this.configs);
        bindAssembledConfigs(this.configs);
    }

    /**
     * Shallow-copy IR configs into an unmodifiable map.
     *
     * @param configs IR configs (nullable)
     * @return unmodifiable copy
     */
    private static Map<String, Object> copyConfigs(Map<String, Object> configs) {
        if (configs == null || configs.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(configs));
    }

    @Override
    protected Map<String, Object> executableConfigSource() {
        return configs;
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowEndNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowEndNode(nodeId, configs);
    }

    /**
     * setMix.
     *
     * @since 0.1.0
     */

    @Override
    public void setMix() {
        pendingMix = true;
    }

    /**
     * setExpectMix.
     *
     * @param expect expect
     * @since 0.1.0
     */
    public void setExpectMix(boolean expect) {
        pendingExpectMix = expect;
    }

    /**
     * isMix.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean isMix() {
        return pendingMix;
    }
    private FlowEndMixCoordinator mixOf(NodeSessionApi session) {
        FlowEndMixCoordinator mix = FlowEndEngine.mixCoordinator(session, nodeId);
        if (pendingMix) {
            mix.setMix();
            pendingMix = false;
        }
        if (pendingExpectMix != null) {
            mix.setExpectMix(pendingExpectMix);
            pendingExpectMix = null;
        }
        return mix;
    }

    /**
     * Cached end-node stream result.
     *
     * @return stream output map, or {@code null} when unset
     * @since 0.1.0
     */
    public Map<String, Object> getStreamOutput() {
        return streamOutput;
    }

    /**
     * doInvoke.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        if (FlowEndEngine.alreadyInvoked(session, nodeId)) {
            return NodePayload.ofFields(Map.of());
        }
        FlowEndEngine.markInvoked(session, nodeId);

        Prepared prepared = prepareBatchInputs(inputs);
        FlowEndMixCoordinator.MixResult mixResult =
                mixOf(session).coordinate("batch", prepared.fields, prepared.outputs);
        if (!mixResult.isRenderer()) {
            return NodePayload.ofFields(Map.of());
        }
        Map<String, Object> fields = drainGeneratorsForBatch(mixResult.inputs());
        Map<String, Object> outputs = FlowEndEngine.mapEndPrefixed(fields);
        FlowEndEngine.stripEndPrefixed(fields);
        outputs.putAll(mixResult.outputs());

        NodePayload payload = renderAndEmit(fields, outputs, session, true);
        mixOf(session).markRenderComplete();
        return payload;
    }

    /**
     * stream.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        if (FlowEndEngine.alreadyStreamed(session, nodeId)) {
            return List.of().iterator();
        }
        FlowEndEngine.markStreamed(session, nodeId);
        Prepared prepared = prepareBatchInputs(asMap(inputs));
        FlowEndMixCoordinator.MixResult mixResult =
                mixOf(session).coordinate("batch", prepared.fields, prepared.outputs);
        if (!mixResult.isRenderer()) {
            return List.of().iterator();
        }
        Map<String, Object> fields = drainGeneratorsForBatch(mixResult.inputs());
        Map<String, Object> outputs = FlowEndEngine.mapEndPrefixed(fields);
        FlowEndEngine.stripEndPrefixed(fields);
        outputs.putAll(mixResult.outputs());

        List<Object> frames = buildStreamFrames(fields, outputs, session);
        for (Object f : frames) {
            writeFrame(session, f);
        }
        // A2A message/send → WorkflowAgent.normalizeInvokeOutput only treats
        // workflow_final / answer / … as terminal. Studio frames are custom /
        // end-node-stream; without an explicit final frame the agent packages
        // WorkflowOutput{result=null}. Mirror Workflow.stream()'s workflow_final.
        publishStreamTerminal(session, frames.size());
        mixOf(session).markRenderComplete();
        return frames.iterator();
    }

    /**
     * Emit a {@code workflow_final} frame so A2A message/send
     * ({@code WorkflowAgent.normalizeInvokeOutput}) can package the answer.
     *
     * @param session node session
     * @param index stream index for the final frame
     */
    private void publishStreamTerminal(NodeSessionApi session, int index) {
        Map<String, Object> terminal = streamOutput;
        if (session == null || terminal == null || terminal.isEmpty()) {
            return;
        }
        session.writeStream(new OutputSchema("workflow_final", index, new LinkedHashMap<>(terminal)));
    }

    /**
     * collect.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */

    @Override
    public Object collect(Object inputs, NodeSessionApi session, ModelContext context) {
    return collectOpt(inputs, session, context).orElse(null);
    }

    /**
     * collectOpt.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Optional<Object> collectOpt(Object inputs, NodeSessionApi session, ModelContext context) {
        if (FlowEndEngine.alreadyCollected(session, nodeId)) {
            return Optional.empty();
        }
        FlowEndEngine.markCollected(session, nodeId);
        Map<String, Object> finalInputs = collectChunks(inputs);
        Prepared prepared = prepareFromFields(finalInputs);
        FlowEndMixCoordinator.MixResult mixResult =
                mixOf(session).coordinate("stream", prepared.fields, prepared.outputs);
        if (!mixResult.isRenderer()) {
            return Optional.empty();
        }
        Map<String, Object> fields = drainGeneratorsForBatch(mixResult.inputs());
        Map<String, Object> outputs = FlowEndEngine.mapEndPrefixed(fields);
        FlowEndEngine.stripEndPrefixed(fields);
        outputs.putAll(mixResult.outputs());

        NodePayload payload = renderAndEmit(fields, outputs, session, true);
        mixOf(session).markRenderComplete();
        return Optional.ofNullable(payload.toInvokeMap());
    }

    /**
     * transform.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */

    @Override
    public Iterator<Object> transform(Object inputs, NodeSessionApi session, ModelContext context) {
        if (FlowEndEngine.alreadyTransformed(session, nodeId)) {
            return List.of().iterator();
        }
        FlowEndEngine.markTransformed(session, nodeId);
        streamOutput = null;
        Map<String, Object> in = asMap(inputs);
        Map<String, Object> fields = new LinkedHashMap<>(userFieldsOf(in));
        // finish-mode metadata: drop last agg frame when messages_type=finish
        Object meta = fields.remove("__stream_metadata__");
        int metaCount = 0;
        if (meta instanceof Iterator<?> mit) {
            Object last = null;
            while (mit.hasNext()) {
                last = mit.next();
                metaCount++;
            }
            meta = last;
        }
        boolean finish =
                meta instanceof Map<?, ?> mm && "finish".equals(String.valueOf(mm.get("messages_type")));
        if (finish) {
            for (Map.Entry<String, Object> e : List.copyOf(fields.entrySet())) {
                if (e.getValue() instanceof Iterator<?> it) {
                    fields.put(e.getKey(), skipLastIfAgg(it, metaCount));
                }
            }
        }

        FlowEndEngine.applyTypeConversion(fields, FlowEndEngine.inputDefsFromConfigs(configs));
        // Keep live Iterators for template vars; only share aliases
        Map<String, String> outToIn = FlowEndGeneratorSupport.buildOutputToInput(fields);
        for (Map.Entry<String, String> e : outToIn.entrySet()) {
            Object src = fields.get(e.getValue());
            if (!(src instanceof Iterator || src instanceof Iterable)) {
                fields.put(e.getKey(), src);
            }
        }
        Map<String, Object> outputs = FlowEndEngine.mapEndPrefixed(fields);
        // For mix, stream path coordinates with batch
        FlowEndMixCoordinator.MixResult mixResult = mixOf(session).coordinate("stream", fields, outputs);
        if (!mixResult.isRenderer()) {
            return List.of().iterator();
        }
        fields = new LinkedHashMap<>(mixResult.inputs());
        outputs = new LinkedHashMap<>(mixResult.outputs());
        outputs.putAll(FlowEndEngine.mapEndPrefixed(fields));

        List<Object> frames = buildTransformFrames(fields, outputs, session);
        publishStreamTerminal(session, frames.size());
        mixOf(session).markRenderComplete();
        return frames.iterator();
    }

    private Prepared prepareBatchInputs(Map<String, Object> inputs) {
        Map<String, Object> fields = new LinkedHashMap<>(userFieldsOf(inputs));
        return prepareFromFields(fields);
    }

    private Prepared prepareFromFields(Map<String, Object> fieldsIn) {
        Map<String, Object> fields = new LinkedHashMap<>(fieldsIn == null ? Map.of() : fieldsIn);
        Map<String, String> outToIn = FlowEndGeneratorSupport.buildOutputToInput(fields);
        // Python: type convert before process_generator_values_of_output
        FlowEndEngine.applyTypeConversion(fields, FlowEndEngine.inputDefsFromConfigs(configs));
        fields = FlowEndGeneratorSupport.processGeneratorValues(fields, outToIn, null);
        Map<String, Object> outputs = FlowEndEngine.mapEndPrefixed(fields);
        FlowEndEngine.stripEndPrefixed(fields);
        return new Prepared(fields, outputs);
    }

    private static Map<String, Object> drainGeneratorsForBatch(Map<String, Object> inputs) {
        return FlowEndGeneratorSupport.processGeneratorValues(
                new LinkedHashMap<>(inputs == null ? Map.of() : inputs),
                FlowEndGeneratorSupport.buildOutputToInput(inputs),
                null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> collectChunks(Object inputs) {
        if (inputs instanceof Iterator<?> it) {
            List<Object> chunks = new ArrayList<>();
            while (it.hasNext()) {
                chunks.add(it.next());
            }
            if (chunks.isEmpty()) {
                return Map.of();
            }
            Object last = chunks.get(chunks.size() - 1);
            if (last instanceof Map<?, ?>) {
                return userFieldsOf(asMap(last));
            }
            return Map.of("value", last);
        }
        if (inputs instanceof Iterable<?> iterable) {
            return collectChunks(iterable.iterator());
        }
        Map<String, Object> m = asMap(inputs);
        return userFieldsOf(m);
    }

    private NodePayload renderAndEmit(
            Map<String, Object> fields, Map<String, Object> outputs, NodeSessionApi session, boolean emit) {
        Map<String, Object> renderVars = new LinkedHashMap<>(fields);
        renderVars.putAll(outputs);
        String answer = renderAnswer(fields, outputs, renderVars);
        String structAnswer = renderStructMessage(renderVars, answer);
        String originAnswer = answer;

        String think = thinkOf(fields, outputs);
        boolean endInterrupt = endInterrupt();
        String outputMode =
                stringOrNull(configs.getOrDefault("outputMode", configs.get("output_mode")));
        String nodeName = String.valueOf(configs.getOrDefault("name", nodeId));
        String query = FlowEndEngine.queryOf(session);

        // Python: user_fields = {**inputs, **outputs, **{"query": query}}
        // Studio host: __terminal__ / should_interrupt via buildUserFields; mirror keys putIfAbsent (H11).
        Map<String, Object> userOut = FlowEndEngine.buildUserFields(fields, outputs, query, endInterrupt);
        String finalAnswer = structAnswer.isBlank() ? answer : structAnswer;
        mirrorHostAnswerKeys(userOut, finalAnswer, answer, structAnswer, originAnswer);
        Map<String, Object> withThink = buildEndMetadata(finalAnswer, think, userOut, outputMode, originAnswer);
        Map<String, Object> withoutThink = buildEndMetadata(finalAnswer, "", userOut, outputMode, originAnswer);
        if (emit) {
            FlowEndEngine.emitEndFrames(session, withThink, withoutThink);
        }
        streamOutput = new LinkedHashMap<>();
        streamOutput.put("answer", finalAnswer);
        streamOutput.put("node_id", nodeId);
        streamOutput.put("node_type", "jiuwen.end");
        if (!structAnswer.isBlank()) {
            streamOutput.put("origin_answer", originAnswer);
        }
        if (outputMode != null && !outputMode.isBlank()) {
            streamOutput.put("output_mode", outputMode);
        }
        streamOutput.put("user_fields", userOut);
        // Python invoke returns get_output_data_with_metadata(...) flat map (not wrapped-only userFields)
        return NodePayload.ofFields(withThink);
    }

    /**
     * Resolve End answer: prefer responseTemplate/template/response aliases; on miss fall back to
     * answer|result|response fields (Studio wider than oracle min_length=1).
     *
     * @param fields input user fields
     * @param outputs node outputs
     * @param renderVars merged template vars
     * @return rendered or field answer text
     */
    private String renderAnswer(
            Map<String, Object> fields, Map<String, Object> outputs, Map<String, Object> renderVars) {
        String template =
                firstNonBlank(
                        java.util.Arrays.asList(
                                configs.get("responseTemplate"),
                                configs.get("template"),
                                configs.get("response")));
        if (template != null && !template.isBlank()) {
            return FlowEndEngine.renderTemplate(template, renderVars);
        }
        Map<String, Object> safeFields = fields == null ? Map.of() : fields;
        Map<String, Object> safeOutputs = outputs == null ? Map.of() : outputs;
        Object a =
                safeOutputs.getOrDefault(
                        "answer",
                        safeFields.getOrDefault(
                                "answer",
                                safeFields.getOrDefault("result", safeFields.get("response"))));
        if (a == null) {
            a = safeOutputs.values().stream().findFirst().orElse("");
        }
        return a == null ? "" : String.valueOf(a);
    }

    private String endTemplateOf() {
        return firstNonBlank(
                java.util.Arrays.asList(
                        configs.get("responseTemplate"),
                        configs.get("template"),
                        configs.get("response")));
    }

    private String renderStructMessage(Map<String, Object> renderVars, String answer) {
        boolean struct =
                Boolean.TRUE.equals(configs.get("isStructMessage"))
                        || Boolean.TRUE.equals(configs.get("enable_struct_message"));
        Object structTpl = configs.get("struct_output_template");
        if (struct && structTpl != null && !String.valueOf(structTpl).isBlank()) {
            String template = String.valueOf(structTpl);
            Map<String, Object> vars = new LinkedHashMap<>(renderVars);
            // H10 / oracle end.py stream: missing template vars filled with response_value.
            fillMissingStructTemplateVars(template, vars, answer);
            vars.put("_NODE_OUTPUT", answer);
            return FlowEndEngine.renderTemplate(template, vars);
        }
        return "";
    }

    /**
     * Python {@code end.py} inputs_for_struct fill — template {@code {{var}}} absent/null → response.
     *
     * @param template struct_output_template
     * @param vars mutable render variables
     * @param responseValue final response text
     */
    private static void fillMissingStructTemplateVars(
            String template, Map<String, Object> vars, String responseValue) {
        if (template == null || template.isEmpty() || vars == null) {
            return;
        }
        java.util.regex.Matcher matcher = FlowEndEngine.TEMPLATE_SPLIT_PATTERN.matcher(template);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (token == null || token.length() < 4) {
                continue;
            }
            String varName = token.substring(2, token.length() - 2);
            if (varName.isEmpty()) {
                continue;
            }
            if (!vars.containsKey(varName) || vars.get(varName) == null) {
                vars.put(varName, responseValue);
            }
        }
    }

    /**
     * Host may mirror answer|result|response into userFields for chain consumers, but must not
     * overwrite same-named upstream vars (H11; Python {@code user_fields = {**inputs, **outputs,
     * **{"query": query}}}).
     *
     * @param userOut assembled userFields
     * @param mirroredAnswer answer/result candidate (struct preferred when present)
     * @param responseAnswer pre-struct response text
     * @param structAnswer structured render, blank when disabled
     * @param originAnswer pre-struct origin text
     */
    private static void mirrorHostAnswerKeys(
            Map<String, Object> userOut,
            String mirroredAnswer,
            String responseAnswer,
            String structAnswer,
            String originAnswer) {
        userOut.putIfAbsent("answer", mirroredAnswer);
        userOut.putIfAbsent("result", userOut.get("answer"));
        userOut.putIfAbsent("response", responseAnswer);
        if (structAnswer != null && !structAnswer.isBlank()) {
            userOut.putIfAbsent("struct_answer", structAnswer);
            userOut.putIfAbsent("origin_answer", originAnswer);
        }
    }

    private Map<String, Object> buildEndMetadata(
            String answer, String think, Map<String, Object> userOut, String outputMode, String originAnswer) {
        String nodeName = String.valueOf(configs.getOrDefault("name", nodeId));
        return FlowEndEngine.metadata(
                new FlowEndEngine.MetadataArgs(
                        answer, nodeId, nodeName, "jiuwen.end", endInterrupt(),
                        think, userOut, outputMode, originAnswer));
    }

    private List<Object> buildStreamFrames(
            Map<String, Object> fields, Map<String, Object> outputs, NodeSessionApi session) {
        // Keep session for H10 queryOf (Python stream/transform).
        String template = endTemplateOf();
        Map<String, Object> renderVars = new LinkedHashMap<>(fields);
        renderVars.putAll(outputs);
        List<Object> frames = new ArrayList<>();
        boolean endInterrupt = endInterrupt();
        String outputMode =
                stringOrNull(configs.getOrDefault("outputMode", configs.get("output_mode")));
        String nodeName = String.valueOf(configs.getOrDefault("name", nodeId));

        buildPartialFrames(new PartialFramesRequest(
                template, renderVars, fields, outputs, nodeName, endInterrupt, outputMode, frames));

        // H10: mirror invoke path — struct render + think + query (not hard-coded blanks).
        String originAnswer = joinPartialAnswers(frames);
        if (originAnswer == null || originAnswer.isBlank()) {
            originAnswer = renderAnswer(fields, outputs, renderVars);
        }
        String structAnswer = renderStructMessage(renderVars, originAnswer);
        String finalAnswer = structAnswer.isBlank() ? originAnswer : structAnswer;
        String think = thinkOf(fields, outputs);
        String query = FlowEndEngine.queryOf(session);
        Map<String, Object> userOut = FlowEndEngine.buildUserFields(fields, outputs, query, endInterrupt);
        // H11: same putIfAbsent mirror as invoke — never overwrite upstream answer/result/response.
        mirrorHostAnswerKeys(userOut, finalAnswer, originAnswer, structAnswer, originAnswer);
        Map<String, Object> withThink =
                buildEndMetadata(finalAnswer, think, userOut, outputMode, originAnswer);
        Map<String, Object> withoutThink =
                buildEndMetadata(finalAnswer, "", userOut, outputMode, originAnswer);
        // L1#6 / oracle End.stream: message_end/workflow_end use fixed index 0/1 (not continuing partials).
        frames.add(Map.of(
                "type", StudioStreamFrames.MESSAGE_NODE_END, "index", 0, "data", withThink));
        frames.add(Map.of(
                "type", StudioStreamFrames.WORKFLOW_END, "index", 1, "data", withoutThink));
        streamOutput = new LinkedHashMap<>(withThink);
        return frames;
    }

    private void buildPartialFrames(PartialFramesRequest req) {
        String template = req.template();
        Map<String, Object> renderVars = req.renderVars();
        String nodeName = req.nodeName();
        boolean endInterrupt = req.endInterrupt();
        String outputMode = req.outputMode();
        List<Object> frames = req.frames();
        if (template != null && !template.isEmpty() && hasIteratorVar(template, renderVars)) {
            // True streaming: emit each template segment / iterator chunk
            if (FlowEndEngine.shouldEmitStartMarker(template)) {
                frames.add(partialFrame(new PartialFrameArgs(0,
                        "", nodeName, endInterrupt), outputMode, renderVars));
            }
            int index = frames.size();
            for (Object chunk : expandTemplateChunks(template, renderVars)) {
                frames.add(partialFrame(new PartialFrameArgs(index++, String.valueOf(chunk),
                        nodeName, endInterrupt), outputMode, renderVars));
            }
            if (FlowEndEngine.shouldEmitEndMarker(template)) {
                frames.add(partialFrame(new PartialFrameArgs(frames.size(),
                        "", nodeName, endInterrupt), outputMode, renderVars));
            }
        } else {
            String answer;
            if (template != null && !template.isEmpty()) {
                answer = FlowEndEngine.renderTemplate(template, renderVars);
            } else {
                answer = renderAnswer(req.fields(), req.outputs(), renderVars);
            }
            if (template != null && FlowEndEngine.shouldEmitStartMarker(template)) {
                frames.add(partialFrame(new PartialFrameArgs(0,
                        "", nodeName, endInterrupt), outputMode, renderVars));
            }
            if (answer != null && !answer.isEmpty()) {
                frames.add(partialFrame(new PartialFrameArgs(frames.size(),
                        answer, nodeName, endInterrupt), outputMode, renderVars));
            }
            if (template != null && FlowEndEngine.shouldEmitEndMarker(template)) {
                frames.add(partialFrame(new PartialFrameArgs(frames.size(),
                        "", nodeName, endInterrupt), outputMode, renderVars));
            }
        }
    }

    private record PartialFramesRequest(
            String template,
            Map<String, Object> renderVars,
            Map<String, Object> fields,
            Map<String, Object> outputs,
            String nodeName,
            boolean endInterrupt,
            String outputMode,
            List<Object> frames) {}

    private List<Object> buildTransformFrames(
            Map<String, Object> fields, Map<String, Object> outputs, NodeSessionApi session) {
        Map<String, Object> work = new LinkedHashMap<>(fields == null ? Map.of() : fields);
        // Keep a copy of answer-like generators for live partial frames before drain
        Object answerGen = firstIterator(work, "answer", "#end_answer", "result");
        if (answerGen == null) {
            answerGen = firstIterator(outputs, "answer", "#end_answer", "result");
        }
        String nodeName = String.valueOf(configs.getOrDefault("name", nodeId));
        boolean endInterrupt = endInterrupt();
        String outputMode =
                stringOrNull(configs.getOrDefault("outputMode", configs.get("output_mode")));
        List<Object> liveFrames = buildLivePartialFrames(
                answerGen, work, nodeName, endInterrupt, outputMode);

        Prepared drainedOut = processDrainedOutputs(work, outputs);

        List<Object> frames = buildStreamFrames(drainedOut.fields(), drainedOut.outputs(), session);
        // H10 / Python transform: yield struct_output frame before message_end.
        Map<String, Object> structFrame = buildStructOutputFrame(drainedOut.fields(), drainedOut.outputs());
        if (!liveFrames.isEmpty()) {
            // Prefer live partials + terminal frames (drop duplicate full-answer partial from buildStreamFrames)
            List<Object> terminals = filterTerminalFrames(frames);
            frames = new ArrayList<>(liveFrames);
            if (!structFrame.isEmpty()) {
                frames.add(structFrame);
            }
            frames.addAll(terminals);
        } else {
            if (!structFrame.isEmpty()) {
                insertBeforeFirstTerminal(frames, structFrame);
            }
        }
        reindexFrames(frames);
        for (Object f : frames) {
            writeFrame(session, f);
        }
        return frames;
    }

    /**
     * Python transform {@code OutputSchema(type="struct_output", payload={template, variables})}.
     *
     * @param fields drained inputs
     * @param outputs drained outputs
     * @return frame map, or empty map when struct messaging is off
     */
    private Map<String, Object> buildStructOutputFrame(Map<String, Object> fields, Map<String, Object> outputs) {
        boolean struct =
                Boolean.TRUE.equals(configs.get("isStructMessage"))
                        || Boolean.TRUE.equals(configs.get("enable_struct_message"));
        Object structTpl = configs.get("struct_output_template");
        if (!struct || structTpl == null || String.valueOf(structTpl).isBlank()) {
            return Map.of();
        }
        Map<String, Object> safeFields = fields == null ? Map.of() : fields;
        Map<String, Object> safeOutputs = outputs == null ? Map.of() : outputs;
        Map<String, Object> variables = new LinkedHashMap<>(safeFields);
        variables.putAll(safeOutputs);
        String origin = renderAnswer(safeFields, safeOutputs, variables);
        String template = String.valueOf(structTpl);
        // H10 / oracle: fill missing {{var}} with response_value before struct frame.
        fillMissingStructTemplateVars(template, variables, origin);
        variables.put("_NODE_OUTPUT", origin);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("struct_output_template", template);
        payload.put("variables", variables);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", StudioStreamFrames.STRUCT_OUTPUT);
        frame.put("index", 0);
        frame.put("data", payload);
        return frame;
    }

    /**
     * Insert a frame immediately before the first message_end / workflow_end.
     *
     * @param frames mutable frame list
     * @param frame frame to insert
     */
    private static void insertBeforeFirstTerminal(List<Object> frames, Map<String, Object> frame) {
        if (frames == null || frame == null) {
            return;
        }
        for (int i = 0; i < frames.size(); i++) {
            if (frames.get(i) instanceof Map<?, ?> m) {
                String type = String.valueOf(m.get("type"));
                if (StudioStreamFrames.MESSAGE_NODE_END.equals(type)
                        || StudioStreamFrames.WORKFLOW_END.equals(type)) {
                    frames.add(i, frame);
                    return;
                }
            }
        }
        frames.add(frame);
    }

    /**
     * Re-number {@code index} fields after splicing frames.
     *
     * @param frames mutable frame list
     */
    private static void reindexFrames(List<Object> frames) {
        if (frames == null) {
            return;
        }
        for (int i = 0; i < frames.size(); i++) {
            if (frames.get(i) instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                copy.put("index", i);
                frames.set(i, copy);
            }
        }
    }

    private List<Object> buildLivePartialFrames(
            Object answerGen, Map<String, Object> work, String nodeName,
            boolean endInterrupt, String outputMode) {
        List<Object> liveFrames = new ArrayList<>();
        if (answerGen instanceof Iterator<?> it) {
            // Drain into buffer so shared #end_/alias iterators are not double-consumed later
            List<Object> buf = new ArrayList<>();
            while (it.hasNext()) {
                buf.add(it.next());
            }
            int i = 0;
            for (Object chunk : buf) {
                liveFrames.add(partialFrame(new PartialFrameArgs(i++, String.valueOf(chunk),
                        nodeName, endInterrupt), outputMode, work));
            }
            String joined = buf.stream().map(String::valueOf).reduce("", String::concat);
            putAnswerAliases(work, joined);
        }
        return liveFrames;
    }

    private Prepared processDrainedOutputs(Map<String, Object> work, Map<String, Object> outputs) {
        Map<String, Object> drained = FlowEndGeneratorSupport.processGeneratorValues(
                work, FlowEndGeneratorSupport.buildOutputToInput(work), null);
        Map<String, Object> drainedOut = new LinkedHashMap<>();
        if (outputs != null) {
            for (Map.Entry<String, Object> e : outputs.entrySet()) {
                if (!FlowEndGeneratorSupport.isGenerator(e.getValue())) {
                    drainedOut.put(e.getKey(), e.getValue());
                }
            }
        }
        drainedOut.putAll(FlowEndEngine.mapEndPrefixed(drained));
        FlowEndEngine.stripEndPrefixed(drained);
        return new Prepared(drained, drainedOut);
    }

    private static List<Object> filterTerminalFrames(List<Object> frames) {
        List<Object> terminals = new ArrayList<>();
        for (Object f : frames) {
            if (f instanceof Map<?, ?> m) {
                String type = String.valueOf(m.get("type"));
                if (StudioStreamFrames.MESSAGE_NODE_END.equals(type)
                        || StudioStreamFrames.WORKFLOW_END.equals(type)) {
                    terminals.add(f);
                }
            }
        }
        return terminals;
    }

    private static void putAnswerAliases(Map<String, Object> work, String joined) {
        for (String k : List.copyOf(work.keySet())) {
            if ("answer".equals(k)
                    || "result".equals(k)
                    || (k != null && k.startsWith(FlowEndEngine.OUTPUT_PREFIX) && k.endsWith("answer"))) {
        work.put(k, joined);
    }
        }
        if (work.containsKey("#end_answer") || work.containsKey("answer")) {
            work.putIfAbsent("answer", joined);
            work.putIfAbsent("#end_answer", joined);
        }
    }

    private record PartialFrameArgs(int index, String answer, String nodeName, boolean endInterrupt) {}

    private Map<String, Object> partialFrame(
            PartialFrameArgs args,
            String outputMode,
            Map<String, Object> outputs) {
        Map<String, Object> data = FlowEndEngine.metadata(
                new FlowEndEngine.MetadataArgs(
                        args.answer(), nodeId, args.nodeName(), "jiuwen.end", args.endInterrupt(), "",
                        outputs, outputMode, ""));
        return Map.of("type", StudioStreamFrames.PARTIAL_CONTENT, "index", args.index(), "data", data);
    }

    private boolean endInterrupt() {
        Object event = configs.get("event");
        return event instanceof Map<?, ?> em && "task_completion".equals(String.valueOf(em.get("type")));
    }

    private static String thinkOf(Map<String, Object> fields, Map<String, Object> outputs) {
        Object t = fields.getOrDefault("_reasoning_content", fields.get("reasoning_content"));
        if (t == null) {
            t = outputs.get("reasoning_content");
        }
        return t == null ? "" : String.valueOf(t);
    }

    private static boolean hasIteratorVar(String template, Map<String, Object> vars) {
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            if ((e.getValue() instanceof Iterator || e.getValue() instanceof Iterable)
                    && template.contains("{{" + e.getKey() + "}}")) {
        return true;
    }
        }
        return false;
    }

    private static List<String> expandTemplateChunks(String template, Map<String, Object> vars) {
        List<String> parts = new ArrayList<>();
        // naive split on {{var}} keeping order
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
            Object val = vars.get(var);
            if (val instanceof Iterator<?> it) {
                while (it.hasNext()) {
                    parts.add(String.valueOf(it.next()));
                }
            } else if (val instanceof Iterable<?> iterable) {
                for (Object o : iterable) {
                    parts.add(String.valueOf(o));
                }
            } else {
                parts.add(val == null ? "" : String.valueOf(val));
            }
            remaining = remaining.substring(end + 2);
        }
        return parts;
    }

    private static String joinPartialAnswers(List<Object> frames) {
        StringBuilder sb = new StringBuilder();
        for (Object f : frames) {
            if (f instanceof Map<?, ?> m
                    && StudioStreamFrames.PARTIAL_CONTENT.equals(String.valueOf(m.get("type")))
                    && m.get("data") instanceof Map<?, ?> d) {
                Object a = d.get("answer");
                if (a != null) {
                    sb.append(a);
                }
            }
        }
        return sb.toString();
    }

    private static Object firstIterator(Map<String, Object> m, String... keys) {
    return firstIteratorOpt(m, keys).orElse(null);
    }

    private static Optional<Object> firstIteratorOpt(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof Iterator || v instanceof Iterable) {
                return Optional.ofNullable(v instanceof Iterable<?> it ? it.iterator() : v);
            }
        }
        return Optional.empty();
    }

    private static Iterator<?> skipLastIfAgg(Iterator<?> it, int metaCount) {
        List<Object> buf = new ArrayList<>();
        while (it.hasNext()) {
            buf.add(it.next());
        }
        if (buf.size() == metaCount && buf.size() > 1) {
            buf = buf.subList(0, buf.size() - 1);
        }
        return buf.iterator();
    }

    private static void writeFrame(NodeSessionApi session, Object frame) {
        if (session == null || !(frame instanceof Map<?, ?>)) {
        return;
    }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> fm = (Map<String, Object>) frame;
            session.writeCustomStream(fm);
                    } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    private static String firstNonBlank(List<?> vals) {
        for (Object v : vals) {
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v);
            }
        }
        return "";
    }

    private static String stringOrNull(Object v) {
        return v == null || String.valueOf(v).isBlank() ? "" : String.valueOf(v);
    }
    private record Prepared(Map<String, Object> fields, Map<String, Object> outputs) {
        }
}
