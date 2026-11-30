/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.control;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.core.ConversationHistory;
import com.openjiuwen.studio.dsl.multiagent.core.HistoryEntryNormalizer;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.core.StreamDataMsg;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

/**
 * Hierarchical control agent (L2 §4.3, Python
 * {@code agent_group/hierarchical_group/control_agent.py:HierarchicalControlAgent}): the control
 * call loop, control-flow signal classification, handoff transfer, interrupt LIFO stack, selection
 * priority (handoff &gt; interrupt &gt; main agent), immediate-repeat cycle detection, per-agent
 * chat-history isolation and state save/load.
 *
 * <p>{@link #execute} has generator semantics (Python async generator → Java {@link Iterator}):
 * every stream chunk is yielded after classification, classification is skipped once the first
 * non-CONTINUE action is decided, and the loop stops on {@code selectAgent → null},
 * {@code shouldBreak}, or the {@code max_agent_calls} condition. The Java port keeps the Python
 * structure verbatim including the {@code while calls <= max} / post-loop {@code calls > max}
 * boundary (exactly {@code max + 1} agent invocations are allowed).</p>
 *
 * <p>Deliberate hardenings (documented deviations from the Python oracle): {@code
 * force_default_workflow} is initialized to {@code false} so a resumed overrun yields the proper
 * max-calls frame instead of a {@code NameError}; a failed send future aborts the loop promptly
 * with an error frame (L2 §2.3 「future 异常 + 中止」) instead of hanging until the stream
 * timeout.</p>
 *
 * @since 0.1.1
 */
public class HierarchicalControlAgent extends BaseControlAgent {
    /**
     * Sender label used for control → member dispatch (Python parity {@code "control_agent"}).
     *
     * @since 0.1.1
     */
    public static final String CONTROL_AGENT_ID = "control_agent";

    /**
     * Handoff reason literal (Python parity {@code "explicit_handoff_request"}).
     *
     * @since 0.1.1
     */
    public static final String EXPLICIT_HANDOFF_REQUEST = "explicit_handoff_request";

    private static final Logger LOG = Logger.getLogger(HierarchicalControlAgent.class.getName());

    private int currentAgentCallsCount;
    private String currentAgentId;
    private final List<String> interruptedAgents = new ArrayList<>();
    private final List<String> callAgentHistory = new ArrayList<>();
    private ConversationHistory messageContext = new ConversationHistory();

    /**
     * Python {@code __init__(agents, config, runner)} parity.
     *
     * @param agents registered agent ids
     * @param config group configuration
     * @param runner dispatch runtime
     * @since 0.1.1
     */
    public HierarchicalControlAgent(Set<String> agents, AgentGroupConfig config, StandaloneRunner runner) {
        super(agents, config, runner);
    }

    /**
     * currentAgentCallsCount.
     *
     * @return call counter
     * @since 0.1.1
     */
    public int getCurrentAgentCallsCount() {
        return currentAgentCallsCount;
    }

    /**
     * interruptedAgents.
     *
     * @return LIFO interrupt stack (tail = most recent)
     * @since 0.1.1
     */
    public List<String> getInterruptedAgents() {
        return interruptedAgents;
    }

    /**
     * callAgentHistory.
     *
     * @return agent call history (cycle-detection input)
     * @since 0.1.1
     */
    public List<String> getCallAgentHistory() {
        return callAgentHistory;
    }

    /**
     * messageContext.
     *
     * @return aggregated conversation history
     * @since 0.1.1
     */
    public ConversationHistory getMessageContext() {
        return messageContext;
    }

    /**
     * currentAgentId.
     *
     * @return last selected agent id, null before the first call
     * @since 0.1.1
     */
    public String getCurrentAgentId() {
        return currentAgentId;
    }

    @Override
    public Iterator<Message> execute(Object inputs, AgentGroupSession session, Map<String, Object> kwargs) {
        return new ControlLoopIterator(inputs, session, kwargs);
    }

