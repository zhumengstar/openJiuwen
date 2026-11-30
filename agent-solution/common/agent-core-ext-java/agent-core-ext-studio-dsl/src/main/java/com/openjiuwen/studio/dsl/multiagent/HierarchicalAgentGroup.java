/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.core.StreamDataMsg;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import java.io.Closeable;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.logging.Logger;

/**
 * Hierarchical agent group — one main agent + sub agents + one control agent (L2 §4.2, Python
 * {@code agent_group/hierarchical_group/agent_group.py:HierarchicalAgentGroup}).
 *
 * <p>Lifecycle: {@link #start(AgentGroupState)} registers members and creates the control agent
 * (guarded against double start); {@link #astream(Object, AgentGroupSession, Map)} iterates the
 * control loop, dispatching STREAM frames as data, saving state on INTERRUPT and ending the
 * iteration, forwarding ERROR payloads downstream; {@link #stop()} terminates runner/run-space.
 * Like the Python oracle the stream's cleanup always stops the group — hosts resume by creating
 * (or restarting) a group with the saved state.</p>
 *
 * @since 0.1.1
 */
public class HierarchicalAgentGroup extends BaseAgentGroup {
    private static final Logger LOG = Logger.getLogger(HierarchicalAgentGroup.class.getName());

    /**
     * Client-visible prompt of the interrupt frame when the member's interrupt chunk carries
     * neither a {@code message} nor a {@code reason} payload key.
     *
     * @since 0.1.1
     */
    private static final String DEFAULT_INTERRUPT_MESSAGE = "任务执行被中断，等待用户输入";

    /**
     * Derives the team card/config and stores the group config (L2 §4.2).
     *
     * @param config group configuration (caller-provided, D14)
     * @since 0.1.1
     */
    public HierarchicalAgentGroup(AgentGroupConfig config) {
        super(config);
    }

    /**
     * Python {@code start} parity — guards double start
     * ({@code MULTI_AGENT_GROUP_ALREADY_STARTED}), registers members (failures map to
     * {@code MULTI_AGENT_GROUP_AGENT_REGISTRATION_ERROR}), creates the control agent and starts
     * the runner (with restored queue/member state when given).
     *
     * @param state restored group state, may be null for a fresh start
     * @since 0.1.1
     */
    @Override
    public void start(AgentGroupState state) {
        if (running) {
            throw MultiAgentReasonCode.MULTI_AGENT_GROUP_ALREADY_STARTED.buildError(null);
        }
        groupState = state != null ? state : new AgentGroupState();
        if (runner == null) {
            runner = new StandaloneRunner();
        }
        try {
            registerAgents();
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException e) {
            LOG.severe("Failed to register agents in group: " + e.getMessage());
            throw MultiAgentReasonCode.MULTI_AGENT_GROUP_AGENT_REGISTRATION_ERROR.buildError(
                    e instanceof com.openjiuwen.core.common.exception.BaseError baseError
                            ? baseError.getMessage() : String.valueOf(e));
        }
        createControlAgent();
        if (state != null) {
            loadState(state);
            runner.start(state.getRunState());
        } else {
            runner.start();
        }
        running = true;
    }

    /**
     * Python {@code stop} parity — marks the group stopped and terminates the runner (queue +
     * run space).
     *
     * @since 0.1.1
     */
    @Override
    public void stop() {
        running = false;
        if (runner != null) {
            runner.stop(true);
        }
    }

    /**
     * Python {@code astream} parity — guard ({@code MULTI_AGENT_GROUP_NOT_INITIALIZED}), then
     * dispatch the control loop: {@code STREAM} → yield {@code data}; {@code INTERRUPT} → save
     * group state, yield one standard interaction frame ({@code OutputSchema} with type
     * {@code "__interaction__"} carrying the client prompt — the FEAT-002/FEAT-008 interrupt
     * surface downstream maps it to an INPUT_REQUIRED task) and end the iteration;
     * {@code ERROR} → yield {@code data}; HANDOFF/FINISH frames stay control-internal. An internal
     * failure yields one error {@code StreamData} frame ({@code code=-1}, payload
     * {@code {code: 103302, message}}) and then throws the mapped failure, mirroring the Python
     * except branch; the group always stops when the iteration finishes (finally parity).
     *
     * @param inputs user input or message payload
     * @param session session, may be null
     * @param kwargs extra loop kwargs
     * @return stream data frame iterator
     * @since 0.1.1
     */
    @Override
    public Iterator<Object> astream(Object inputs, AgentGroupSession session, Map<String, Object> kwargs) {
        ensureInitialized();
        return new DispatchIterator(controlAgent.execute(inputs, session, kwargs == null ? Map.of() : kwargs));
    }

