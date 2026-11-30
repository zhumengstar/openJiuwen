/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.studio.dsl.multiagent.core.Member;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.instance.MemberFactory;
import com.openjiuwen.studio.dsl.multiagent.instance.MemberInstanceManager;
import com.openjiuwen.studio.dsl.multiagent.message.MessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.ResponseMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.message.SendMessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.state.RunState;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Standalone member dispatch runtime (L2 §4.4, Python
 * {@code core/runner/standalone_runner.py:StandaloneRunner}): message queue + run space + member
 * instance management + intervention hooks + runner state.
 *
 * <p>Concurrency model (D2): the control loop runs on the caller thread and enqueues envelopes
 * with a fresh {@link CompletableFuture}; member dispatch runs on the single-threaded run-space
 * pump, which streams member frames into the per-send {@link StreamHandler} and later resolves
 * the future through a {@link ResponseMessageEnvelope} round trip (Python parity).</p>
 *
 * @since 0.1.1
 */
public class StandaloneRunner {
    private static final Logger LOG = Logger.getLogger(StandaloneRunner.class.getName());

    private final AgentMessageQueue messageQueue = new AgentMessageQueue();
    private final MemberInstanceManager memberInstanceManager = new MemberInstanceManager();
    private final Object handlersLock = new Object();
    private final List<InterventionHandler> interventionHandlers = new ArrayList<>();
    private final AtomicBoolean stopped = new AtomicBoolean(true);
    private volatile AgentRunSpace agentRunSpace;
    private volatile RunState runState;

    /**
     * Python {@code start(run_state=None)} parity — guards double start
     * ({@code MULTI_AGENT_RUNNER_ALREADY_STARTED}), initializes state and starts the run space.
     *
     * <p>Unlike the Python oracle a stopped runner can be started again (L2 §3.1 recovery path
     * restarts the same group instance); the queue left shut down by the previous {@code stop()}
     * is re-opened here, so a fresh start dispatches again. A double start while still running
     * still fails.</p>
     *
     * @param state restored run state, may be null for a fresh start
     * @since 0.1.1
     */
    public synchronized void start(RunState state) {
        if (isRunning()) {
            throw MultiAgentReasonCode.MULTI_AGENT_RUNNER_ALREADY_STARTED.buildError(null);
        }
        if (messageQueue.isStopped()) {
            messageQueue.clear();
        }
        runState = state != null ? state : new RunState();
        runState.setRunning(true);
        runState.setStartTime(java.time.Instant.now().toString());
        stopped.set(false);
        agentRunSpace = new AgentRunSpace(this);
        agentRunSpace.start();
    }

    /**
     * Fresh start without restored state.
     *
     * @since 0.1.1
     */
    public void start() {
        start(null);
    }

    /**
     * Python {@code stop(immediately=True)} parity — optionally drains in-flight messages, marks
     * state stopped, and stops the run space (queue shutdown + pump cancel).
     *
     * @param immediately when false, waits for queued messages to drain first
     * @since 0.1.1
     */
    public synchronized void stop(boolean immediately) {
        if (!immediately) {
            try {
                messageQueue.join();
            } catch (InterruptedException e) {
                LOG.warning("Interrupted while draining the message queue: " + e.getMessage());
            }
            // a response envelope enqueued right before the queue joined may still be sitting in
            // the receive queue; the pump shutdown below would interrupt it before processing,
            // stranding the future — complete it here on the caller thread (drain path parity)
            for (MessageEnvelope envelope : messageQueue.drainRemaining()) {
                if (envelope instanceof ResponseMessageEnvelope response) {
                    processResponseMessage(response);
                }
            }
        }
        if (runState != null) {
            runState.setRunning(false);
        }
        stopped.set(true);
        AgentRunSpace space = agentRunSpace;
        agentRunSpace = null;
        if (space != null) {
            space.stop();
        }
    }

    /**
     * Python {@code send_message} parity — enqueues a send envelope with a fresh future and joins
     * it, returning the member-produced control-flow messages.
     *
     * @param message dispatch message (dict-like map with inputs/runtime_context/...)
     * @param recipient target member id
     * @param sender sender id, may be null
     * @param streamHandler per-send stream handler, may be null
     * @return member-produced messages
     * @since 0.1.1
     */
    public List<Message> sendMessage(Object message, String recipient, String sender,
            StreamHandler streamHandler) {
        return sendMessageAsync(message, recipient, sender, streamHandler).join();
    }

