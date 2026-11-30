/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Agent wrapper classifying the underlying agent's stream chunks into control-flow messages (L2
 * §4.5, Python {@code core/member.py:Member}).
 *
 * <p>Classification mirrors the Python predicates exactly — a chunk is a control signal only when
 * it is a {@link StreamData} frame carrying the corresponding {@link StreamCode} value (14000 →
 * HANDOFF, 15000 → INTERRUPT, -1 → ERROR); everything else is a {@code STREAM} frame (non-
 * {@code StreamData} chunks are wrapped into a code-0 frame to keep {@code Message.data} typed).
 * The underlying agent's streaming is driven by the host / §3 node executors.</p>
 *
 * @since 0.1.1
 */
public class Member {
    private static final Logger LOG = Logger.getLogger(Member.class.getName());

    private final String memberId;
    private final MemberAgent agent;

    /**
     * Python {@code Member(member_id, agent_instance)} parity.
     *
     * @param memberId member id
     * @param agent underlying agent instance, may be null (member yields nothing)
     * @since 0.1.1
     */
    public Member(String memberId, MemberAgent agent) {
        this.memberId = memberId;
        this.agent = agent;
    }

    /**
     * memberId.
     *
     * @return member id
     * @since 0.1.1
     */
    public String getMemberId() {
        return memberId;
    }

    /**
     * Python {@code on_messages_stream} parity — for each dispatch message, streams the
     * underlying agent's chunks lazily, classified into {@link Message}s. Agent failures produce
     * one ERROR {@code Message} (Python parity payload {@code {message, node_name:"控制器"}}
     * plus the stable {@code reason} discriminator: {@code AGENT_DISPATCH_FAILED} when opening
     * the agent stream fails, {@code MESSAGE_PROCESSING_FAILED} when iterating/classifying
     * chunks fails; payload additionally carries the failing member's {@code agentId} — and
     * continue with the next message instead of breaking the stream.
     *
     * @param messages dispatch messages (each a dict-like map)
     * @param context dispatch context ({@code sender}/{@code message_id}/{@code recipient})
     * @return classified control-flow message iterator
     * @since 0.1.1
     */
    public Iterator<Message> onMessagesStream(List<Object> messages, Map<String, Object> context) {
        if (agent == null) {
            return List.<Message>of().iterator();
        }
        return new ClassifiedIterator(messages == null ? List.of() : List.copyOf(messages));
    }

    /**
     * Python {@code get_state} parity — delegates to the underlying agent.
     *
     * @return opaque agent state or empty
     * @since 0.1.1
     */
    public Optional<Object> getState() {
        return agent == null ? Optional.empty() : Optional.ofNullable(agent.getState());
    }

    /**
     * Python {@code load_state} parity — delegates to the underlying agent.
     *
     * @param state previously saved agent state
     * @since 0.1.1
     */
    public void loadState(Object state) {
        if (agent != null) {
            agent.loadState(state);
        }
    }

    private static boolean isHandoffMessage(Object chunk) {
        return chunk instanceof StreamData streamData
                && streamData.getCode() == StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue();
    }

    private static boolean isInterruptMessage(Object chunk) {
        return chunk instanceof StreamData streamData
                && streamData.getCode() == StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue();
    }

    private static boolean isErrorMessage(Object chunk) {
        return chunk instanceof StreamData streamData && streamData.getCode() == StreamCode.ERROR.getValue();
    }

    private static Map<String, Object> metadataFor(Object sourceMessage, String error) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("source_message", sourceMessage);
        if (error != null) {
            metadata.put("error", Boolean.TRUE);
            metadata.put("exception", error);
        }
        return metadata;
    }

    private static Message errorFrame(String memberId, Object sourceMessage, RuntimeException cause,
            MultiAgentReasonCode reason) {
        String errorMessage = "Error occurred while processing message: " + cause.getMessage();
        LOG.warning(errorMessage);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", errorMessage);
        payload.put("node_name", "控制器");
        payload.put("reason", reason.name());
        // 验收契约（issue #241）：稳定 reason 与失败成员标识同层共存，调用方无需解析
        // 外层 Message 即可定位失败成员；只增字段，不删既有 message/node_name/reason。
        payload.put("agentId", memberId);
        return new Message(MemberMessageType.ERROR, memberId,
                new StreamData(StreamCode.ERROR.getValue(), StreamDataMsg.FAIL.getValue(), payload, ""),
                null, metadataFor(sourceMessage, errorMessage));
    }

    /**
     * Lazy iterator over messages × agent chunks, classifying one chunk per pull.
     */
    private final class ClassifiedIterator implements Iterator<Message> {
        private final List<Object> messages;
        private int messageIndex;
        private Iterator<Object> chunks;
        private Message buffered;

        private ClassifiedIterator(List<Object> messages) {
            this.messages = messages;
        }

        @Override
        @SuppressWarnings("java:S2221") // C4 兜底：RuntimeException 须转 error frame 不能穿透泵线程（见两处 catch 注释）
        public boolean hasNext() {
            while (buffered == null) {
                if (chunks != null) {
                    try {
                        if (!chunks.hasNext()) {
                            chunks = null;
                            continue;
                        }
                        buffered = classify(messages.get(messageIndex - 1), chunks.next());
                        return true;
                    } catch (RuntimeException e) {
                        // C4: 任何非预期运行时异常（ClassCastException/UOE/...）都转成
                        // error frame 继续消费，而不是让异常穿透到泵线程杀死循环。
                        chunks = null;
                        buffered = errorFrame(memberId, messages.get(messageIndex - 1), e,
                                MultiAgentReasonCode.MESSAGE_PROCESSING_FAILED);
                        return true;
                    }
                }
                if (messageIndex >= messages.size()) {
                    return false;
                }
                Object message = messages.get(messageIndex);
                messageIndex++;
                try {
                    chunks = openAgentStream(message);
                } catch (RuntimeException e) {
                    buffered = errorFrame(memberId, message, e,
                            MultiAgentReasonCode.AGENT_DISPATCH_FAILED);
                    return true;
                }
            }
            return true;
        }

        @Override
        public Message next() {
            if (!hasNext()) {
                throw new NoSuchElementException("Member stream exhausted");
            }
            Message message = buffered;
            buffered = null;
            return message;
        }

        private Iterator<Object> openAgentStream(Object message) {
            Map<String, Object> kwargs = message instanceof Map<?, ?> map ? asStringMap(map)
                    : new LinkedHashMap<>();
            AgentGroupSession session = kwargs.get("session") instanceof AgentGroupSession sessionApi
                    ? sessionApi : null;
            return agent.astream(kwargs, session);
        }

        private Message classify(Object sourceMessage, Object chunk) {
            MemberMessageType type;
            if (isHandoffMessage(chunk)) {
                type = MemberMessageType.HANDOFF;
            } else if (isInterruptMessage(chunk)) {
                type = MemberMessageType.INTERRUPT;
            } else if (isErrorMessage(chunk)) {
                type = MemberMessageType.ERROR;
            } else {
                type = MemberMessageType.STREAM;
            }
            return new Message(type, memberId,
                    chunk instanceof StreamData streamData ? streamData
                            : new StreamData(0, null, chunk, ""),
                    null, metadataFor(sourceMessage, null));
        }
    }

    private static Map<String, Object> asStringMap(Map<?, ?> map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }
}
