/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.components.flow.SubWorkflowComponent;
import com.openjiuwen.studio.dsl.adapter.control.SubRequestScope;
import com.openjiuwen.studio.dsl.exec.RuntimeSessionBridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Defers child IR → {@link Workflow} assembly until first {@code invoke}/{@code stream}, matching
 * Python {@code LazyWorkflow} + {@code SubWorkflow} behavior.
 *
 * <p>Declares the same subgraph identity as core {@link SubWorkflowComponent} so the parent Vertex
 * wraps {@code {inputs, config}} and registers {@code tracer_workflow.<id>} before first materialize.
 *
 * @since 0.1.1
 */
public final class LazySubWorkflowComponent extends WorkflowComponent {
    private static final String SUB_WORKFLOW_TYPE = "SubWorkflowComponent";
    private static final String USER_FIELDS = "userFields";

    /** Composite-node state marker mirroring Python {@code SubWorkflow._last_child_completed}. */
    private static final String SUB_COMPLETED_KEY = "__studio_sub_workflow_completed__";

    private final Supplier<Workflow> builder;
    private final Map<String, Object> endUserFieldsOutputs;
    private final AtomicReference<SubWorkflowComponent> materialized = new AtomicReference<>();

    /**
     * Creates a new LazySubWorkflowComponent instance.
     *
     * @param builder {@code Supplier<Workflow>} value
     */
    public LazySubWorkflowComponent(Supplier<Workflow> builder) {
        this(builder, Map.of());
    }

    /**
     * Creates a new LazySubWorkflowComponent instance.
     *
     * @param builder {@code Supplier<Workflow>} value
     * @param endUserFieldsOutputs child End node {@code outputs.userFields} declarations
     */
    public LazySubWorkflowComponent(Supplier<Workflow> builder, Map<String, Object> endUserFieldsOutputs) {
        this.builder = Objects.requireNonNull(builder, "builder");
        this.endUserFieldsOutputs =
                endUserFieldsOutputs == null ? Map.of() : Map.copyOf(endUserFieldsOutputs);
    }