    /**
     * Python {@code create_task(send_message(...))} parity used by the control agent — enqueues
     * the send envelope and returns the future without joining; the control loop consumes the
     * stream handler concurrently and joins the future in its cleanup.
     *
     * @param message dispatch message
     * @param recipient target member id
     * @param sender sender id, may be null
     * @param streamHandler per-send stream handler, may be null
     * @return future resolved with the member-produced messages
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<List<Message>> sendMessageAsync(Object message, String recipient, String sender,
            StreamHandler streamHandler) {
        if (runState == null || stopped.get()) {
            BaseError error = MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED
                    .buildError("Runner is not started. Please call start() before sending messages.");
            LOG.severe(error.getMessage());
            throw error;
        }
        String messageId = MessageEnvelope.randomMessageId();
        CompletableFuture<Object> raw = new CompletableFuture<>();
        SendMessageEnvelope envelope =
                new SendMessageEnvelope(message, sender, recipient, streamHandler, messageId, raw);
        try {
            messageQueue.put(envelope);
        } catch (AgentMessageQueue.QueueStoppedException e) {
            throw MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED
                    .buildError("Runner is not started. Please call start() before sending messages.");
        }
        return raw.thenApply(result -> (List<Message>) result);
    }

    /**
     * Python {@code register_member} parity — registers a member type for lazy instantiation
     * (chainable).
     *
     * @param memberId member id
     * @param config member agent config
     * @return this runner
     * @since 0.1.1
     */
    public StandaloneRunner registerMember(String memberId, AgentConfig config) {
        memberInstanceManager.registerMemberType(memberId, config);
        return this;
    }

    /**
     * Registers a member type with an explicit agent factory.
     *
     * @param memberId member id
     * @param factory factory building the underlying agent from the config
     * @param config member agent config
     * @return this runner
     * @since 0.1.1
     */
    public StandaloneRunner registerMember(String memberId, MemberFactory factory, AgentConfig config) {
        memberInstanceManager.registerMemberType(memberId, factory, config);
        return this;
    }

    /**
     * Python {@code process_next} parity — takes one envelope and dispatches it synchronously on
     * the pump thread (D2: single-thread run space; the control loop serializes sends, so the
     * Python create-task concurrency is not observable here).
     *
     * @return processing result
     * @since 0.1.1
     */
    @SuppressWarnings("java:S2221") // C4 兜底：RuntimeException 转 error result 防泵线程僵尸（见 catch 注释）
    public ProcessResult processNext() {
        if (stopped.get()) {
            return ProcessResult.interrupted("Runner has been stopped");
        }
        Optional<MessageEnvelope> envelopeOpt;
        try {
            envelopeOpt = messageQueue.getNextForProcessing();
        } catch (AgentMessageQueue.QueueStoppedException e) {
            return ProcessResult.interrupted("Queue has been stopped");
        }
        if (envelopeOpt.isEmpty()) {
            return ProcessResult.noMessages();
        }
        MessageEnvelope envelope = envelopeOpt.get();
        try {
            if (envelope instanceof SendMessageEnvelope sendEnvelope) {
                processSendMessage(sendEnvelope);
                return ProcessResult.completed(null);
            }
            if (envelope instanceof ResponseMessageEnvelope responseEnvelope) {
                processResponseMessage(responseEnvelope);
                return ProcessResult.completed(null);
            }
            return ProcessResult.error(
                    "Unknown message envelope type: " + envelope.getClass().getSimpleName());
        } catch (RuntimeException e) {
            // C4: BaseError 及其它任意 RuntimeException（ClassCastException/UOE 等）都要
            // 转成 error result 而不是穿透出 processNext — 否则泵线程被杀死、任务不重提交、
            // 队列无人消费（僵尸运行）。
            return ProcessResult.error(String.valueOf(e));
        }
    }

    /**
     * Python {@code get_state} parity — snapshots members + queue into the run state.
     *
     * @return runner state
     * @since 0.1.1
     */
    public RunState getState() {
        RunState state = runState;
        if (state == null) {
            throw MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED.buildError("Runner state is missing");
        }
        state.saveRunnerState(memberInstanceManager, messageQueue);
        return state;
    }

    /**
     * Python {@code load_state} parity — restores queue envelopes + member states.
     *
     * @param state run state to restore
     * @since 0.1.1
     */
    public void loadState(RunState state) {
        state.restoreRunnerState(messageQueue, memberInstanceManager);
    }

    /**
     * Python {@code add_intervention_handler} parity. Synchronized on a dedicated lock so the
     * pump thread never needs the runner monitor — {@code stop(false)} may hold it while waiting
     * for the queue to drain.
     *
     * @param handler intervention hook
     * @since 0.1.1
     */
    public void addInterventionHandler(InterventionHandler handler) {
        synchronized (handlersLock) {
            interventionHandlers.add(handler);
        }
    }

    /**
     * Python {@code remove_intervention_handler} parity.
     *
     * @param handler intervention hook
     * @since 0.1.1
     */
    public void removeInterventionHandler(InterventionHandler handler) {
        synchronized (handlersLock) {
            interventionHandlers.remove(handler);
        }
    }

    /**
     * messageQueue.
     *
     * @return the message queue
     * @since 0.1.1
     */
    public AgentMessageQueue messageQueue() {
        return messageQueue;
    }

