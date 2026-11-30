/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.core.workflow.components.flow.SubWorkflowComponent;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.StudioStreamFrames;
import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;
import com.openjiuwen.studio.dsl.adapter.control.SubInteractiveSupport;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.exec.RuntimeSessionBridge;
import com.openjiuwen.studio.dsl.exec.WorkflowAssemblyBridge;
import com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException;
import com.openjiuwen.studio.dsl.flowsubworkflow.FlowSubWorkflowConfig;
import com.openjiuwen.studio.dsl.flowsubworkflow.FlowSubWorkflowEngine;
import com.openjiuwen.studio.dsl.flowsubworkflow.SubWorkflowException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.util.DeepCopies;
import com.openjiuwen.studio.dsl.util.SanitizeMessage;
import com.openjiuwen.studio.dsl.util.SessionStateIsolator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Public sub-workflow node.
 *
 * @since 0.1.1
 */
public final class FlowSubWorkflowNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.subWorkflow";

    private final Map<String, Object> configs;
    private final List<ComponentExecutable> childExec;
    private final int depth;
    private final StudioSubWorkflowAssembler.AssembledSub assembled;
    private final NodeBuildContext childCtx;
    private final FlowSubWorkflowEngine engine;

    public FlowSubWorkflowNode(
            String nodeId,
            Map<String, Object> configs,
            StudioSubWorkflowAssembler.AssembledSub assembled,
            NodeBuildContext childCtx,
            FlowSubWorkflowEngine engine) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        this.assembled = assembled;
        this.childExec = assembled == null || assembled.orderedExecutables() == null
                ? List.of()
                : List.copyOf(assembled.orderedExecutables());
        this.depth = childCtx == null ? 0 : childCtx.nestingDepth();
        this.childCtx = childCtx;
        this.engine = engine == null
                ? new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs(nodeId, this.configs))
                : engine;
    }

        /**
         * Exposed for tests / hosts that need the core SubWorkflowComponent.
         *
         * @return result
         * @since 0.1.0
         */
        public SubWorkflowComponent coreComponent() {
            return assembled.component();
        }

        /**
         * Python {@code SubWorkflow} engine.
         *
         * @return result
         * @since 0.1.0
         */
        public FlowSubWorkflowEngine engine() {
            return engine;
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
            // FEAT-031 problem 15: reject at invoke (not ctor) so hosts can start; surface NESTING_DEPTH_EXCEEDED.
            NodeBuildContext.requireChildWithinLimit(childCtx, nodeId, IR_TYPE);
            return SessionStateIsolator.runIsolated(
                    session, () -> invokeChild(inputs, session, context));
        }

        /**
         * Python {@code SubWorkflow.reset} — status back to START (rarely hit: NO_RETRY_TYPES).
         */
        @Override
        protected void resetForRetry() {
            engine.reset();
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
            NodeBuildContext.requireChildWithinLimit(childCtx, nodeId, IR_TYPE);
            return SessionStateIsolator.runIsolated(
                    session, () -> streamChild(asMap(inputs), session, context, inputs));
        }

        private NodePayload invokeChild(
                Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
            Object prepared =
                    engine.prepareChildInputs(inputs, session, context,
                            new FlowSubWorkflowEngine.ChildResumeOpts(inputs, depth, false));
            // Studio resume helpers (InteractiveInput raw_inputs) when Engine returned a map envelope
            Object payload = prepared instanceof InteractiveInput
                    ? prepared
                    : SubInteractiveSupport.prepareChildPayload(
                            prepared instanceof Map<?, ?> pm ? castPrepared(pm) : inputs, session, inputs);
            if (payload instanceof InteractiveInput) {
                engine.nodeState()
                        .setStatus(
                                com.openjiuwen.studio.dsl.flowsubworkflow.SubWorkflowExecutionStatus
                                        .USER_INTERACT);
            }
            Map<String, Object> parentSnap = engine.enterRequestScope(session, prepared instanceof Map<?, ?>
                    ? castPrepared((Map<?, ?>) prepared)
                    : inputs);
            try {
                Map<String, Object> dictInputs =
                        prepared instanceof Map<?, ?> pm ? castPrepared(pm) : DeepCopies.map(inputs);
                if (canUseCoreSubWorkflow(session) || forceCore(configs)) {
                    return invokeViaCore(payload, dictInputs, session, context);
                }
                return invokeLinear(SubInteractiveSupport.unwrapForLinear(payload, dictInputs), session, context);
            } finally {
                engine.exitRequestScope(session, parentSnap);
            }
        }

        private static Map<String, Object> castPrepared(Map<?, ?> pm) {
            Map<String, Object> out = new LinkedHashMap<>();
            pm.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }

        private NodePayload invokeViaCore(
                Object payload, Map<String, Object> prepared, NodeSessionApi session, ModelContext context) {
            Map<String, Object> seed = userFieldsOf(prepared);
            assembled.frame().set(new LinkedHashMap<>(seed));
            NodeSessionApi coreSession = ensureSession(session, nodeId);
            Map<String, Object> wrapped = new LinkedHashMap<>();
            Object childInputs = payload instanceof Map<?, ?> pm && pm.get("__studio_child_inputs__") != null
                    ? pm.get("__studio_child_inputs__")
                    : (payload instanceof InteractiveInput ? payload : userFieldsOf(prepared));
            wrapped.put(Constant.INPUTS_KEY, childInputs);
            wrapped.put(Constant.CONFIG_KEY, Map.of());
            try {
                @SuppressWarnings({"rawtypes", "unchecked"})
                com.openjiuwen.core.graph.Executable subExec = assembled.component().toExecutable();
                // core 0.1.17 createSubWorkflowSession 对非 runtime inner 新建空 state（issue
                // #203 分叉二）—— 经 RuntimeSessionBridge 活共享 caller bucket 并保留 executable 前缀
                Object raw = subExec.onInvoke(wrapped,
                        RuntimeSessionBridge.of(coreSession != null ? coreSession.getInner() : null), context);
                Map<String, Object> done = new LinkedHashMap<>(assembled.frame().get() == null
                        ? Map.of()
                        : assembled.frame().get());
                mergeCoreResult(done, raw);
                NodePayload fromRaw = processCoreRawMap(done, raw).orElse(null);
                if (fromRaw != null) {
                    return fromRaw;
                }
                if (engine.stillInterrupted(done, coreSession) || engine.stillInterrupted(done, session)) {
                    return interruptPayload(done);
                }
                return successPayload(done, session);
            } catch (SubWorkflowException e) {
                engine.setLastChildCompleted(false);
                throw wrapChildFailure(e, "child failed: ");
            } catch (WorkflowAbortException e) {
                engine.setLastChildCompleted(false);
                throw e;
            } catch (RuntimeException e) {
                if (isGraphInterrupt(e)) {
                    Map<String, Object> hang = new LinkedHashMap<>(
                            assembled.frame().get() == null ? Map.of() : assembled.frame().get());
                    engine.markGraphInterrupt(
                            String.valueOf(hang.getOrDefault("answer", "")), hang);
                    engine.traceInterruptMarker(
                            session, String.valueOf(hang.getOrDefault("answer", "")), hang);
                    return interruptPayload(hang);
                }
                engine.setLastChildCompleted(false);
                throw wrapChildFailure(e, "child failed: ");
            }
        }

        private Optional<NodePayload> processCoreRawMap(Map<String, Object> done, Object raw) {
            if (!(raw instanceof Map<?, ?> rm)) {
                return Optional.empty();
            }
            Map<String, Object> rawMap = new LinkedHashMap<>();
            rm.forEach((k, v) -> rawMap.put(String.valueOf(k), v));
            if (rawMap.containsKey("error_code") && rawMap.containsKey("error_message")) {
                throw SubWorkflowException.executionError(
                        String.valueOf(rawMap.getOrDefault("error_message", "Unknown error")));
            }
            OptionalInteraction interaction = findInteraction(rawMap);
            if (interaction.present) {
                return Optional.of(interruptPayload(done));
            }
            FlowSubWorkflowEngine.ParsedChildResult parsed = engine.parseNormalChildInvokeResult(rawMap);
            if (parsed.responseContent() != null && !parsed.responseContent().isEmpty()) {
                done.putIfAbsent("answer", parsed.responseContent());
                done.putIfAbsent("result", parsed.responseContent());
            }
            if (parsed.userFields() != null && !parsed.userFields().isEmpty()) {
                done.putAll(parsed.userFields());
            }
            return Optional.empty();
        }

        private NodePayload invokeLinear(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
            Map<String, Object> current = DeepCopies.map(inputs);
            try {
                for (ComponentExecutable exec : childExec) {
                    Object out = exec.invoke(current, session, context);
                    Map<String, Object> produced = new LinkedHashMap<>();
                    if (out instanceof Map<?, ?> m) {
                        m.forEach((k, v) -> produced.put(String.valueOf(k), v));
                    }
                    current =
                            DeepCopies.map(
                                    WorkflowAssemblyBridge.mergeLinearStep(
                                            current,
                                            produced,
                                            childCtx == null ? null : childCtx.variableScope()));
                    Map<String, Object> childUf = userFieldsOf(current);
                    if (engine.stillInterrupted(childUf, session)) {
                        return interruptPayload(childUf);
                    }
                }
                return successPayload(userFieldsOf(current), session);
            } catch (NodeExecutionException e) {
                engine.setLastChildCompleted(false);
                throw wrapChildFailure(e, "child failed: ");
            } catch (WorkflowAbortException e) {
                engine.setLastChildCompleted(false);
                throw e;
            } catch (RuntimeException e) {
                if (isGraphInterrupt(e)) {
                    engine.markGraphInterrupt("", Map.of());
                    engine.traceInterruptMarker(session, "", Map.of());
                    return interruptPayload(new LinkedHashMap<>());
                }
                engine.setLastChildCompleted(false);
                throw wrapChildFailure(e, "child failed: ");
            }
        }

        private NodePayload successPayload(Map<String, Object> childUf, NodeSessionApi session) {
            Map<String, Object> python = engine.packageStudioSuccess(childUf, depth, session);
            return NodePayload.ofFields(python);
        }

        private static final class OptionalInteraction {
            final boolean present;

            OptionalInteraction(boolean present) {
                this.present = present;
            }
        }

        private OptionalInteraction findInteraction(Map<String, Object> rawMap) {
            return new OptionalInteraction(engine.findInteractionChunkInChildResult(rawMap).isPresent());
        }
        private Iterator<Object> streamChild(
                Map<String, Object> inputs,
                NodeSessionApi session,
                ModelContext context,
                Object originalInputs) {
            Object prepared =
                    engine.prepareChildInputs(inputs, session, context,
                            new FlowSubWorkflowEngine.ChildResumeOpts(originalInputs, depth, false));
            Object payload = prepared instanceof InteractiveInput
                    ? prepared
                    : SubInteractiveSupport.prepareChildPayload(
                            prepared instanceof Map<?, ?> pm ? castPrepared(pm) : inputs,
                            session,
                            originalInputs);
            Map<String, Object> dictInputs =
                    prepared instanceof Map<?, ?> pm ? castPrepared(pm) : DeepCopies.map(inputs);
            Map<String, Object> parentSnap = engine.enterRequestScope(session, dictInputs);
            try {
                if (canUseCoreSubWorkflow(session) || forceCore(configs)) {
                    return streamViaCore(payload, dictInputs, session, context);
                }
                return streamLinear(SubInteractiveSupport.unwrapForLinear(payload, dictInputs), session, context);
            } finally {
                engine.exitRequestScope(session, parentSnap);
            }
        }

        private Iterator<Object> streamViaCore(
                Object payload, Map<String, Object> prepared, NodeSessionApi session, ModelContext context) {
            List<Object> frames = new ArrayList<>();
            assembled.frame().set(new LinkedHashMap<>(userFieldsOf(prepared)));
            NodeSessionApi coreSession = ensureSession(session, nodeId);
            Map<String, Object> wrapped = wrapCoreStreamInputs(payload, prepared);
            try {
                int index = drainCoreStream(frames, wrapped, coreSession, context, session);
                Map<String, Object> done = new LinkedHashMap<>(
                        assembled.frame().get() == null ? Map.of() : assembled.frame().get());
                appendCoreStreamTail(frames, done, index, session, coreSession);
            } catch (WorkflowAbortException e) {
                throw e;
            } catch (NullPointerException | ClassCastException
                | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
                return onCoreStreamSoftInterrupt(e, frames);
            }
            return frames.iterator();
        }

        private static Map<String, Object> wrapCoreStreamInputs(Object payload, Map<String, Object> prepared) {
            Map<String, Object> wrapped = new LinkedHashMap<>();
            Object childInputs = payload instanceof Map<?, ?> pm && pm.get("__studio_child_inputs__") != null
                    ? pm.get("__studio_child_inputs__")
                    : (payload instanceof InteractiveInput ? payload : userFieldsOf(prepared));
            wrapped.put(Constant.INPUTS_KEY, childInputs);
            wrapped.put(Constant.CONFIG_KEY, Map.of());
            return wrapped;
        }

        private int drainCoreStream(
                List<Object> frames,
                Map<String, Object> wrapped,
                NodeSessionApi coreSession,
                ModelContext context,
                NodeSessionApi session) {
            int index = 0;
            @SuppressWarnings({"rawtypes", "unchecked"})
                com.openjiuwen.core.graph.Executable subExec = assembled.component().toExecutable();
            // core 0.1.17 streamSubWorkflow 走同一 createSubWorkflowSession（issue #203
            // 分叉二）—— 与 invokeViaCore 对称，经桥活共享 caller bucket
            Iterator<Object> it = subExec.onStream(
                    wrapped,
                    RuntimeSessionBridge.of(coreSession != null ? coreSession.getInner() : null),
                    context);
            while (it != null && it.hasNext()) {
                Object tagged = tagSubFrame(toStudioFrame(it.next(), index), index++);
                FlowSubWorkflowEngine.StreamChunkAction action = engine.processStreamChunk(tagged);
                if (action.kind() == FlowSubWorkflowEngine.StreamChunkAction.Kind.SKIP
                        && tagged instanceof Map<?, ?> tm) {
                    String t = String.valueOf(tm.get("type"));
                    if ("start".equals(t) || "workflow_start".equals(t)) {
                        continue;
                    }
                }
                frames.add(tagged);
                writeFrame(session, tagged);
            }
            return index;
        }

        private Iterator<Object> onCoreStreamSoftInterrupt(RuntimeException e, List<Object> frames) {
            if (!isGraphInterrupt(e)) {
                String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw new NodeExecutionException(
                        nodeId,
                        "jiuwen.subWorkflow",
                        NodeCauseCode.NODE_INVOKE_FAILED,
                        "child stream failed: " + SanitizeMessage.sanitize(raw),
                        e);
            }
            int index = frames.size();
            Map<String, Object> hang = new LinkedHashMap<>(
                    assembled.frame().get() == null ? Map.of() : assembled.frame().get());
            frames.add(buildInteractFrame(index, hang));
            return frames.iterator();
        }

        private void appendCoreStreamTail(
                List<Object> frames, Map<String, Object> done, int index,
                NodeSessionApi session, NodeSessionApi coreSession) {
            if (engine.stillInterrupted(done, coreSession) || engine.stillInterrupted(done, session)) {
                Map<String, Object> interact = buildInteractFrame(index, done);
                frames.add(interact);
                writeFrame(session, interact);
                return;
            }
            if (frames.isEmpty() || !hasWorkflowEnd(frames)) {
                Map<String, Object> python = engine.packageStudioSuccess(done, depth, session);
                @SuppressWarnings("unchecked")
                Map<String, Object> uf = python.get(FlowSubWorkflowEngine.USER_FIELDS) instanceof Map<?, ?>
                        ? (Map<String, Object>) python.get(FlowSubWorkflowEngine.USER_FIELDS)
                        : done;
                frames.add(workflowEndFrame(uf, index));
                writeFrame(session, frames.get(frames.size() - 1));
            }
        }

        private static Map<String, Object> buildInteractFrame(int index, Map<String, Object> uf) {
            Map<String, Object> interactData = new LinkedHashMap<>();
            interactData.put("should_interrupt", true);
            interactData.put("nestedWorkflowState", "user_interact");
            interactData.put("user_fields", uf);
            Map<String, Object> interact = new LinkedHashMap<>();
            interact.put("type", "user_interact");
            interact.put("index", index);
            interact.put("data", interactData);
            return interact;
        }

                private Iterator<Object> streamLinear(Map<String, Object> inputs,
                NodeSessionApi session, ModelContext context) {
            List<Object> frames = new ArrayList<>();
            Map<String, Object> current = DeepCopies.map(inputs);
            try {
                int index = streamLinearChildren(frames, current, session, context);
                if (index >= 0) {
                    Map<String, Object> python =
                            engine.packageStudioSuccess(userFieldsOf(current), depth, session);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> done = python.get(FlowSubWorkflowEngine.USER_FIELDS) instanceof Map<?, ?>
                            ? (Map<String, Object>) python.get(FlowSubWorkflowEngine.USER_FIELDS)
                            : userFieldsOf(current);
                    frames.add(workflowEndFrame(done, index));
                    writeFrame(session, frames.get(frames.size() - 1));
                }
            } catch (NodeExecutionException e) {
                String raw = e.getMessage() == null ? "" : e.getMessage();
                throw new NodeExecutionException(
                        nodeId,
                        "jiuwen.subWorkflow",
                        NodeCauseCode.NODE_INVOKE_FAILED,
                        "child stream failed: " + SanitizeMessage.sanitize(raw),
                        e);
            } catch (WorkflowAbortException e) {
                throw e;
            } catch (RuntimeException e) {
                if (isGraphInterrupt(e)) {
                    Map<String, Object> hang = interruptPayload(new LinkedHashMap<>()).toInvokeMap();
                    Map<String, Object> hangUf = hang.get("userFields") instanceof Map<?, ?>
                            ? AbstractStudioNode.asMap(hang.get("userFields"))
                            : Map.of();
                    Map<String, Object> interact = buildInteractFrame(frames.size(), hangUf);
                    frames.add(interact);
                    writeFrame(session, interact);
                    return frames.iterator();
                }
                String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw new NodeExecutionException(
                        nodeId,
                        "jiuwen.subWorkflow",
                        NodeCauseCode.NODE_INVOKE_FAILED,
                        "child stream failed: " + SanitizeMessage.sanitize(raw),
                        e);
            }
            return frames.iterator();
        }

        /**
         * Streams linear children into frames and merges state after each child.
         *
         * @param frames accumulator of stream frames
         * @param current mutable current variable map
         * @param session node session
         * @param context model context
         * @return final index, or -1 if interrupted mid-loop
         */
        private int streamLinearChildren(
                List<Object> frames, Map<String, Object> current, NodeSessionApi session, ModelContext context) {
            int index = 0;
            for (ComponentExecutable exec : childExec) {
                Iterator<Object> childStream = tryStream(exec, current, session, context);
                if (childStream != null) {
                    Object last = null;
                    while (childStream.hasNext()) {
                        last = childStream.next();
                        frames.add(tagSubFrame(last, index++));
                        writeFrame(session, last);
                    }
                    Map<String, Object> merged = mergeCurrentFromStream(current, last);
                    current.clear();
                    current.putAll(merged);
                } else {
                    Object out = exec.invoke(current, session, context);
                    if (out instanceof Map<?, ?>) {
                        Map<String, Object> mapped = DeepCopies.map(AbstractStudioNode.asMap(out));
                        current.clear();
                        current.putAll(mapped);
                    }
                    index = appendLinearInvokeFrame(frames, current, index, session);
                }

                Map<String, Object> childUf = userFieldsOf(current);
                if (engine.stillInterrupted(childUf, session)) {
                    Map<String, Object> hang = interruptPayload(childUf).toInvokeMap();
                    Map<String, Object> hangUf = hang.get("userFields") instanceof Map<?, ?>
                            ? AbstractStudioNode.asMap(hang.get("userFields"))
                            : childUf;
                    Map<String, Object> interact = buildInteractFrame(index++, hangUf);
                    frames.add(interact);
                    writeFrame(session, interact);
                    return -1;
                }
            }
            return index;
        }

        private int appendLinearInvokeFrame(
                List<Object> frames, Map<String, Object> current, int index, NodeSessionApi session) {
            int curIndex = index;
            Map<String, Object> childUf = userFieldsOf(current);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(
                    "answer",
                    String.valueOf(childUf.getOrDefault("answer", childUf.getOrDefault("result", ""))));
            data.put("user_fields", childUf);
            data.put("node_id", nodeId);
            data.put("node_type", "jiuwen.subWorkflow");
            Map<String, Object> partial = new LinkedHashMap<>();
            partial.put("type", StudioStreamFrames.PARTIAL_CONTENT);
            partial.put("index", curIndex);
            curIndex++;
            partial.put("data", data);
            frames.add(partial);
            writeFrame(session, partial);
            return curIndex;
        }

        private NodeExecutionException wrapChildFailure(RuntimeException e, String prefix) {
            String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new NodeExecutionException(
                    nodeId,
                    "jiuwen.subWorkflow",
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    prefix + SanitizeMessage.sanitize(raw),
                    errorCodeOf(e),
                    e);
        }

        /**
         * Python {@code except JiuWenBaseException: raise} — carry the child's business code across the
         * sub-workflow boundary. Walks the cause chain because module wrappers (e.g.
         * {@code AbstractStudioNode.invoke}) re-wrap with the original failure as the cause.
         *
         * @param error child failure
         * @return the first business code found, or {@link NodeExecutionException#NO_ERROR_CODE}
         */
        private static int errorCodeOf(Throwable error) {
            Throwable cur = error;
            while (cur != null) {
                if (cur instanceof SubWorkflowException sub) {
                    return sub.errorCode();
                }
                if (cur instanceof NodeExecutionException nee
                        && nee.errorCode() != NodeExecutionException.NO_ERROR_CODE) {
                    return nee.errorCode();
                }
                cur = cur.getCause();
            }
            return NodeExecutionException.NO_ERROR_CODE;
        }

        private Map<String, Object> workflowEndFrame(Map<String, Object> done, int index) {
            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put(
                    "answer",
                    String.valueOf(done.getOrDefault("answer", done.getOrDefault("result", ""))));
            endData.put("user_fields", done);
            endData.put("node_id", nodeId);
            endData.put("node_type", "jiuwen.subWorkflow");
            endData.put("is_final", true);
            Map<String, Object> endFrame = new LinkedHashMap<>();
            endFrame.put("type", StudioStreamFrames.WORKFLOW_END);
            endFrame.put("index", index);
            endFrame.put("data", endData);
            return endFrame;
        }

        private static boolean hasWorkflowEnd(List<Object> frames) {
            for (Object f : frames) {
                if (f instanceof Map<?, ?> m && StudioStreamFrames.WORKFLOW_END.equals(String.valueOf(m.get("type")))) {
            return true;
        }
            }
            return false;
        }

        private static Object toStudioFrame(Object chunk, int index) {
            if (chunk instanceof Map<?, ?>) {
            return chunk;
        }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", StudioStreamFrames.PARTIAL_CONTENT);
            frame.put("index", index);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("answer", chunk == null ? "" : String.valueOf(chunk));
            frame.put("data", data);
            return frame;
        }

        private static void mergeCoreResult(Map<String, Object> done, Object raw) {
            if (!(raw instanceof Map<?, ?> m)) {
            return;
        }
            m.forEach((k, v) -> {
                if (v != null) {
                    done.putIfAbsent(String.valueOf(k), v);
                }
            });
            Object uf = m.get("userFields");
            if (uf instanceof Map<?, ?> um) {
                um.forEach((k, v) -> done.put(String.valueOf(k), v));
            }
        }

        private static boolean canUseCoreSubWorkflow(NodeSessionApi session) {
            if (session == null) {
            return false;
        }
            try {
                return session.getInner() != null;
            } catch (RuntimeException | Error e) {
                return false;
            }
        }

        private static boolean forceCore(Map<String, Object> configs) {
            if (configs == null) {
            return false;
        }
            Object v = configs.getOrDefault("useCoreSubWorkflow", configs.get("use_core_sub_workflow"));
            return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
        }

        private static NodeSessionApi ensureSession(NodeSessionApi session, String nodeId) {
            if (session != null) {
                try {
                    if (session.getInner() != null) {
            return session;
        }
                } catch (RuntimeException | Error ignored) {
                    // mock
                }
            }
            WorkflowSession wf =
                    new WorkflowSession("studio-sub-wf", null, null, InMemoryState.create(), null);
            return new NodeSessionApi(new NodeSession(wf, nodeId == null ? "sub" : nodeId));
        }

        private static boolean isGraphInterrupt(Throwable e) {
            Throwable cur = e;
            while (cur != null) {
                if (cur instanceof GraphInterrupt) {
                    return true;
                }
                cur = cur.getCause();
            }
            return false;
        }

        /**
         * Prefer child {@code stream}; return empty iterator only when the component clearly has no
         * stream support. Other failures propagate (do not silently truncate).
         *
         * @param exec child executable
         * @param inputs stream inputs
         * @param session session
         * @param context model context
         * @return buffered stream iterator
         */
        private static Iterator<Object> tryStream(
                ComponentExecutable exec, Object inputs, NodeSessionApi session, ModelContext context) {
            try {
                Iterator<Object> it = exec.stream(inputs, session, context);
                if (it == null || !it.hasNext()) {
                    return Collections.emptyIterator();
                }
                List<Object> buf = new ArrayList<>();
                buf.add(it.next());
                while (it.hasNext()) {
                    buf.add(it.next());
                }
                return buf.iterator();
            } catch (UnsupportedOperationException e) {
                return Collections.emptyIterator();
            } catch (NullPointerException | ClassCastException
                    | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                if (msg.contains("missing required method: stream") || msg.contains("stream()")) {
                    return Collections.emptyIterator();
                }
                throw e;
            }
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> mergeCurrentFromStream(Map<String, Object> current, Object lastFrame) {
            if (!(lastFrame instanceof Map<?, ?> fm)) {
                return current;
            }
            Object data = fm.get("data");
            Map<String, Object> next = DeepCopies.map(current);
            Map<String, Object> uf = new LinkedHashMap<>(userFieldsOf(next));
            if (data instanceof Map<?, ?> dm) {
                Object nestedUf = dm.get("user_fields");
                if (nestedUf instanceof Map<?, ?> num) {
                    num.forEach((k, v) -> uf.put(String.valueOf(k), v));
                } else {
                    Object answer = dm.get("answer");
                    if (answer != null) {
                        uf.put("answer", answer);
                        uf.putIfAbsent("result", answer);
                        uf.putIfAbsent("response", answer);
                    }
                    dm.forEach((k, v) -> {
                        String key = String.valueOf(k);
                        if (!"type".equals(key) && !"index".equals(key)) {
                            uf.putIfAbsent(key, v);
                        }
                    });
                }
            }
            next.put("userFields", uf);
            return next;
        }

        private static Object tagSubFrame(Object frame, int index) {
            if (!(frame instanceof Map<?, ?> m)) {
            return frame;
        }
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            // Message/Engine frames use payload; Studio hosts / tests often read data
            if (!copy.containsKey("data") && copy.containsKey("payload")) {
                copy.put("data", copy.get("payload"));
            }
            copy.putIfAbsent("index", index);
            copy.put("is_sub", true);
            return copy;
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

        private NodePayload interruptPayload(Map<String, Object> childUf) {
            return NodePayload.userFields(engine.packageSoftHang(childUf, depth));
        }

    /**
     * isChildInterrupt.
     *
     * @param uf user fields
     * @return whether child interrupted
     */
    public static boolean isChildInterrupt(Map<String, Object> uf) {
        return new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs("", Map.of()))
                .isChildInterruptFields(uf);
    }

    /**
     * detectInterruptInSession.
     *
     * @param session session
     * @return whether interrupt detected
     */
    public static boolean detectInterruptInSession(NodeSessionApi session) {
        return new FlowSubWorkflowEngine(FlowSubWorkflowConfig.fromNodeConfigs("", Map.of()))
                .detectInterruptInSession(session);
    }
}

