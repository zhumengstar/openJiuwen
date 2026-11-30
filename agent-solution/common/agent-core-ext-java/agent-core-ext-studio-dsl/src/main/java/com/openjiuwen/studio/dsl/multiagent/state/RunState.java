/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.state;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.studio.dsl.multiagent.message.MessageEnvelope;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.AgentMessageQueue;
import com.openjiuwen.studio.dsl.multiagent.instance.MemberInstanceManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Cross-restart runner state (Python {@code core/state_manager/run_state.py:RunState}):
 * {@code message_queue_state} + {@code members_state} + {@code start_time} + {@code is_running}.
 *
 * <p>Python collects/restores the two halves via {@code asyncio.gather}; the sequential
 * collection here is observationally equivalent (both halves complete before return). Persistence
 * by {@code conversationId} is the host's job via FEAT-003 — this slice only defines the
 * structure and the save/restore contract.</p>
 *
 * @since 0.1.1
 */
public class RunState {
    private static final Logger LOG = Logger.getLogger(RunState.class.getName());

    private MessageQueueState messageQueueState = new MessageQueueState();
    private Map<String, Object> membersState = new LinkedHashMap<>();
    private String startTime;
    private boolean running;

    /**
     * messageQueueState.
     *
     * @return queue snapshot
     * @since 0.1.1
     */
    public MessageQueueState getMessageQueueState() {
        return messageQueueState;
    }

    /**
     * Sets messageQueueState.
     *
     * @param messageQueueState queue snapshot
     * @since 0.1.1
     */
    public void setMessageQueueState(MessageQueueState messageQueueState) {
        this.messageQueueState = messageQueueState;
    }

    /**
     * membersState.
     *
     * @return memberId → member state
     * @since 0.1.1
     */
    public Map<String, Object> getMembersState() {
        return membersState;
    }

    /**
     * Sets membersState.
     *
     * @param membersState memberId → member state
     * @since 0.1.1
     */
    public void setMembersState(Map<String, Object> membersState) {
        this.membersState = membersState;
    }

    /**
     * startTime.
     *
     * @return ISO start timestamp
     * @since 0.1.1
     */
    public String getStartTime() {
        return startTime;
    }

    /**
     * Sets startTime.
     *
     * @param startTime ISO start timestamp
     * @since 0.1.1
     */
    public void setStartTime(String startTime) {
        this.startTime = startTime;
    }

    /**
     * isRunning.
     *
     * @return running flag
     * @since 0.1.1
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Sets running.
     *
     * @param running running flag
     * @since 0.1.1
     */
    public void setRunning(boolean running) {
        this.running = running;
    }

    /**
     * Python {@code save_runner_state} parity — collects member states and the queue snapshot
     * into this state object.
     *
     * @param memberInstanceManager member manager
     * @param messageQueue message queue
     * @since 0.1.1
     */
    public void saveRunnerState(MemberInstanceManager memberInstanceManager, AgentMessageQueue messageQueue) {
        Map<String, Object> members = new LinkedHashMap<>();
        if (memberInstanceManager != null) {
            memberInstanceManager.getActiveMembers().forEach((memberId, member) -> {
                try {
                    members.put(memberId, member.getState().orElse(null));
                } catch (IllegalArgumentException | IllegalStateException | NullPointerException e) {
                    LOG.warning("Failed to collect member state for " + memberId + ": " + e.getMessage());
                }
            });
        }
        MessageQueueState queueState = messageQueue == null ? null : messageQueue.getState();
        if (!members.isEmpty()) {
            membersState = members;
        }
        if (queueState != null) {
            messageQueueState = queueState;
        }
    }

