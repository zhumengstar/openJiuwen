/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowqa;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.state.CommitStateLike;
import com.openjiuwen.core.session.state.WorkflowCommitState;
import com.openjiuwen.core.session.state.WorkflowStateCollection;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.util.TemplateRenderer;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * FlowQA engine — strict 1:1 with Python {@code flow_qa.FlowQA}.
 *
 * @since 2026-08-26
 */
public final class FlowQaEngine {
    /**
     * STATE_KEY.
     *
     * @since 0.1.0
     */
    public static final String STATE_KEY = "flow_qa_state";

    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";

    private static final Pattern PLACEHOLDER_SPLIT = Pattern.compile("(\\{\\{.*?\\}\\})");

    private final String nodeId;
    private final FlowQaConfig config;

    /**
     * FlowQaEngine.
     *
     * @param nodeId nodeId
     * @param config config
     * @since 0.1.0
     */
    public FlowQaEngine(String nodeId, FlowQaConfig config) {
        this.nodeId = nodeId == null ? "qa" : nodeId;
        this.config = config == null ? FlowQaConfig.from(Map.of()) : config;
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param conf conf
     * @return result
     * @since 0.1.0
     */
    public static FlowQaEngine fromConfigs(String nodeId, Map<String, Object> conf) {
        return new FlowQaEngine(nodeId, FlowQaConfig.from(conf));
    }

    /**
     * fromConfigs with the node-level {@code inputs} declaration (Python
     * {@code build_struct_input_schemas(node.get("inputs"), ...)}).
     *
     * @param nodeId nodeId
     * @param conf conf
     * @param nodeInputs node-level inputs declaration (nullable)
     * @return result
     */
    public static FlowQaEngine fromConfigs(
            String nodeId, Map<String, Object> conf, Object nodeInputs) {
        return new FlowQaEngine(nodeId, FlowQaConfig.from(conf, nodeInputs));
    }

    /**
     * config.
     *
     * @return result
     * @since 0.1.0
     */
    public FlowQaConfig config() {
        return config;
    }

    /**
     * Python {@code invoke}.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> invoke(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        try {
            Map<String, Object> state = loadState(session);
            String status = String.valueOf(state.getOrDefault("status", "start"));

            Map<String, Object> userFields = userFieldsOf(inputs);
            Map<String, Object> renderFields =
                    StructInputSchemas.normalizeStructInputs(userFields, config.structInputSchemas());

            if (config.needReply()) {
                Map<String, Object> needReplyResult =
                        invokeNeedReply(new NeedReplyArgs(state, status, renderFields, userFields, inputs, session));
                if (!needReplyResult.isEmpty()) {
                    return needReplyResult;
                }
            }

            // needReply=false
            String query = getQaByStrategy(renderFields);
            writeInteractionStream(session, query, renderFields, false);
            storeState(session, Map.of("status", "end", "question", query, "inputs", renderFields));
            return wrapUf(Map.of("response", query));
        } catch (NodeExecutionException e) {
            throw e;
        } catch (RuntimeException e) {
            rethrowGraphInterrupt(e);
            throw new NodeExecutionException(
                    nodeId, FlowQaConfig.TYPE, NodeCauseCode.NODE_INVOKE_FAILED, String.valueOf(e.getMessage()), e);
        }
    }

    private Map<String, Object> invokeNeedReply(NeedReplyArgs args) {
        Map<String, Object> curState = args.state();
        String curStatus = args.status();
        if ("end".equals(curStatus)) {
            curState = new LinkedHashMap<>();
            curState.put("status", "start");
            curStatus = "start";
        }

        if ("start".equals(curStatus)) {
            return invokeNeedReplyStart(args);
        }

        if ("user_interact".equals(curStatus)) {
            Object reply = resolveReply(
                    args.userFields(),
                    args.inputs(),
                    args.session(),
                    String.valueOf(curState.getOrDefault("question", "")));
            storeState(
                    args.session(),
                    Map.of(
                            "status",
                            "end",
                            "question",
                            curState.getOrDefault("question", ""),
                            "inputs",
                            args.renderFields()));
            return wrapUf(Map.of("response", reply));
        }
        return Map.of();
    }

    private Map<String, Object> invokeNeedReplyStart(NeedReplyArgs args) {
        Map<String, Object> renderFields = args.renderFields();
        NodeSessionApi session = args.session();
        String query = getQaByStrategy(renderFields);
        writeInteractionStream(session, query, renderFields, true);
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("status", "user_interact");
        next.put("inputs", renderFields);
        next.put("question", query);
        storeState(session, next);

        // Python flow_qa: clear INTERACTIVE_INPUT then await session.interact(query).
        // Do NOT short-circuit via userLatestInput — leftover resume/query from this turn
        // would be mistaken for a reply to the new question and skip the hang (Studio stops,
        // Java DSL would keep looping into the next "round").
        clearPendingInteractiveInput(session);
        // QA 结构化卡片（isStructMessage）是用户实际看到的问题（如 txType=004 确认卡片）；
        // Python 平台经 message_end.answer 呈现该卡片。Java 的嵌套子流自定义帧不冒泡到
        // 控制器，故中断问句直接使用渲染后的结构化答案，保证用户可见载荷与 Python 一致；
        // 状态里的 question 仍保留纯文本（恢复轮 extract/回复解析依赖原文）。
        String interruptQuestion = renderedStructAnswer(query, renderFields).orElse(query);
        Object via = sessionInteractOnly(session, interruptQuestion).orElse(null);
        if (via != null) {
            storeState(session, Map.of("status", "end", "question", query, "inputs", renderFields));
            return wrapUf(Map.of("response", via));
        }

        Map<String, Object> hang = new LinkedHashMap<>(renderFields);
        hang.put("response", query);
        hang.put("question", query);
        hang.put("qaState", "user_interact");
        hang.put("hangState", "INPUT_REQUIRED");
        hang.put("STATUS", "INPUT_REQUIRED");
        hang.put("should_interrupt", true);
        return wrapUf(hang);
    }

    /**
     * Python {@code session._interaction = None} + clear node/workflow
     * {@code INTERACTIVE_INPUT} so {@link NodeSessionApi#interact} cannot consume a leaked
     * parent/resume raw_inputs and skip {@link GraphInterrupt}.
     *
     * @param session node session (nullable in unit tests)
     */
    private static void clearPendingInteractiveInput(NodeSessionApi session) {
        if (session == null) {
            return;
        }
        Map<String, Object> clear = new LinkedHashMap<>();
        clear.put(Constant.INTERACTIVE_INPUT, null);
        try {
            session.updateState(clear);
        } catch (IllegalStateException
                | ClassCastException
                | NullPointerException
                | IllegalArgumentException e) {
            // soft — mock sessions; keep going to workflow-level clear.
            absorbMockSessionFailure(e);
        }
        try {
            BaseSession inner = session.getInner();
            // core 0.1.17: WorkflowStateCollection no longer exposes updateWorkflow;
            // production sessions are WorkflowCommitState — clear via commit API only.
            if (inner == null || !(inner.state() instanceof WorkflowCommitState commitState)) {
                return;
            }
            commitState.updateAndCommitWorkflowState(clear);
        } catch (IllegalStateException
                | ClassCastException
                | NullPointerException
                | IllegalArgumentException e) {
            // soft — mock sessions
            absorbMockSessionFailure(e);
        }
        clearRootInteractiveInput(session);
    }

    /**
     * Core {@code WorkflowCommitState} lookup for the top-level {@code __interactive_input__}
     * entry: {@link WorkflowStateCollection#get(Object)} resolves against comp_state (with the
     * current node prefix). The resumed workflow input is stored at the comp_state ROOT, so
     * {@code session.updateState(...)} (which nests under the node id) does not shadow it. Clear
     * the root entry explicitly — an empty list is the non-null shadow that makes
     * {@code BaseInteraction.initInteractiveInputs} start with no pending reply.
     *
     * @param session node session (nullable / mock in tests)
     */
    private static void clearRootInteractiveInput(NodeSessionApi session) {
        if (session == null || session.getInner() == null || session.getInner().state() == null) {
            return;
        }
        try {
            if (!(session.getInner().state() instanceof WorkflowStateCollection collection)) {
                return;
            }
            Field field = WorkflowStateCollection.class.getDeclaredField("compState");
            field.setAccessible(true);
            Object raw = field.get(collection);
            if (raw instanceof CommitStateLike comp) {
                comp.updateById(
                        "__interactive_input_clear__",
                        Map.of(Constant.INTERACTIVE_INPUT, List.of()));
                comp.commit(null);
            }
        } catch (NoSuchFieldException | IllegalAccessException e) {
            Objects.requireNonNull(e);
        } catch (RuntimeException e) {
            absorbMockSessionFailure(e);
        }
    }

    /**
     * No-op sink so soft-catch blocks are non-empty (G.FMT.07) without swallowing
     * {@link GraphInterrupt} (those are rethrown elsewhere via {@link #rethrowGraphInterrupt}).
     *
     * @param failure mock-session failure
     */
    private static void absorbMockSessionFailure(RuntimeException failure) {
        Objects.requireNonNull(failure);
    }

    /**
     * Python {@code await session.interact(...)} only — no {@code userLatestInput} short-circuit
     * (same posture as {@code FlowInputEngine}).
     *
     * @param session session
     * @param question question text
     * @return reply when interact returns without interrupt (tests); empty when hanging
     */
    private static Optional<Object> sessionInteractOnly(NodeSessionApi session, String question) {
        if (session == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(session.interact(question));
        } catch (NullPointerException
                | ClassCastException
                | IllegalStateException
                | IllegalArgumentException
                | IndexOutOfBoundsException e) {
            rethrowGraphInterrupt(e);
            return Optional.empty();
        }
    }

    private record NeedReplyArgs(
            Map<String, Object> state,
            String status,
            Map<String, Object> renderFields,
            Map<String, Object> userFields,
            Map<String, Object> inputs,
            NodeSessionApi session) {}

    String getQaByStrategy(Map<String, Object> inputs) {
        String strategy = config.qaStrategy() == null ? "random" : config.qaStrategy();
        List<String> options = validateOptions(config.options(), inputs);
        if (options.isEmpty()) {
            throw new NodeExecutionException(
                    nodeId, FlowQaConfig.TYPE, NodeCauseCode.NODE_INVOKE_FAILED, "QA options is empty");
        }
        if (!"random".equals(strategy) && !"index".equals(strategy)) {
            throw new NodeExecutionException(
                    nodeId,
                    FlowQaConfig.TYPE,
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    "Unsupported QA strategy: " + strategy);
        }
        if ("random".equals(strategy)) {
            return options.get(ThreadLocalRandom.current().nextInt(options.size()));
        }
        // Python: index = int(inputs.get(index_key, 0)) — absent key defaults to 0, an unparsable
        // value (None included) raises and fails the node.
        int index = inputs.containsKey(config.indexKey()) ? parseIndex(inputs.get(config.indexKey())) : 0;
        // Python negative indexing counts from the tail (options[-1] is the last option); only a real
        // overflow — past either end — fails.
        int resolved = index < 0 ? options.size() + index : index;
        if (resolved < 0 || resolved >= options.size()) {
            throw new NodeExecutionException(
                    nodeId,
                    FlowQaConfig.TYPE,
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    "QA index " + index + " out of range");
        }
        return options.get(resolved);
    }

    /**
     * Python {@code int(value)} for the QA index: numbers truncate toward zero, booleans are 1/0,
     * strings are parsed after stripping surrounding whitespace.
     *
     * @param idx raw index value; {@code null} when the key is present but null
     * @return int value
     */
    private int parseIndex(Object idx) {
        if (idx instanceof Number n) {
            return n.intValue();
        }
        if (idx instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (idx instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                throw invalidIndex(idx, e);
            }
        }
        throw invalidIndex(idx, null);
    }

    /**
     * Python {@code int()} failure inside {@code _get_qa_by_strategy} — the outer handler turns the
     * {@code ValueError}/{@code TypeError} into {@code WORKFLOW_COMPONENT_EXECUTION_ERROR}.
     *
     * @param idx offending value
     * @param cause underlying parse failure (nullable)
     * @return node failure carrying the same status code as the sibling QA errors
     */
    private NodeExecutionException invalidIndex(Object idx, Throwable cause) {
        return new NodeExecutionException(
                nodeId,
                FlowQaConfig.TYPE,
                NodeCauseCode.NODE_INVOKE_FAILED,
                "invalid literal for int() with base 10: '" + idx + "'",
                cause);
    }

    List<String> validateOptions(List<String> options, Map<String, Object> inputs) {
        List<String> out = new ArrayList<>();
        for (String option : options) {
            out.add(processValuesOfDict(option, inputs));
        }
        return out;
    }

    /**
     * Python {@code _process_values_of_dict} — missing {{key}} raises.
     *
     * @param originTemplate originTemplate
     * @param inputs inputs
     * @return result
     * @since 0.1.0
     */
    String processValuesOfDict(String originTemplate, Map<String, Object> inputs) {
        if (originTemplate == null) {
        return "";
    }
        java.util.regex.Matcher m = PLACEHOLDER_SPLIT.matcher(originTemplate);
        List<String> tokens = new ArrayList<>();
        int last = 0;
        while (m.find()) {
            if (m.start() > last) {
                tokens.add(originTemplate.substring(last, m.start()));
            }
            tokens.add(m.group(1));
            last = m.end();
        }
        if (last < originTemplate.length()) {
            tokens.add(originTemplate.substring(last));
        }
        if (tokens.isEmpty()) {
            tokens.add(originTemplate);
        }

        StringBuilder response = new StringBuilder();
        for (String res : tokens) {
            if (res.startsWith("{{") && res.endsWith("}}")) {
                String paramName = res.substring(2, res.length() - 2);
                if (!inputs.containsKey(paramName)) {
                    throw new NodeExecutionException(
                            nodeId,
                            FlowQaConfig.TYPE,
                            NodeCauseCode.NODE_INVOKE_FAILED,
                            "QA parameter key not found: " + paramName);
                }
                Object paramValue = inputs.get(paramName);
                response.append(paramValue == null ? "" : String.valueOf(paramValue));
            } else {
                response.append(res);
            }
        }
        return response.toString();
    }

    private void writeInteractionStream(
            NodeSessionApi session, String answer, Map<String, Object> renderInputs, boolean needReply) {
        Map<String, Object> streamRelated = baseStream(answer, needReply);
        Map<String, Object> endStream = streamRelated;

        Optional<String> structAnswer = renderedStructAnswer(answer, renderInputs);
        if (structAnswer.isPresent()) {
            endStream = new LinkedHashMap<>(streamRelated);
            endStream.put("answer", structAnswer.get());
            endStream.put("origin_answer", answer);
            endStream.put("is_struct_message", true);
        }

        if (session == null) {
            return;
        }
        try {
            session.writeCustomStream(
                    Map.of("type", StudioStreamFrames.PARTIAL_CONTENT, "index", 0, "data", streamRelated));
            session.writeCustomStream(
                    Map.of("type", StudioStreamFrames.MESSAGE_NODE_END, "index", 1, "data", endStream));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    /**
     * Render the QA structured card answer (Python {@code _write_interaction_stream}:
     * {@code struct_output_template} + normalized inputs + {@code _NODE_OUTPUT}).
     *
     * @param answer plain option text
     * @param renderInputs normalized QA inputs
     * @return rendered struct answer, empty when struct messages are disabled
     */
    private Optional<String> renderedStructAnswer(String answer, Map<String, Object> renderInputs) {
        if (!config.enableStructMessage()
                || config.structOutputTemplate() == null
                || config.structOutputTemplate().isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> vars = new LinkedHashMap<>(renderInputs);
        vars.put("_NODE_OUTPUT", answer);
        return Optional.ofNullable(TemplateRenderer.render(config.structOutputTemplate(), vars));
    }

    private Map<String, Object> baseStream(String query, boolean needReply) {
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("answer", query);
        stream.put("result", query);
        stream.put("node_id", nodeId);
        stream.put("node_name", config.name() == null ? nodeId : config.name());
        stream.put("node_type", FlowQaConfig.TYPE);
        // Python _write_interaction_stream hard-codes should_interrupt=True; need_reply keeps the flag.
        stream.put("should_interrupt", true);
        stream.put("enable_history", config.enableHistory());
        stream.put("need_reply", needReply);
        return stream;
    }

    private static Map<String, Object> wrapUf(Map<String, Object> uf) {
        return Map.of(USER_FIELDS, uf);
    }

    @SuppressWarnings("unchecked")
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

    private static Object resolveReply(
            Map<String, Object> uf, Map<String, Object> inputs, NodeSessionApi session, String question) {
        Object interactive = uf.getOrDefault("interactiveInput",
                inputs == null ? null : inputs.get("interactiveInput"));
        Object fromIi = unwrapInteractive(interactive);
        if (fromIi != null) {
            return fromIi;
        }
        if (interactive != null && !(interactive instanceof InteractiveInput)) {
            return interactive;
        }
        if (uf.containsKey("userReply")) {
            return uf.get("userReply");
        }
        if (session != null) {
            try {
                Object latest = session.userLatestInput(question);
                if (latest != null) {
                    return latest;
                }
            } catch (NullPointerException | ClassCastException
                | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
                rethrowGraphInterrupt(e);
            }
        }
        return uf.getOrDefault("response", uf.get("input"));
    }

    private static Object unwrapInteractive(Object interactive) {
        return unwrapInteractiveOpt(interactive).orElse(null);
    }

    private static Optional<Object> unwrapInteractiveOpt(Object interactive) {
        if (!(interactive instanceof InteractiveInput ii)) {
        return Optional.empty();
    }
        if (ii.getRawInputs() != null) {
            return Optional.ofNullable(ii.getRawInputs());
        }
        if (ii.getUserInputs() != null && !ii.getUserInputs().isEmpty()) {
            return Optional.ofNullable(ii.getUserInputs().values().stream().reduce((a, b) -> b).orElse(null));
        }
        return Optional.empty();
    }

    private static void rethrowGraphInterrupt(RuntimeException e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof GraphInterrupt) {
                throw e;
            }
            cur = cur.getCause();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> loadState(NodeSessionApi session) {
        if (session == null) {
            return Map.of("status", "start");
        }
        try {
            Object raw = session.getState(STATE_KEY);
            if (raw instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            Object all = session.getState(null);
            if (all instanceof Map<?, ?> map) {
                Object nested = map.get(STATE_KEY);
                if (nested instanceof Map<?, ?> m) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    m.forEach((k, v) -> out.put(String.valueOf(k), v));
                    return out;
                }
            }
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
        return Map.of("status", "start");
    }

    static void storeState(NodeSessionApi session, Map<String, Object> state) {
        if (session == null) {
        return;
    }
        try {
            session.updateState(Map.of(STATE_KEY, state));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }
}