    /**
     * Python {@code _handle_agent_response} parity — classifies one response message into an
     * action. The 7000 intermediate-message history update runs before the type dispatch on every
     * classified chunk.
     *
     * @param agentId the agent that produced the message
     * @param message response message
     * @param targetInfo mutable map receiving {@code agent_id} on a valid handoff
     * @return classification outcome
     * @since 0.1.1
     */
    public ActionResult handleAgentResponse(String agentId, Message message, Map<String, Object> targetInfo) {
        if (message == null) {
            return ActionResult.continueAction();
        }
        StreamData data = message.getData();
        if (data != null && data.getCode() == StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue()) {
            updateMessageContext(message);
        }
        if (message.getType() == MemberMessageType.HANDOFF) {
            Optional<String> target = extractHandoffTarget(message);
            if (target.isPresent() && agents.contains(target.get())) {
                LOG.info(() -> "Handoff from " + agentId + " to " + target.get());
                targetInfo.put("agent_id", target.get());
                return new ActionResult(ExecutionAction.HANDOFF, false);
            }
            LOG.warning(() -> "Invalid handoff target: " + target.orElse(null));
            return new ActionResult(ExecutionAction.ERROR, true);
        }
        if (message.getType() == MemberMessageType.INTERRUPT) {
            LOG.info(() -> "Agent " + agentId + " requested interrupt");
            handleInterrupt(agentId);
            return new ActionResult(ExecutionAction.INTERRUPT, true);
        }
        if (message.getType() == MemberMessageType.ERROR) {
            String detail = null;
            if (data != null && data.getData() instanceof Map<?, ?> inner && inner.get("message") != null) {
                detail = String.valueOf(inner.get("message"));
            }
            final String errorDetail = detail;
            LOG.severe(() -> "Agent " + agentId + " returned error: message=" + errorDetail + ", raw=" + data);
            return new ActionResult(ExecutionAction.ERROR, true);
        }
        if (message.getType() == MemberMessageType.STREAM && data != null
                && data.getCode() == StreamCode.CONTROLLER_FINISH_MESSAGE.getValue()) {
            LOG.info(() -> "Agent " + agentId + " finished control");
            taskEnd = true;
            return new ActionResult(ExecutionAction.FINISH, true);
        }
        return ActionResult.continueAction();
    }

    /**
     * Python {@code prepare_handoff_inputs} parity — writes the handoff context into the current
     * inputs for the next selection round.
     *
     * @param targetAgent target agent id
     * @param currentInputs current dispatch inputs (mutated in place)
     * @param fromAgent handoff source agent id
     * @return the (mutated) current inputs
     * @since 0.1.1
     */
    public Map<String, Object> prepareHandoffInputs(String targetAgent, Map<String, Object> currentInputs,
            String fromAgent) {
        if (targetAgent == null || targetAgent.isBlank()) {
            LOG.warning("No target agent found in handoff response");
            return currentInputs;
        }
        Map<String, Object> handoffContext = new LinkedHashMap<>();
        handoffContext.put("to_agent", targetAgent);
        handoffContext.put("from_agent", fromAgent);
        handoffContext.put("reason", EXPLICIT_HANDOFF_REQUEST);
        currentInputs.put("handoff_context", handoffContext);
        return currentInputs;
    }

    /**
     * Python {@code select_agent} parity — selection priority: ① handoff context (consumed on
     * selection, i.e. removed from the inputs to avoid a repeat transfer in the same round);
     * ② interrupt stack LIFO (popped before the membership check, mirroring the oracle);
     * ③ main agent fallback; ④ null.
     *
     * @param inputs current dispatch inputs
     * @return next agent id or null
     * @since 0.1.1
     */
    @Override
    public String selectAgent(Map<String, Object> inputs) {
        if (inputs != null && inputs.containsKey("handoff_context")) {
            Object context = inputs.get("handoff_context");
            String target = context instanceof Map<?, ?> handoffContext && handoffContext.get("to_agent") != null
                    ? String.valueOf(handoffContext.get("to_agent")) : null;
            if (target != null && agents.contains(target)) {
                LOG.info(() -> "Selected agent from handoff context: " + target);
                inputs.remove("handoff_context");
                return target;
            }
        }
        if (!interruptedAgents.isEmpty()) {
            String recentInterruptedAgent = interruptedAgents.remove(interruptedAgents.size() - 1);
            if (agents.contains(recentInterruptedAgent)) {
                LOG.info(() -> "Resuming interrupted agent: " + recentInterruptedAgent);
                return recentInterruptedAgent;
            }
        }
        AgentConfig mainAgent = config.getMainAgent();
        String mainAgentId = mainAgent == null ? null : mainAgent.getId();
        if (mainAgentId != null && agents.contains(mainAgentId)) {
            LOG.info(() -> "Selected main agent: " + mainAgentId);
            return mainAgentId;
        }
        LOG.warning("No available agents found");
        return null;
    }