    /**
     * memberInstanceManager.
     *
     * @return the member instance manager
     * @since 0.1.1
     */
    public MemberInstanceManager getMemberInstanceManager() {
        return memberInstanceManager;
    }

    /**
     * isRunning.
     *
     * @return true while started and not stopped
     * @since 0.1.1
     */
    public boolean isRunning() {
        return runState != null && !stopped.get();
    }

    private void processSendMessage(SendMessageEnvelope envelope) {
        String messageId = envelope.getMessageId();
        Object message = envelope.getMessage();
        try {
            String recipient = String.valueOf(envelope.getRecipient());
            Member member = memberInstanceManager.getMemberInstance(recipient).orElse(null);
            if (member == null) {
                // Let the generic catch stop the stream handler (waking the consumer), mark the
                // message failed and fail the future — L2 §2.3 「future 异常 + 中止」.
                throw MultiAgentReasonCode.MULTI_AGENT_TARGET_MEMBER_NOT_FOUND
                        .buildError("Target member not found: " + recipient);
            }
            message = applyInterventionHandlers(message, envelope, messageId);
            List<Object> messages = message instanceof List<?> list ? List.copyOf(list) : List.of(message);
            List<Message> results = dispatchToMember(member, messages, envelope);
            if (envelope.getStreamHandler() != null) {
                envelope.getStreamHandler().onStream(StreamHandler.STREAM_END_FRAME);
            }
            messageQueue.put(new ResponseMessageEnvelope(results, envelope.getRecipient(), envelope.getSender(),
                    messageId, envelope.getFuture()));
            messageQueue.markMessageCompleted(messageId);
        } catch (AgentMessageQueue.QueueStoppedException e) {
            if (envelope.getStreamHandler() != null) {
                envelope.getStreamHandler().stop();
            }
            completeExceptionally(envelope, MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED
                    .buildError("Runner is not started. Please call start() before sending messages."));
            messageQueue.markMessageFailed(messageId, e.getMessage());
        } catch (RuntimeException e) {
            // C4: 见 processNext — 任何运行时异常都记失败并 completeExceptionally，
            // 保证调用方 future 一定得到结果，泵线程继续运转。
            if (envelope.getStreamHandler() != null) {
                envelope.getStreamHandler().stop();
            }
            messageQueue.markMessageFailed(messageId, String.valueOf(e));
            completeExceptionally(envelope, e);
        }
    }

    private Object applyInterventionHandlers(Object message, SendMessageEnvelope envelope, String messageId) {
        Object rewritten = message;
        for (InterventionHandler handler : snapshotHandlers()) {
            try {
                rewritten = handler.onSend(rewritten, envelope.getSender(), envelope.getRecipient(), messageId);
            } catch (IllegalArgumentException | IllegalStateException e) {
                LOG.warning("Intervention handler " + handler.getClass().getSimpleName()
                        + " execution failed: " + e);
            }
        }
        return rewritten;
    }

    private List<Message> dispatchToMember(Member member, List<Object> messages, SendMessageEnvelope envelope) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("sender", envelope.getSender());
        context.put("message_id", envelope.getMessageId());
        context.put("recipient", envelope.getRecipient());
        List<Message> results = new ArrayList<>();
        java.util.Iterator<Message> produced = member.onMessagesStream(messages, context);
        while (produced.hasNext()) {
            Message frame = produced.next();
            if (envelope.getStreamHandler() != null) {
                envelope.getStreamHandler().onStream(frame);
            }
            results.add(frame);
        }
        return results;
    }

    private void processResponseMessage(ResponseMessageEnvelope envelope) {
        try {
            Object message = envelope.getMessage();
            if (message instanceof List<?> messages) {
                for (Object item : messages) {
                    if (item instanceof Message produced && produced.getType() == MemberMessageType.INTERRUPT) {
                        LOG.info(() -> "Interrupt message found in response from member "
                                + envelope.getSender());
                    }
                }
            }
            messageQueue.markMessageCompleted(envelope.getMessageId());
            if (envelope.getFuture() != null && !envelope.getFuture().isDone()) {
                envelope.getFuture().complete(message);
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            messageQueue.markMessageFailed(envelope.getMessageId(), String.valueOf(e));
            if (envelope.getFuture() != null && !envelope.getFuture().isDone()) {
                envelope.getFuture().completeExceptionally(e);
            }
            throw e;
        }
    }

    private void completeExceptionally(SendMessageEnvelope envelope, Throwable error) {
        CompletableFuture<Object> future = envelope.getFuture();
        if (future != null && !future.isDone()) {
            future.completeExceptionally(error);
        }
    }

    private List<InterventionHandler> snapshotHandlers() {
        synchronized (handlersLock) {
            return new ArrayList<>(interventionHandlers);
        }
    }
}