    /**
     * Python {@code get_state} parity — saves runner + control-agent state into the group state
     * holder, then returns it.
     *
     * @return saved group state
     * @since 0.1.1
     */
    @Override
    public AgentGroupState getState() {
        if (groupState == null || controlAgent == null) {
            throw MultiAgentReasonCode.MULTI_AGENT_GROUP_NOT_INITIALIZED.buildError(null);
        }
        groupState.saveAgentGroupState(runner, controlAgent);
        return groupState;
    }

    /**
     * Python {@code load_state} parity (L2-corrected) — restores from the given state and adopts
     * it as the group state holder.
     *
     * @param state group state to restore
     * @since 0.1.1
     */
    @Override
    public void loadState(AgentGroupState state) {
        if (runner == null || controlAgent == null) {
            throw MultiAgentReasonCode.MULTI_AGENT_GROUP_NOT_INITIALIZED.buildError(null);
        }
        groupState = state != null ? state : new AgentGroupState();
        groupState.restoreAgentGroupState(runner, controlAgent);
    }

    /**
     * Python {@code create_control_agent} parity — {@code HierarchicalControlAgent(agents,
     * config, runner)}.
     *
     * @since 0.1.1
     */
    @Override
    public void createControlAgent() {
        controlAgent = new HierarchicalControlAgent(agents, groupConfig, runner);
    }

    /**
     * Python {@code _register_agents} parity — registers the main agent and every sub agent
     * config as a member; duplicate ids are idempotent.
     *
     * @since 0.1.1
     */
    @Override
    protected void registerAgents() {
        if (groupConfig.getMainAgent() != null) {
            agents.add(groupConfig.getMainAgent().getId());
            runner.registerMember(groupConfig.getMainAgent().getId(), groupConfig.getMainAgent());
        }
        for (com.openjiuwen.studio.dsl.multiagent.config.AgentConfig agentConfig : groupConfig.getAgents()) {
            agents.add(agentConfig.getId());
            runner.registerMember(agentConfig.getId(), agentConfig);
        }
    }

    /**
     * Python astream dispatch loop as an iterator: pulls control-flow messages from the control
     * agent, yields {@code data} frames for STREAM/ERROR, saves state on INTERRUPT and yields one
     * standard interaction frame (the interrupt fact must reach the FEAT-002 surface, which only
     * maps {@code OutputSchema("__interaction__")} to a task interrupt), skips HANDOFF/FINISH,
     * converts internal failures into an error frame followed by the mapped failure, and stops
     * the group once the iteration finishes. Implements
     * {@link Closeable}: closing an abandoned iteration runs the in-flight dispatch cleanup
     * (stop per-send stream handler, bounded-join/cancel the send task) and stops the group, so
     * an abandoned stream cannot leak the run-space thread or keep filling an orphaned queue.
     */
    private final class DispatchIterator implements Iterator<Object>, Closeable {
        private final Iterator<Message> source;
        private Object buffered;
        private MultiAgentReasonCode pendingReason;
        private String pendingDetail;
        private boolean finished;
        private boolean closed;

        private DispatchIterator(Iterator<Message> source) {
            this.source = source;
        }

        @Override
        @SuppressWarnings("java:S2221") // C4 兜底：RuntimeException 须转 error 帧不能穿透宿主流（见 catch 注释）
        public boolean hasNext() {
            if (pendingReason != null && buffered == null) {
                stopAndThrow();
            }
            if (buffered != null) {
                return true;
            }
            if (finished) {
                finishStream();
                return false;
            }
            while (true) {
                try {
                    if (!source.hasNext()) {
                        finished = true;
                        closeSource();
                        finishStream();
                        return false;
                    }
                    Message message = source.next();
                    MemberMessageType type = message == null ? null : message.getType();
                    if (type == MemberMessageType.STREAM) {
                        buffered = message.getData();
                        return true;
                    }
                    if (type == MemberMessageType.INTERRUPT) {
                        LOG.info("Received INTERRUPT message, saving state and stopping stream");
                        getStateInternal();
                        buffered = interruptOutput(message);
                        finished = true;
                        closeSource();
                        finishStream();
                        return true;
                    }
                    if (type == MemberMessageType.ERROR) {
                        logErrorPayload(message);
                        buffered = message.getData();
                        return true;
                    }
                } catch (RuntimeException e) { // NOSONAR: java:S2221 - 刻意兜底：运行时异常须转 error 帧，不穿透宿主流
                    // C4 兜底(oracle agent_group.py:134 except Exception):任何运行时异常
                    // (UOE/ClassCastException 等)都转标准 error 帧,不穿透宿主流
                    buffered = errorStreamData("Error in AgentGroup execution: " + e);
                    pendingReason = MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR;
                    // M-8: oracle raise 文案取 safe reason(format_exception_reason 不回原始
                    // 异常正文,COM-08 §4.4),原始异常只进日志
                    pendingDetail = "Error in AgentGroup execution";
                    return true;
                }
            }
        }