    /**
     * Python {@code _select_agent_with_cycle_check} parity — over the limit, cycle detection
     * either forces the main agent (with {@code force_default_workflow}) or terminates.
     *
     * @param currentInputs current dispatch inputs
     * @return selection outcome
     * @since 0.1.1
     */
    public AgentSelection selectWithCycleCheck(Map<String, Object> currentInputs) {
        if (currentAgentCallsCount > config.getMaxAgentCalls()) {
            if (detectCycle()) {
                LOG.warning("Cyclic repeated calls, call chain: " + callAgentHistory);
                return new AgentSelection(config.getMainAgent().getId(), true);
            }
            return new AgentSelection(null, false);
        }
        return new AgentSelection(selectAgent(currentInputs), false);
    }

    /**
     * Python {@code _detect_cycle} parity — immediate-repeat tail substring detection over the
     * call history: for every sub length 1..n/2 the tail block must equal its immediately
     * preceding block. Non-adjacent repeats are not detected (L2 D7).
     *
     * @return true when a cycle is detected
     * @since 0.1.1
     */
    public boolean detectCycle() {
        int historyLen = callAgentHistory.size();
        if (historyLen < 2) {
            return false;
        }
        for (int subLen = 1; subLen <= historyLen / 2; subLen++) {
            List<String> tail = callAgentHistory.subList(historyLen - subLen, historyLen);
            List<String> previous = callAgentHistory.subList(historyLen - 2 * subLen, historyLen - subLen);
            if (previous.equals(tail)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code get_state} parity — call count + interrupt stack into a fresh group state.
     * The count is carried in-memory for the same-instance {@link #loadState} resume and is also
     * snapshotted by {@code AgentGroupState#saveAgentGroupState} (L2 §4.6), so a persisted and
     * resumed conversation keeps its consumed budget.
     *
     * @return control-agent state
     * @since 0.1.1
     */
    public AgentGroupState getState() {
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentCallsCount(currentAgentCallsCount);
        state.setInterruptedAgents(new ArrayList<>(interruptedAgents));
        state.setCurrentAgentId(currentAgentId);
        return state;
    }

    /**
     * Python {@code load_state} parity — restores call count + interrupt stack (call history and
     * message context are not persisted, mirroring the oracle).
     *
     * @param state group state to restore from
     * @since 0.1.1
     */
    public void loadState(AgentGroupState state) {
        currentAgentCallsCount = state == null ? 0 : state.getCurrentAgentCallsCount();
        interruptedAgents.clear();
        if (state != null && state.getInterruptedAgents() != null) {
            interruptedAgents.addAll(state.getInterruptedAgents());
        }
        currentAgentId = state == null ? null : state.getCurrentAgentId();
    }

    /**
     * Python {@code reset_execution_state} parity.
     *
     * @since 0.1.1
     */
    public void resetExecutionState() {
        currentAgentCallsCount = 0;
        interruptedAgents.clear();
    }

    /**
     * Python {@code update_message_context} parity — replaces the producing agent's history
     * segment with the intermediate message's {@code answer} list and writes the full aggregated
     * history back into the message payload. The removal is unconditional, mirroring the oracle:
     * the filter key is {@code answer[0].agent_id} even when it is null (an untagged first entry
     * purges every untagged segment, keeping only agent-tagged ones).
     *
     * @param message intermediate message ({@code data.data["answer"]} = list of history maps)
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public void updateMessageContext(Message message) {
        if (message.getData() == null || !(message.getData().getData() instanceof Map)) {
            LOG.warning("chat_history is empty, skipping update");
            return;
        }
        Map<String, Object> payload = (Map<String, Object>) message.getData().getData();
        Object answer = payload.get("answer");
        if (!(answer instanceof List<?> chatHistory) || chatHistory.isEmpty()) {
            LOG.warning("chat_history is empty, skipping update");
            return;
        }
        String agentId = extractAgentId(chatHistory.get(0)).orElse(null);
        List<Map<String, Object>> chat = new ArrayList<>();
        for (Object item : chatHistory) {
            if (item instanceof Map<?, ?> map) {
                chat.add(asStringMap(map));
            }
        }
        // unconditional: with an untagged first entry agentId is null and null-tagged segments
        // are purged too, exactly like the oracle's getattr(msg, "agent_id", None) != agent_id
        messageContext.getMsgs().removeIf(entry -> Objects.equals(entry.get("agent_id"), agentId));
        messageContext.addMessages(chat);
        payload.put("answer", new ArrayList<>(messageContext.getMsgs()));
    }

    /**
     * Python {@code _prepare_agent_inputs} parity — injects the target agent's filtered history
     * and the transient {@code force_default_workflow} flag into {@code
     * runtime_context.agent_workflow_context} (best-effort when the context is missing — the
     * Python oracle would raise, this port logs and continues so the group is usable without a
     * serve-layer context).
     *
     * @param currentInputs current dispatch inputs
     * @param agentId target agent id
     * @param forceDefault force-default-workflow flag
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public void prepareAgentInputs(Map<String, Object> currentInputs, String agentId, boolean forceDefault) {
        List<Map<String, Object>> selected = new ArrayList<>();
        for (Map<String, Object> entry : messageContext.getMsgs()) {
            if (agentId != null && agentId.equals(entry.get("agent_id"))) {
                selected.add(entry);
            }
        }
        if (currentInputs == null || !(currentInputs.get("runtime_context") instanceof Map)) {
            LOG.fine("runtime_context missing, skip chat history injection for " + agentId);
            return;
        }
        Map<String, Object> runtimeContext = (Map<String, Object>) currentInputs.get("runtime_context");
        if (!(runtimeContext.get("agent_workflow_context") instanceof Map)) {
            LOG.fine("agent_workflow_context missing, skip chat history injection for " + agentId);
            return;
        }
        Map<String, Object> agentWorkflowContext =
                (Map<String, Object>) runtimeContext.get("agent_workflow_context");
        agentWorkflowContext.put("workflow_chat_history", new ConversationHistory(selected));
        agentWorkflowContext.put("force_default_workflow", forceDefault);
    }

    private void handleInterrupt(String agentId) {
        if (interruptedAgents.contains(agentId)) {
            interruptedAgents.remove(agentId);
        }
        interruptedAgents.add(agentId);
        currentAgentCallsCount--;
        LOG.info(() -> "Agent " + agentId + " interrupted, calls rolled back to " + currentAgentCallsCount);
    }

    private Optional<String> extractHandoffTarget(Message message) {
        if (message.getData() != null && message.getData().getData() instanceof Map<?, ?> payload
                && payload.get("target_agent") instanceof Map<?, ?> targetAgent) {
            Object id = targetAgent.get("id");
            return id == null ? Optional.empty() : Optional.of(String.valueOf(id));
        }
        return Optional.empty();
    }

    private void initMessageContext(Map<String, Object> currentInputs) {
        messageContext.addMessages(readWorkflowChatHistory(currentInputs));
    }

    private static Optional<String> extractAgentId(Object firstEntry) {
        if (firstEntry instanceof Map<?, ?> map && map.get("agent_id") != null) {
            return Optional.of(String.valueOf(map.get("agent_id")));
        }
        return Optional.empty();
    }

    private static Map<String, Object> asStringMap(Map<?, ?> map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    private static List<Map<String, Object>> readWorkflowChatHistory(Map<String, Object> currentInputs) {
        if (currentInputs == null || !(currentInputs.get("runtime_context") instanceof Map<?, ?> runtimeContext)) {
            return List.of();
        }
        if (!(runtimeContext.get("agent_workflow_context") instanceof Map<?, ?> agentWorkflowContext)) {
            return List.of();
        }
        Object history = agentWorkflowContext.get("workflow_chat_history");
        if (history instanceof ConversationHistory conversationHistory) {
            return conversationHistory.getAllMessages();
        }
        if (history instanceof List<?> list) {
            List<Map<String, Object>> messages = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    messages.add(HistoryEntryNormalizer.normalizeHistoryEntry(map));
                }
            }
            return messages;
        }
        return List.of();
    }

    private static Message errorFrame(String errorMessage, String agentId, MultiAgentReasonCode reason) {
        LOG.severe(errorMessage);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
        payload.put("reason", reason.name());
        payload.put("message", errorMessage);
        return new Message(MemberMessageType.ERROR,
                agentId == null || agentId.isBlank() ? CONTROL_AGENT_ID : agentId,
                new StreamData(StreamCode.ERROR.getValue(), StreamDataMsg.FAIL.getValue(), payload, ""));
    }

    /**
     * Post-loop limit-exit decision mirroring the Python oracle
     * {@code calls > max_agent_calls and not force_default_workflow}: the max-calls failure
     * frame is suppressed when the loop was force-exited into the default workflow.
     *
     * <p>Reachability note: within a single {@link #execute} run the loop guard
     * ({@code while calls <= max_agent_calls}) exits before a force-default selection can be
     * made, so this suppression is unreachable from the current loop structure — kept for
     * oracle parity and unit-tested directly (L2 §3.6).</p>
     *
     * @param calls current call count
     * @param maxCalls configured call upper bound
     * @param forceDefault force-default-workflow flag of the last selection
     * @return the max-calls error frame, or empty when suppressed
     * @since 0.1.1
     */
    static Optional<Message> maxCallsErrorFrame(int calls, int maxCalls, boolean forceDefault) {
        if (calls > maxCalls && !forceDefault) {
            return Optional.of(errorFrame("Reached maximum agent calls limit ("
                    + maxCalls + ")", CONTROL_AGENT_ID, MultiAgentReasonCode.MAX_AGENT_CALLS_EXCEEDED));
        }
        return Optional.empty();
    }

    /**
     * Generator-semantics implementation of the Python {@code execute} loop (L2 §3.2) as a
     * hand-rolled state machine: {@code INIT → LOOP_TOP → STREAMING → POST_STREAM → POST_LOOP →
     * DONE}. Every blocking wait (stream poll, future join) happens on the consumer thread
     * exactly like the Python coroutine awaits.
     */
    private final class ControlLoopIterator implements Iterator<Message>, Closeable {
        private static final String RESET_COUNT_KEY = "reset_count";
        private static final long SEND_TASK_JOIN_TIMEOUT_SECONDS = 5L;

        private final Object inputs;
        private final AgentGroupSession session;
        private final Map<String, Object> kwargs;
        private Map<String, Object> currentInputs = new LinkedHashMap<>();

        private Phase phase = Phase.INIT;
        private String agentId;
        private boolean forceDefaultWorkflow;
        private ExecutionAction action;
        private boolean shouldBreak;
        private Map<String, Object> targetInfo;
        private StreamHandler streamHandler;
        private Iterator<Object> streamIterator;
        private CompletableFuture<List<Message>> sendTask;
        private String pendingErrorMessage;
        private Message buffered;
        private boolean finished;

        private ControlLoopIterator(Object inputs, AgentGroupSession session, Map<String, Object> kwargs) {
            this.inputs = inputs;
            this.session = session;
            this.kwargs = kwargs;
        }

        @Override
        public boolean hasNext() {
            if (buffered != null) {
                return true;
            }
            if (finished) {
                return false;
            }
            buffered = computeNext().orElse(null);
            if (buffered == null) {
                finished = true;
                return false;
            }
            return true;
        }

        @Override
        public Message next() {
            if (!hasNext()) {
                throw new NoSuchElementException("Control agent execution exhausted");
            }
            Message message = buffered;
            buffered = null;
            return message;
        }

        private Optional<Message> computeNext() {
            while (phase != Phase.DONE) {
                Optional<Message> yielded = switch (phase) {
                    case INIT -> runInitPhase();
                    case LOOP_TOP -> runLoopTopPhase();
                    case STREAMING -> runStreamingPhase();
                    case POST_STREAM -> runPostStreamPhase();
                    case POST_LOOP -> runPostLoopPhase();
                    case DONE -> Optional.empty();
                };
                if (yielded.isPresent()) {
                    return yielded;
                }
            }
            return Optional.empty();
        }

        @SuppressWarnings("java:S2221") // C4 兜底：运行时异常须转 error 帧而非逃逸出流（见 catch 注释）
        private Optional<Message> runInitPhase() {
            currentInputs.put("inputs", inputs);
            if (kwargs != null) {
                currentInputs.putAll(kwargs);
            }
            if (session != null) {
                currentInputs.putIfAbsent("session", session);
            }
            try {
                initMessageContext(currentInputs);
                if (kwargs != null && Boolean.TRUE.equals(kwargs.get(RESET_COUNT_KEY))) {
                    currentAgentCallsCount = 0;
                    callAgentHistory.clear();
                }
            } catch (RuntimeException e) { // NOSONAR: java:S2221 - 刻意兜底：运行时异常须转 error 帧，不穿透宿主流
                // C4 兜底(oracle control_agent.py:191 except Exception):初始化阶段的任何
                // 运行时异常都转标准 error 帧,不穿透宿主流
                phase = Phase.DONE;
                return Optional.of(errorFrame("Error in ControlAgent execution: " + e.getMessage(),
                        CONTROL_AGENT_ID, MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR));
            }
            forceDefaultWorkflow = false;
            phase = Phase.LOOP_TOP;
            return Optional.empty();
        }

        @SuppressWarnings("java:S2221") // C4 兜底：运行时异常须转 error 帧而非逃逸出流（见 catch 注释）
        private Optional<Message> runLoopTopPhase() {
            if (currentAgentCallsCount > config.getMaxAgentCalls()) {
                phase = Phase.POST_LOOP;
                return Optional.empty();
            }
            try {
                AgentSelection selection = selectWithCycleCheck(currentInputs);
                currentAgentCallsCount++;
                agentId = selection.agentId();
                forceDefaultWorkflow = selection.forceDefault();
                if (agentId == null) {
                    LOG.info("No more agents available for execution");
                    phase = Phase.POST_LOOP;
                    return Optional.empty();
                }
                currentAgentId = agentId;
                LOG.info(() -> "Agent call count: " + currentAgentCallsCount + "/"
                        + config.getMaxAgentCalls());
                callAgentHistory.add(agentId);
                streamHandler = new StreamHandler();
                sendTask = null;
                action = ExecutionAction.CONTINUE;
                shouldBreak = false;
                targetInfo = new LinkedHashMap<>();
            } catch (RuntimeException e) { // NOSONAR: java:S2221 - 刻意兜底：运行时异常须转 error 帧，不穿透宿主流
                // M-11 + C4 兜底:oracle 的选择/计数阶段在内层 try 之外,由外层 except 处理
                // (control_agent.py:191-193)——归因 control_agent + "Error in ControlAgent
                // execution";任何运行时异常都不穿透宿主流
                phase = Phase.POST_LOOP;
                return Optional.of(errorFrame("Error in ControlAgent execution: " + e.getMessage(),
                        CONTROL_AGENT_ID, MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR));
            }
            try {
                prepareAgentInputs(currentInputs, agentId, forceDefaultWorkflow);
                sendTask = runner.sendMessageAsync(currentInputs, agentId, CONTROL_AGENT_ID,
                        streamHandler);
                streamIterator = streamHandler.streamOutput();
                phase = Phase.STREAMING;
            } catch (RuntimeException e) { // NOSONAR: java:S2221 - 刻意兜底：运行时异常须转 error 帧，不穿透宿主流
                // C4 兜底(oracle control_agent.py:170-172 内层 except Exception):派发阶段异常
                // 保留成员归因与 "Agent execution failed: " 前缀,内层语义与 oracle 一致
                pendingErrorMessage = "Agent execution failed: " + e.getMessage();
                phase = Phase.POST_STREAM;
            }
            return Optional.empty();
        }

        @SuppressWarnings("java:S2221") // C4 兜底：运行时异常须转 error 帧而非逃逸出流（见 catch 注释）
        private Optional<Message> runStreamingPhase() {
            try {
                if (!streamIterator.hasNext()) {
                    phase = Phase.POST_STREAM;
                    return Optional.empty();
                }
                Object chunk = streamIterator.next();
                if (!(chunk instanceof Message message)) {
                    LOG.warning("Unexpected non-Message stream chunk: " + chunk);
                    return Optional.empty();
                }
                if (action == ExecutionAction.CONTINUE) {
                    ActionResult result = handleAgentResponse(agentId, message, targetInfo);
                    action = result.action();
                    shouldBreak = result.shouldBreak();
                }
                return Optional.of(message);
            } catch (RuntimeException e) { // NOSONAR: java:S2221 - 刻意兜底：运行时异常须转 error 帧，不穿透宿主流
                // C4 兜底(oracle control_agent.py:170-172 内层 except Exception):成员流迭代/
                // 分类的任何运行时异常(UOE/ClassCastException 等)都转 "Agent execution
                // failed" 帧并保留成员归因,不穿透宿主流
                pendingErrorMessage = "Agent execution failed: " + e.getMessage();
                phase = Phase.POST_STREAM;
                return Optional.empty();
            }
        }

        private Optional<Message> runPostStreamPhase() {
            if (pendingErrorMessage != null) {
                // deliver the failure frame FIRST (Python yields the error before the
                // finally await); cleanup runs on close with a bounded join
                String errorMessage = pendingErrorMessage;
                pendingErrorMessage = null;
                phase = Phase.POST_LOOP;
                return Optional.of(errorFrame(errorMessage, agentId,
                        MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR));
            }
            cleanupCall();
            if (pendingErrorMessage != null) {
                String errorMessage = pendingErrorMessage;
                pendingErrorMessage = null;
                phase = Phase.POST_LOOP;
                return Optional.of(errorFrame(errorMessage, agentId,
                        MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR));
            }
            if (shouldBreak) {
                phase = Phase.POST_LOOP;
                return Optional.empty();
            }
            if (action == ExecutionAction.HANDOFF) {
                String target = targetInfo.get("agent_id") == null ? ""
                        : String.valueOf(targetInfo.get("agent_id"));
                currentInputs = prepareHandoffInputs(target, currentInputs, agentId);
            }
            phase = Phase.LOOP_TOP;
            return Optional.empty();
        }

        private Optional<Message> runPostLoopPhase() {
            phase = Phase.DONE;
            return maxCallsErrorFrame(currentAgentCallsCount, config.getMaxAgentCalls(),
                    forceDefaultWorkflow);
        }

        /**
         * Generator-close parity: abandons the in-flight dispatch (stop the per-send stream
         * handler, bounded-join/cancel the send task). Called by the group's dispatch iterator
         * when the iteration ends early (INTERRUPT, internal failure, consumer close) so member
         * frames cannot keep flowing into an orphaned handler. {@code Closeable} — the group's
         * {@code closeSource()} closes its source via {@code instanceof Closeable} (W1: without
         * this the close promise never ran).
         */
        @Override
        public void close() {
            cleanupCall();
        }

        private void cleanupCall() {
            if (sendTask != null && !sendTask.isDone()) {
                try {
                    sendTask.get(SEND_TASK_JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    LOG.warning("Send task still in flight after " + SEND_TASK_JOIN_TIMEOUT_SECONDS
                            + "s, abandoning dispatch (member may not be interruptible)");
                    sendTask.cancel(true);
                } catch (InterruptedException e) {
                    LOG.warning("Interrupted while joining the send task: " + e.getMessage());
                } catch (ExecutionException e) {
                    // surfaced by the isCompletedExceptionally branch below
                }
            }
            if (sendTask != null && sendTask.isCompletedExceptionally() && pendingErrorMessage == null) {
                try {
                    sendTask.join();
                } catch (CompletionException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    LOG.warning("Send task failed: " + cause.getMessage());
                    pendingErrorMessage = "Agent execution failed: " + cause.getMessage();
                }
            }
            if (streamHandler != null && streamHandler.isRunning()) {
                streamHandler.stop();
            }
            streamHandler = null;
            streamIterator = null;
            sendTask = null;
        }

        private enum Phase {
            INIT, LOOP_TOP, STREAMING, POST_STREAM, POST_LOOP, DONE
        }
    }
}