    /**
     * Python {@code restore_runner_state} parity — lazily loads each member instance and applies
     * its state, then restores the queue envelopes. Missing managers raise
     * {@code MULTI_AGENT_RUNNER_NOT_STARTED}; missing members are warned and skipped.
     *
     * @param messageQueue message queue
     * @param memberInstanceManager member manager
     * @since 0.1.1
     */
    public void restoreRunnerState(AgentMessageQueue messageQueue, MemberInstanceManager memberInstanceManager) {
        if (memberInstanceManager == null) {
            BaseError error = MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED
                    .buildError("Member instance manager must exist");
            LOG.severe(error.getMessage());
            throw error;
        }
        if (messageQueue == null) {
            BaseError error = MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED
                    .buildError("Message queue must exist");
            LOG.severe(error.getMessage());
            throw error;
        }
        if (membersState != null) {
            membersState.forEach((memberId, state) -> {
                try {
                    memberInstanceManager.getMemberInstance(memberId).ifPresentOrElse(
                            member -> member.loadState(unwrapMemberState(state)),
                            () -> LOG.warning("Member " + memberId + " does not exist, unable to restore state"));
                } catch (IllegalArgumentException | IllegalStateException | NullPointerException e) {
                    // the oracle aborts the whole restore (JiuWenBaseException(-1, ...)) when a
                    // member's load_state fails — only a missing member is skipped above
                    BaseError error = MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.buildError(
                            "Failed to restore member state for " + memberId + ": " + e.getMessage());
                    LOG.severe(error.getMessage());
                    throw error;
                }
            });
        }
        if (messageQueueState != null) {
            messageQueue.loadState(messageQueueState);
        }
    }

    /**
     * Undoes the {@code toDict} member-state wrapping: non-Map states were encoded via
     * {@link MessageEnvelope#serializeMessage} ({@code {type, data}}), so the restore path must
     * decode them back to the original value before handing them to
     * {@code member.loadState}. Map states pass through unwrapped by {@code toDict}; a map
     * shaped like an envelope is decoded, anything else is passed through as-is.
     *
     * @param state collected member state
     * @return decoded member state
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    private static Object unwrapMemberState(Object state) {
        if (!(state instanceof Map<?, ?> map)) {
            return state;
        }
        Object type = map.get("type");
        if (!(type instanceof String tag)) {
            return state;
        }
        switch (tag) {
            case "dict":
            case "list":
            case "primitive":
                // 解码失败（带 type 键的普通成员状态，非信封）时回退原 map —
                // 返回 null 会让 member.loadState(null) 静默清空成员状态
                return MessageEnvelope.deserializeMessage((Map<String, Object>) map).orElse(state);
            case "StreamData":
                return map.get("data") instanceof Map<?, ?> streamDataMap
                        ? com.openjiuwen.studio.dsl.multiagent.core.StreamData
                                .fromDict((Map<String, Object>) streamDataMap) : state;
            case "Message":
                return map.get("data") instanceof Map<?, ?> messageMap
                        ? com.openjiuwen.studio.dsl.multiagent.core.Message
                                .fromDict((Map<String, Object>) messageMap) : state;
            default:
                return state;
        }
    }

    /**
     * Serializable map (member states type-tagged via the envelope serializer).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("message_queue_state", messageQueueState == null ? null : messageQueueState.toDict());
        Map<String, Object> serializedMembers = new LinkedHashMap<>();
        membersState.forEach((memberId, state) -> serializedMembers.put(memberId, state instanceof Map<?, ?>
                ? state : MessageEnvelope.serializeMessage(state)));
        map.put("members_state", serializedMembers);
        map.put("start_time", startTime);
        map.put("is_running", running);
        return map;
    }

    /**
     * Python {@code load_from_redis}-style restore from a serialized map.
     *
     * @param data serialized map
     * @return restored run state
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static RunState fromDict(Map<String, Object> data) {
        RunState state = new RunState();
        if (data == null) {
            return state;
        }
        Object queueState = data.get("message_queue_state");
        if (queueState instanceof Map<?, ?> queueMap) {
            state.messageQueueState = MessageQueueState.fromDict((Map<String, Object>) queueMap);
        }
        Object members = data.get("members_state");
        if (members instanceof Map<?, ?> membersMap) {
            state.membersState = new LinkedHashMap<>((Map<String, Object>) membersMap);
        }
        state.startTime = data.get("start_time") == null ? null : String.valueOf(data.get("start_time"));
        state.running = Boolean.TRUE.equals(data.get("is_running"))
                || "true".equalsIgnoreCase(String.valueOf(data.get("is_running")));
        return state;
    }
}