        @Override
        public Object next() {
            if (pendingReason != null && buffered == null) {
                stopAndThrow();
            }
            if (buffered == null && !hasNext()) {
                throw new NoSuchElementException("Agent group stream exhausted");
            }
            Object frame = buffered;
            buffered = null;
            return frame;
        }

        @Override
        public void close() {
            closeSource();
            finishStream();
        }

        private void stopAndThrow() {
            MultiAgentReasonCode reason = pendingReason;
            String detail = pendingDetail;
            pendingReason = null;
            pendingDetail = null;
            closeSource();
            finishStream();
            throw reason.buildError(detail);
        }

        private void closeSource() {
            if (closed) {
                return;
            }
            closed = true;
            if (source instanceof Closeable closeable) {
                try {
                    closeable.close();
                } catch (IOException | RuntimeException e) {
                    LOG.warning("Failed to close control loop: " + e.getMessage());
                }
            }
        }

        private void getStateInternal() {
            if (groupState != null && controlAgent != null && runner != null) {
                groupState.saveAgentGroupState(runner, controlAgent);
            }
        }

        /**
         * Projects the interrupt fact into the standard FEAT-002 interaction frame: an
         * {@code OutputSchema} with type {@code Constant.INTERACTION} whose payload is an
         * {@link InteractionOutput} carrying the client-visible prompt (the interrupt chunk's
         * {@code message} payload key, falling back to its {@code reason} key, then a fixed
         * default); the interaction id names the interrupted member.
         *
         * @param message interrupt chunk message, may be {@code null} when the member sent no payload
         * @return the {@code OutputSchema} interaction frame projecting the interrupt
         */
        private Object interruptOutput(Message message) {
            String prompt = DEFAULT_INTERRUPT_MESSAGE;
            Object frame = message == null ? null : message.getData();
            if (frame instanceof StreamData streamData && streamData.getData() instanceof Map<?, ?> payload) {
                if (payload.get("message") != null) {
                    prompt = String.valueOf(payload.get("message"));
                } else if (payload.get("reason") != null) {
                    prompt = String.valueOf(payload.get("reason"));
                } else {
                    prompt = DEFAULT_INTERRUPT_MESSAGE;
                }
            }
            String memberId = message == null ? null : message.getAgentId();
            return new OutputSchema(Constant.INTERACTION, 0, new InteractionOutput(memberId, prompt));
        }

        private void logErrorPayload(Message message) {
            String detail = null;
            String code = null;
            if (message.getData() != null && message.getData().getData() instanceof Map<?, ?> payload) {
                if (payload.get("message") != null) {
                    detail = String.valueOf(payload.get("message"));
                }
                if (payload.get("code") != null) {
                    code = String.valueOf(payload.get("code"));
                }
            }
            LOG.severe("Agent group received ERROR message: message=" + detail + ", code=" + code
                    + ", raw=" + message.getData());
        }

        /**
         * Builds the internal-failure frame. M-8: the payload message is the fixed
         * {@code MULTI_AGENT_GROUP_EXECUTE_ERROR} template rendered with the Python parity reason
         * (oracle {@code agent_group.py:140-147} formats the status message with the constant
         * "Error in AgentGroup execution" — the raw exception never enters the frame); the
         * passed reason (which may carry the exception) goes to the log only.
         *
         * @param reason log-only diagnostic reason
         * @return the error {@link StreamData} frame
         */
        private StreamData errorStreamData(String reason) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("code", MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
            payload.put("message", MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR
                    .format("Error in AgentGroup execution"));
            LOG.severe(reason);
            return new StreamData(StreamCode.ERROR.getValue(), StreamDataMsg.FAIL.getValue(), payload, "");
        }
    }
}