    /**
     * materialize.
     *
     * @return SubWorkflowComponent result
     */
    SubWorkflowComponent materialize() {
        SubWorkflowComponent existing = materialized.get();
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            existing = materialized.get();
            if (existing != null) {
                return existing;
            }
            Workflow child = builder.get();
            if (child == null) {
                throw new IrAssembleException("IR_SUBWORKFLOW_MISSING", "lazy child builder returned null");
            }
            SubWorkflowComponent created = new SubWorkflowComponent(child);
            materialized.set(created);
            return created;
        }
    }

    /**
     * Returns whether materialized.
     *
     * @return boolean result
     */
    boolean isMaterialized() {
        return materialized.get() != null;
    }

    /**
     * Parent Vertex reads this before invoke; must not require materialize.
     *
     * @return always {@code true}, matching core {@link SubWorkflowComponent}
     */
    @Override
    public boolean graphInvoker() {
        return true;
    }

    /**
     * Parent Vertex registers {@code tracer_workflow.<id>} from this type string.
     *
     * @return {@code SubWorkflowComponent}
     */
    @Override
    public String componentType() {
        return SUB_WORKFLOW_TYPE;
    }

    /**
     * Python {@code SubWorkflow._last_child_completed} + {@code reset_sub_outputs} parity:
     * after a sub-workflow invocation completes normally, the next invocation starts from a clean
     * output scope. Without this, nodes that do not execute in the new run still expose their
     * previous-run outputs to sibling refs ({@code ${node_x.userFields.y}}), and loop bodies whose
     * aggregation uses "first non-null" keep picking a stale status.
     *
     * <p>An interrupted invocation (questioner inside the child) leaves the marker false, so the
     * resume turn keeps the child's outputs — Python only resets after a completed run and also
     * skips reset when the next input is an {@code InteractiveInput}.</p>
     *
     * @param session composite node session
     */
    static void resetSubOutputsIfCompleted(NodeSessionApi session) {
        if (session == null) {
            return;
        }
        if (!readStateValue(session, SUB_COMPLETED_KEY).map(Boolean.TRUE::equals).orElse(false)) {
            return;
        }
        com.openjiuwen.core.session.BaseSession inner = session.getInner();
        if (inner == null
                || !(inner.state() instanceof com.openjiuwen.core.session.state.WorkflowCommitState wf)
                || wf.getIoState() == null) {
            return;
        }
        String scope = session.executableId();
        if (scope == null || scope.isBlank()) {
            return;
        }
        try {
            // Python: io_state.update_by_id(scope_id, {scope_id: None}) — updateDict null means
            // delete, which drops the whole nested child-output scope. (Map.of forbids null;
            // a LinkedHashMap is required here.)
            Map<String, Object> deleteScope = new LinkedHashMap<>();
            deleteScope.put(scope, null);
            wf.getIoState().updateById(scope, deleteScope);
            // Drop pending child-node io updates first; never roll back the scope key itself —
            // that would discard the delete update queued above.
            for (Object key : new ArrayList<>(wf.getIoState().getUpdates().keySet())) {
                String name = String.valueOf(key);
                if (name.startsWith(scope + ".")) {
                    wf.getIoState().rollback(name);
                }
            }
            wf.getIoState().commit(scope);
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock / incomplete session: keep legacy behaviour
        }
    }

    static void markChildCompleted(NodeSessionApi session, boolean completed) {
        if (session == null) {
            return;
        }
        try {
            session.updateState(Map.of(SUB_COMPLETED_KEY, completed));
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock / incomplete session
        }
    }

    private static Optional<Object> readStateValue(NodeSessionApi session, String key) {
        try {
            Object value = session.getState(key);
            if (value != null) {
                return Optional.of(value);
            }
            Object all = session.getState(null);
            if (all instanceof Map<?, ?> map) {
                Object nested = map.get(key);
                if (nested != null) {
                    return Optional.of(nested);
                }
            }
            Optional<Object> pending = pendingCompStateValue(session, key);
            if (pending.isPresent()) {
                return pending;
            }
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
        return Optional.empty();
    }

    /**
     * Marker updates may still sit in {@code comp_state_updates} (same-turn invocation, before the
     * parent super-step commits). WorkflowStateCollection.update stores {@code {nodeId: data}}.
     *
     * @param session node session
     * @param key state key
     * @return marker value when present
     */
    private static Optional<Object> pendingCompStateValue(NodeSessionApi session, String key) {
        if (session.getInner() == null
                || !(session.getInner().state()
                        instanceof com.openjiuwen.core.session.state.WorkflowCommitState wf)) {
            return Optional.empty();
        }
        Object updates = wf.getCompState().getUpdates();
        if (!(updates instanceof Map<?, ?> updateMap)) {
            return Optional.empty();
        }
        String nodeId = session.executableId();
        Object nodeUpdates = updateMap.get(nodeId);
        if (!(nodeUpdates instanceof List<?> list)) {
            return Optional.empty();
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof Map<?, ?> entry
                    && entry.get(nodeId) instanceof Map<?, ?> values) {
                Object value = values.get(key);
                if (value != null) {
                    return Optional.of(value);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Parent-facing child result with a resume-path fallback.
     *
     * <p>core returns {@code null} from {@code onInvoke} when a sub-workflow that was paused on
     * an interaction inside the child completes on resume (the result is emitted as end frames
     * only). Python's {@code SubWorkflow.invoke} always returns the child workflow result, so
     * parent refs such as {@code ${composite.userFields.processResult}} would stay null here and
     * route the parent graph down the wrong branch (dryrun case13 turn 7). Rebuild the declared
     * child End outputs from the composite's live io scope when the wrapped bag is empty.</p>
     *
     * @param raw child invoke result
     * @param session composite node session
     * @return parent-facing result
     */
    private Object parentFacingResult(Object raw, NodeSessionApi session) {
        Object wrapped = wrapParentFacingResult(raw);
        if (endUserFieldsOutputs.isEmpty() || session == null) {
            return wrapped;
        }
        Map<String, Object> out =
                wrapped instanceof Map<?, ?> m ? copyMap(m) : new LinkedHashMap<>();
        if (!extractUserFieldsMap(out).isEmpty()) {
            return wrapped;
        }
        Map<String, Object> recovered = resolveEndOutputs(session);
        if (!recovered.isEmpty()) {
            out.put(USER_FIELDS, recovered);
        }
        return out;
    }

    /**
     * Resolve the child End node's declared {@code userFields} outputs against the composite's
     * live io scope ({@code io_state[<composite executableId>]}).
     *
     * @param session composite node session
     * @return resolved outputs (empty when the scope is unavailable)
     */
    private Map<String, Object> resolveEndOutputs(NodeSessionApi session) {
        Map<String, Object> scope = scopeBucket(session);
        if (scope.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : endUserFieldsOutputs.entrySet()) {
            Optional<String> ref = declaredRef(e.getValue());
            if (ref.isEmpty()) {
                continue;
            }
            resolveDotted(scope, ref.get()).ifPresent(value -> out.put(e.getKey(), value));
        }
        return out;
    }

    private static Map<String, Object> scopeBucket(NodeSessionApi session) {
        try {
            com.openjiuwen.core.session.BaseSession inner = session.getInner();
            if (inner == null
                    || !(inner.state() instanceof com.openjiuwen.core.session.state.WorkflowCommitState wf)
                    || wf.getIoState() == null) {
                return Map.of();
            }
            Object bucket = wf.getIoState().getState().get(session.executableId());
            return bucket instanceof Map<?, ?> m ? copyMap(m) : Map.of();
        } catch (NullPointerException | ClassCastException | IllegalStateException
                | IllegalArgumentException | IndexOutOfBoundsException
                | UnsupportedOperationException ignored) {
            return Map.of();
        }
    }

    private static Optional<String> declaredRef(Object spec) {
        Object value = spec;
        if (spec instanceof Map<?, ?> m) {
            value = m.get("value");
            if (value == null) {
                value = m.get("content");
            }
        }
        if (!(value instanceof String text)) {
            return Optional.empty();
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("${") || !trimmed.endsWith("}")) {
            return Optional.empty();
        }
        String path = trimmed.substring(2, trimmed.length() - 1).trim();
        return path.isEmpty() ? Optional.empty() : Optional.of(path);
    }

    private static Optional<Object> resolveDotted(Map<String, Object> scope, String path) {
        Object cur = scope;
        for (String seg : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) {
                return Optional.empty();
            }
            Object next = m.get(seg);
            if (next == null) {
                // node_start.memory.x may sit under the node's userFields bag.
                Object uf = m.get(USER_FIELDS);
                if (uf instanceof Map<?, ?> um) {
                    next = um.get(seg);
                }
            }
            if (next == null) {
                return Optional.empty();
            }
            cur = next;
        }
        return Optional.of(cur);
    }

    @Override
    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        resetSubOutputsIfCompleted(session);
        @SuppressWarnings({"rawtypes", "unchecked"})
        com.openjiuwen.core.graph.Executable subExec = materialize().toExecutable();
        Object childArg = toChildInvokeArg(inputs, session);
        boolean completed = false;
        try {
            // core 0.1.17 对非 runtime inner 新建空 state（issue #203 分叉二）—— 桥接活共享 caller bucket
            Object raw = subExec.onInvoke(childArg,
                    RuntimeSessionBridge.of(session != null ? session.getInner() : null),
                    childHistoryContext(context, childArg, session).orElse(null));
            Object result = parentFacingResult(raw, session);
            completed = true;
            return result;
        } finally {
            markChildCompleted(session, completed);
        }
    }

    /**
     * Streams the child result frames, then yields the final parent-facing package.
     *
     * <p>Aligns Python {@code SubWorkflow.stream}: response content is promoted for parent field
     * refs, and the final wrapped result is emitted after the raw child frames.</p>
     *
     * @param inputs vertex-resolved inputs
     * @param session composite node session
     * @param context shared model context (may be {@code null})
     * @return iterator over child frames followed by the parent-facing result
     */
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        // Core SubWorkflowComponent.stream re-emits only result.stream frames after invoke.
        // Align Python SubWorkflow.stream: promote responseContent for parent field refs, and
        // yield a final parent-facing package after the frames.
        resetSubOutputsIfCompleted(session);
        @SuppressWarnings({"rawtypes", "unchecked"})
        com.openjiuwen.core.graph.Executable subExec = materialize().toExecutable();
        Object childArg = toChildInvokeArg(inputs, session);
        boolean completed = false;
        try {
            Object raw = subExec.onInvoke(childArg,
                    RuntimeSessionBridge.of(session != null ? session.getInner() : null),
                    childHistoryContext(context, childArg, session).orElse(null));
            Object wrapped = parentFacingResult(raw, session);
            completed = true;
            return new ParentResultIterator(streamFramesOf(raw), wrapped);
        } finally {
            markChildCompleted(session, completed);
        }
    }

    /**
     * Python extension {@code SubWorkflow._build_invoke_params} parity: before invoking a child
     * workflow, append the sub-workflow query to the SHARED model context as a user message.
     * The child (and later siblings/parent nodes) then read the full history from
     * {@code context.get_messages()} — this is the second copy of the current input that the
     * Studio corpus shows in LLM prompts (initial context history + sub-workflow append).
     *
     * <p>On a resumed turn the Start node's checkpointed {@code systemFields.query} is stale
     * (previous turn); Python prefers the parent workflow state's {@code __interactive_input__}
     * ({@code _extract_parent_resume_query}) so the current user reply is appended.</p>
     *
     * @param context shared model context (may be {@code null})
     * @param childArg flattened child invoke argument
     * @param session node session (resume input source)
     * @return the same context (for call chaining), empty when {@code context} is {@code null}
     */
    static Optional<ModelContext> childHistoryContext(ModelContext context, Object childArg,
            NodeSessionApi session) {
        if (context == null) {
            return Optional.empty();
        }
        String query = resumeQuery(session);
        if (query.isEmpty()) {
            query = childQuery(childArg);
        }
        if (query.isEmpty()) {
            return Optional.of(context);
        }
        try {
            // Python appends even when the query repeats the previous history entry; core
            // SessionModelContext#addMessages dedups consecutive identical messages (returns an
            // empty list), so replace the buffer explicitly to preserve the duplicate.
            List<BaseMessage> messages = new ArrayList<>(context.getMessages());
            messages.add(new UserMessage(query));
            context.setMessages(messages, true);
        } catch (NullPointerException | ClassCastException | IllegalStateException
                | IllegalArgumentException | IndexOutOfBoundsException
                | UnsupportedOperationException e) {
            // mock / read-only context: keep legacy behaviour
        }
        return Optional.of(context);
    }

    private static String childQuery(Object childArg) {
        if (!(childArg instanceof Map<?, ?> arg)) {
            return "";
        }
        Object inputs = arg.get("inputs");
        Object rawQuery = inputs instanceof Map<?, ?> in ? in.get("query") : arg.get("query");
        return rawQuery == null ? "" : String.valueOf(rawQuery);
    }

    /**
     * Python {@code _extract_parent_resume_query}: the parent workflow's interactive input
     * ({@code __interactive_input__}) holds the current user reply on resumed turns.
     *
     * @param session node session
     * @return resume query text, empty when absent
     */
    static String resumeQuery(NodeSessionApi session) {
        if (session == null) {
            return "";
        }
        String direct = normalizeInteractiveInput(
                stateValue(session, "__interactive_input__").orElse(""));
        if (!direct.isEmpty()) {
            return direct;
        }
        Object workflowState = stateValue(session, "workflow_state").orElse("");
        String nested = normalizeInteractiveInput(workflowState);
        if (!nested.isEmpty()) {
            return nested;
        }
        if (workflowState instanceof Map<?, ?> map) {
            String fromWorkflow = normalizeInteractiveInput(map.get("workflow"));
            if (!fromWorkflow.isEmpty()) {
                return fromWorkflow;
            }
        }
        return "";
    }

    private static Optional<Object> stateValue(NodeSessionApi session, String key) {
        try {
            Object value = session.getState(key);
            if (value != null) {
                return Optional.of(value);
            }
        } catch (NullPointerException | ClassCastException | IllegalStateException
                | IllegalArgumentException | IndexOutOfBoundsException
                | UnsupportedOperationException ignored) {
            // state access not supported by this session
        }
        try {
            Object value = session.getGlobalState(key);
            if (value != null) {
                return Optional.of(value);
            }
        } catch (NullPointerException | ClassCastException | IllegalStateException
                | IllegalArgumentException | IndexOutOfBoundsException
                | UnsupportedOperationException ignored) {
            // state access not supported by this session
        }
        try {
            if (session.getInner() != null && session.getInner().state() != null) {
                Object value = session.getInner().state().get(key);
                if (value != null) {
                    return Optional.of(value);
                }
            }
        } catch (NullPointerException | ClassCastException | IllegalStateException
                | IllegalArgumentException | IndexOutOfBoundsException
                | UnsupportedOperationException ignored) {
            // state access not supported by this session
        }
        try {
            Map<String, Object> dump = session.dumpState();
            if (dump != null) {
                Object value = dump.get(key);
                if (value != null) {
                    return Optional.of(value);
                }
            }
        } catch (NullPointerException | ClassCastException | IllegalStateException
                | IllegalArgumentException | IndexOutOfBoundsException
                | UnsupportedOperationException ignored) {
            // state access not supported by this session
        }
        return Optional.empty();
    }

    private static String normalizeInteractiveInput(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof InteractiveInput input) {
            String raw = normalizeInteractiveInput(input.getRawInputs());
            if (!raw.isEmpty()) {
                return raw;
            }
            if (input.getUserInputs() != null && !input.getUserInputs().isEmpty()) {
                Object last = null;
                for (Object candidate : input.getUserInputs().values()) {
                    last = candidate;
                }
                return normalizeInteractiveInput(last);
            }
            return "";
        }
        if (value instanceof List<?> list) {
            return list.isEmpty() ? "" : normalizeInteractiveInput(list.get(list.size() - 1));
        }
        if (value instanceof Map<?, ?> map) {
            return normalizeInteractiveInputMap(map);
        }
        if (value instanceof BaseMessage message) {
            return message.getContentAsString() == null ? "" : message.getContentAsString();
        }
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return "";
    }

    private static String normalizeInteractiveInputMap(Map<?, ?> map) {
        if (map.containsKey("__interactive_input__")) {
            String nested = normalizeInteractiveInput(map.get("__interactive_input__"));
            if (!nested.isEmpty()) {
                return nested;
            }
        }
        // serialized InteractiveInput ({rawInputs/userInputs})
        Object rawInputs = map.containsKey("rawInputs")
                ? map.get("rawInputs") : map.get("raw_inputs");
        if (rawInputs != null) {
            String raw = normalizeInteractiveInput(rawInputs);
            if (!raw.isEmpty()) {
                return raw;
            }
        }
        Object userInputs = map.containsKey("userInputs")
                ? map.get("userInputs") : map.get("user_inputs");
        if (userInputs instanceof Map<?, ?> users && !users.isEmpty()) {
            Object last = null;
            for (Object candidate : users.values()) {
                last = candidate;
            }
            String user = normalizeInteractiveInput(last);
            if (!user.isEmpty()) {
                return user;
            }
        }
        Object content = map.get("content");
        if (content != null) {
            return normalizeInteractiveInput(content);
        }
        return "";
    }

    /**
     * Align Python {@code SubWorkflow._parse_normal_child_invoke_result}:
     * promote text aliases and return the child's full {@code userFields}.
     *
     * <p>When the parent is streaming, Core returns {@code {stream=[…]}} only.
     * End frames nest {@code userFields} under {@code data} — without lifting
     * that bag, parent refs like {@code ${composite.userFields.predomain}}
     * stay null even though the child End had the field.
     *
     * @param raw child invoke result
     * @return map with parent-facing aliases + full userFields
     */
    static Object wrapParentFacingResult(final Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return envelopeForScalar(raw);
        }
        final Map<String, Object> out = copyMap(m);
        final String content =
                firstNonBlank(
                        Arrays.asList(
                                scalarText(out.get("responseContent")),
                                scalarText(out.get("answer")),
                                scalarText(out.get("result")),
                                scalarText(out.get("response")),
                                nestedUserField(out, "answer"),
                                nestedUserField(out, "result"),
                                nestedUserField(out, "output"),
                                nestedUserField(
                                        out, "responseContent"),
                                contentFromChunk(out),
                                lastStreamContent(out.get("stream"))));
        if (!content.isEmpty()) {
            out.put("responseContent", content);
            putIfBlank(out, "answer", content);
            putIfBlank(out, "result", content);
        }
        mergeParentUserFields(out, content);
        return out;
    }

    /**
     * Put child's {@code userFields} on the parent bag (Python returns
     * {@code {responseContent, userFields}}). Prefer top-level, else last
     * stream chunk; always keep {@code responseContent} text alias.
     *
     * @param out parent-facing map
     * @param content promoted answer text
     */
    private static void mergeParentUserFields(
            final Map<String, Object> out, final String content) {
        Map<String, Object> userFields = extractUserFieldsMap(out);
        if (userFields.isEmpty()) {
            userFields =
                    extractUserFieldsFromStream(out.get("stream"));
        }
        if (!content.isEmpty()) {
            putIfBlank(userFields, "responseContent", content);
        }
        if (!userFields.isEmpty()) {
            out.put(USER_FIELDS, userFields);
        }
    }

    /**
     * Read {@code userFields} / {@code user_fields} from a map.
     *
     * @param src source map
     * @return mutable copy or empty
     */
    private static Map<String, Object> extractUserFieldsMap(
            final Map<String, Object> src) {
        if (src == null) {
            return new LinkedHashMap<>();
        }
        Object uf = src.get(USER_FIELDS);
        if (!(uf instanceof Map<?, ?>)) {
            uf = src.get("user_fields");
        }
        if (!(uf instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        return copyMap(m);
    }

    /**
     * Last stream frame's userFields (Studio {@code data}/{@code payload}).
     *
     * @param stream stream field
     * @return mutable userFields or empty
     */
    private static Map<String, Object> extractUserFieldsFromStream(
            final Object stream) {
        if (!(stream instanceof List<?> list) || list.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return extractUserFieldsFromChunk(list.get(list.size() - 1));
    }

    /**
     * userFields on a stream chunk or nested data/payload.
     *
     * @param chunk stream frame
     * @return mutable userFields or empty
     */
    private static Map<String, Object> extractUserFieldsFromChunk(
            final Object chunk) {
        if (!(chunk instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        final Map<String, Object> map = copyMap(m);
        Map<String, Object> uf = extractUserFieldsMap(map);
        if (!uf.isEmpty()) {
            return uf;
        }
        Object nested = map.get("data");
        if (nested == null) {
            nested = map.get("payload");
        }
        if (!(nested instanceof Map<?, ?> dm)) {
            return new LinkedHashMap<>();
        }
        return extractUserFieldsMap(copyMap(dm));
    }

    /**
     * Stream frame list from a child invoke bag, or empty.
     *
     * @param raw child invoke result
     * @return frame iterator
     */
    private static Iterator<Object> streamFramesOf(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return List.of().iterator();
        }
        Object stream = m.get("stream");
        if (!(stream instanceof List<?> list) || list.isEmpty()) {
            return List.of().iterator();
        }
        List<Object> frames = new ArrayList<>(list.size());
        for (Object item : list) {
            frames.add(item);
        }
        return frames.iterator();
    }

    static Object toChildInvokeArg(final Object raw) {
        return toChildInvokeArg(raw, null);
    }

    /**
     * Core {@code SubWorkflowComponent} reads {@code {inputs, config}}; child
     * start wants top-level {@code query}. Flatten Studio
     * {@code systemFields.query} into that envelope.
     *
     * @param raw vertex invoke arg
     * @param session caller node session (parent globals snapshot)
     * @return arg passed to materialized child
     */
    static Object toChildInvokeArg(final Object raw, final NodeSessionApi session) {
        if (!(raw instanceof Map<?, ?> m)) {
            return raw;
        }
        if (m.containsKey("inputs") || m.containsKey("config")) {
            final Map<String, Object> envelope = copyMap(m);
            envelope.put("inputs", flattenChildStartInputs(m.get("inputs"), session));
            return envelope;
        }
        return flattenChildStartInputs(raw, session);
    }

    /**
     * Align Python {@code SubWorkflow._prepare_child_inputs}: spread
     * {@code userFields}/{@code memory} onto the child start bag and promote
     * nested {@code query}.
     *
     * <p>Child start binds {@code ${last_user_input}} at top level; Studio
     * composite resolves it under {@code userFields} — flatten or it stays
     * empty.
     *
     * @param raw vertex-resolved inputs
     * @return map with top-level {@code query} / user field keys when found
     */
    static Map<String, Object> flattenChildStartInputs(final Object raw) {
        return flattenChildStartInputs(raw, null);
    }

    /**
     * Align Python {@code SubWorkflow._prepare_child_inputs}: spread
     * {@code userFields}/{@code memory} onto the child start bag, promote
     * nested {@code query}, and fold both into the child {@code global_variables}
     * / {@code _REQUEST} view (Python {@code _build_invoke_params}).
     *
     * <p>The fold is what lets the child Start seed {@code memory} from the
     * parent's session memory: Python computes {@code user_input_memory} from
     * {@code inputs.global_variables} ({@code memory_fields} then {@code user_fields}),
     * which override both the {@code preDefinedFields} defaults and Redis values.
     * Without it a child such as YangwenPaymentCardWorkflow falls back to its
     * {@code payer} default ({@code 换个付款卡}) instead of the parent value.</p>
     *
     * @param raw vertex-resolved inputs
     * @param session caller node session (nullable; parent {@code global_variables} / {@code _request})
     * @return map with top-level {@code query} / user field keys / child globals when found
     */
    static Map<String, Object> flattenChildStartInputs(
            final Object raw, final NodeSessionApi session) {
        final Map<String, Object> src =
                raw instanceof Map<?, ?> m ? copyMap(m) : new LinkedHashMap<>();
        final Map<String, Object> memoryFields = nestedMap(src.get("memory"));
        final Map<String, Object> userFields = nestedMap(src.get(USER_FIELDS));
        mergeNestedFields(src, "memory");
        mergeNestedFields(src, USER_FIELDS);
        final String query =
                firstNonBlank(
                        Arrays.asList(
                                src.get("query"),
                                nestedQuery(src, "systemFields"),
                                nestedQuery(src, USER_FIELDS)));
        if (!query.isEmpty()) {
            src.put("query", query);
        }
        foldChildGlobalVariables(src, session, memoryFields, userFields);
        return src;
    }

    /**
     * Python {@code SubWorkflow._build_invoke_params}: {@code global_variables}
     * starts from the caller's globals, then {@code memory} and {@code userFields}
     * override it; the caller's {@code userId} is preserved.
     *
     * <p>{@code _prepare_child_inputs} additionally exposes the same map as
     * {@code _REQUEST}, so the child Start's request-env merge sees it.</p>
     *
     * @param src mutable child invoke bag
     * @param session caller node session (nullable)
     * @param memoryFields parent composite {@code memory} mapping
     * @param userFields parent composite {@code userFields} mapping
     */
    private static void foldChildGlobalVariables(
            final Map<String, Object> src,
            final NodeSessionApi session,
            final Map<String, Object> memoryFields,
            final Map<String, Object> userFields) {
        final Map<String, Object> globals = new LinkedHashMap<>();
        if (session != null) {
            try {
                Object fromState = session.getGlobalState("global_variables");
                if (fromState instanceof Map<?, ?> stateMap) {
                    stateMap.forEach((k, v) -> globals.put(String.valueOf(k), v));
                }
            } catch (NullPointerException | ClassCastException | IllegalStateException
                    | IllegalArgumentException | IndexOutOfBoundsException
                    | UnsupportedOperationException ignored) {
                // state access not supported by this session
            }
            globals.putAll(SubRequestScope.readRequest(session));
        }
        Object userId = globals.get("userId");
        globals.putAll(memoryFields);
        globals.putAll(userFields);
        globals.put("userId", userId == null ? "" : userId);
        src.put("global_variables", globals);
        src.put(SubRequestScope.REQUEST_KEY_ALT, globals);
        src.put(SubRequestScope.REQUEST_KEY, globals);
    }

    private static Map<String, Object> nestedMap(final Object value) {
        return value instanceof Map<?, ?> m ? copyMap(m) : new LinkedHashMap<>();
    }

    /**
     * Copy nested map entries onto {@code src} (Python {@code **user_fields}).
     * Does not overwrite an existing top-level {@code query}.
     *
     * @param src mutable child invoke bag
     * @param key nested key ({@code userFields} / {@code memory})
     */
    private static void mergeNestedFields(
            final Map<String, Object> src, final String key) {
        final Object nested = src.get(key);
        if (!(nested instanceof Map<?, ?> raw)) {
            return;
        }
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() == null) {
                continue;
            }
            final String field = String.valueOf(e.getKey());
            if (field.isBlank()) {
                continue;
            }
            if (skipExistingQuery(src, field)) {
                continue;
            }
            src.put(field, e.getValue());
        }
    }

    /**
     * Whether to skip spreading a nested {@code query} that would clobber
     * a non-blank top-level {@code query}.
     *
     * @param src child invoke bag
     * @param field nested field id
     * @return true when nested query must not overwrite
     */
    private static boolean skipExistingQuery(
            final Map<String, Object> src, final String field) {
        if (!"query".equals(field)) {
            return false;
        }
        final Object existing = src.get("query");
        return existing != null && !stringify(existing).isEmpty();
    }

    /**
     * Query slot inside a nested fields map.
     *
     * @param src parent map
     * @param key nested key
     * @return query or empty
     */
    private static String nestedQuery(
            final Map<String, Object> src, final String key) {
        final Object nested = src.get(key);
        if (!(nested instanceof Map<?, ?> m)) {
            return "";
        }
        return stringify(m.get("query"));
    }

    /**
     * Prefer a string; if the value is a nested map, read alias keys one level.
     *
     * @param v raw field
     * @return text or empty
     */
    private static String scalarText(Object v) {
        if (v instanceof Map<?, ?> nested) {
            return contentFromChunk(nested);
        }
        return stringify(v);
    }

    /**
     * Wrap a non-map child result as the parent-facing envelope.
     *
     * @param raw scalar or null
     * @return envelope map
     */
    private static Map<String, Object> envelopeForScalar(Object raw) {
        String content = stringify(raw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("responseContent", content);
        out.put("answer", content);
        out.put("result", content);
        ensureUserFieldsResponseContent(out, content);
        return out;
    }

    /**
     * Copy a child result map.
     *
     * @param m source
     * @return mutable copy
     */
    private static Map<String, Object> copyMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * Read a nested {@code userFields} / {@code user_fields} string.
     *
     * @param out child map
     * @param key nested key
     * @return value or empty
     */
    private static String nestedUserField(Map<String, Object> out, String key) {
        Object uf = out.get(USER_FIELDS);
        if (!(uf instanceof Map<?, ?>)) {
            uf = out.get("user_fields");
        }
        if (!(uf instanceof Map<?, ?> m)) {
            return "";
        }
        return stringify(m.get(key));
    }

    /**
     * Last stream chunk content (Python {@code _parse_normal_child_invoke_result} + Studio
     * {@code data}/{@code payload} nesting).
     *
     * @param stream stream field
     * @return content or empty
     */
    private static String lastStreamContent(Object stream) {
        if (!(stream instanceof List<?> list) || list.isEmpty()) {
            return "";
        }
        return contentFromChunk(list.get(list.size() - 1));
    }

    /**
     * Extract answer text from a stream chunk or result map.
     *
     * <p>Supports flat {@code {answer}} and Studio {@code {index, data:{answer}}} / {@code payload}.
     *
     * @param chunk stream frame or map
     * @return content or empty
     */
    static String contentFromChunk(Object chunk) {
        if (chunk == null) {
            return "";
        }
        if (!(chunk instanceof Map<?, ?> m)) {
            return stringify(chunk);
        }
        Map<String, Object> map = copyMap(m);
        String top = firstNonBlank(Arrays.asList(
                map.get("answer"),
                map.get("result"),
                map.get("responseContent"),
                map.get("response"),
                nestedUserField(map, "answer"),
                nestedUserField(map, "result"),
                nestedUserField(map, "responseContent")));
        if (!top.isEmpty()) {
            return top;
        }
        Object nested = map.get("data");
        if (nested == null) {
            nested = map.get("payload");
        }
        if (!(nested instanceof Map<?, ?> dm)) {
            return "";
        }
        Map<String, Object> data = copyMap(dm);
        return firstNonBlank(Arrays.asList(
                data.get("answer"),
                data.get("result"),
                data.get("responseContent"),
                data.get("response"),
                nestedUserField(data, "answer"),
                nestedUserField(data, "result"),
                nestedUserField(data, "responseContent")));
    }

    /**
     * Ensure Studio refs like {@code ${node.userFields.responseContent}}
     * resolve on scalar envelopes.
     *
     * @param out parent-facing map
     * @param content promoted text
     */
    private static void ensureUserFieldsResponseContent(
            final Map<String, Object> out, final String content) {
        mergeParentUserFields(out, content);
    }

    /**
     * Put {@code key} when missing or blank.
     *
     * @param out target
     * @param key key
     * @param content fallback
     */
    private static void putIfBlank(Map<String, Object> out, String key, String content) {
        if (stringify(out.get(key)).isEmpty()) {
            out.put(key, content);
        }
    }

    /**
     * First non-blank string among values.
     *
     * @param values candidate values
     * @return first non-blank or empty
     */
    private static String firstNonBlank(List<?> values) {
        if (values == null) {
            return "";
        }
        for (Object v : values) {
            String s = stringify(v);
            if (!s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    /**
     * Stringify a value; null becomes empty.
     *
     * @param o value
     * @return string
     */
    private static String stringify(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * Forwards stream frames then yields the final parent-facing package (Python parity).
     *
     * @since 0.1.2
     */
    private static final class ParentResultIterator implements Iterator<Object> {
        private final Iterator<Object> source;
        private final Object finalPackage;
        private boolean finalEmitted;

        /**
         * ParentResultIterator.
         *
         * @param source stream frames
         * @param finalPackage wrapped invoke bag with responseContent
         */
        private ParentResultIterator(Iterator<Object> source, Object finalPackage) {
            this.source = source;
            this.finalPackage = finalPackage;
        }

        @Override
        public boolean hasNext() {
            if (source.hasNext()) {
                return true;
            }
            return !finalEmitted && hasParentFacingContent(finalPackage);
        }

        @Override
        public Object next() {
            if (source.hasNext()) {
                return wrapParentFacingResult(source.next());
            }
            if (!finalEmitted && hasParentFacingContent(finalPackage)) {
                finalEmitted = true;
                return finalPackage;
            }
            throw new NoSuchElementException("ParentResultIterator exhausted");
        }

        /**
         * Whether the package exposes non-blank responseContent for parent refs.
         *
         * @param packageObj wrapped bag
         * @return true when parent can read content
         */
        private static boolean hasParentFacingContent(Object packageObj) {
            if (!(packageObj instanceof Map<?, ?> m)) {
                return false;
            }
            return !stringify(m.get("responseContent")).isEmpty();
        }
    }
}
