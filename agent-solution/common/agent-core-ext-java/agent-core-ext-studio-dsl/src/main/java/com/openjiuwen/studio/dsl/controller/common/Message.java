/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Message of the controller's internal messaging, mirroring the Python
 * {@code jiuwen/controller/common/message.py:Message} dataclass
 * {@code (message_type, content, runtime_data, sub_type, message_id)}.
 *
 * <p>{@code content} is either a plain text string or a structured map (Python
 * {@code Union[str, dict]}). Predicates mirror the Python properties
 * {@code is_workflow_interrupt} / {@code is_workflow_message} / {@code is_workflow_completion} /
 * {@code is_user_input} / {@code is_global_intent} / {@code is_plugin_param_miss} /
 * {@code is_plugin_call_confirm}. {@code toDict}/{@code fromDict} keep the Python snake_case
 * keys so messages survive the state round trip losslessly.</p>
 *
 * @since 0.1.1
 */
public class Message {
    private MessageType messageType;
    private Object content;
    private Map<String, Object> runtimeData;
    private MessageSubType subType;
    private String messageId;

    /**
     * Python {@code Message(message_type, content, runtime_data, sub_type)} parity; message id
     * is generated like Python's {@code uuid4}.
     *
     * @param messageType message type
     * @param content text or structured map
     * @param runtimeData metadata map, may be null
     * @param subType sub type, may be null
     * @since 0.1.1
     */
    public Message(MessageType messageType, Object content, Map<String, Object> runtimeData,
            MessageSubType subType) {
        this.messageType = messageType;
        this.content = content;
        this.runtimeData = runtimeData == null ? new LinkedHashMap<>() : runtimeData;
        this.subType = subType;
        this.messageId = UUID.randomUUID().toString();
    }

    /**
     * Python {@code is_workflow_interrupt} parity.
     *
     * @return whether this is a workflow interrupt message
     * @since 0.1.1
     */
    public boolean isWorkflowInterrupt() {
        return messageType == MessageType.WORKFLOW_INTERRUPT;
    }

    /**
     * Python {@code is_workflow_message} parity.
     *
     * @return whether this is a workflow message
     * @since 0.1.1
     */
    public boolean isWorkflowMessage() {
        return messageType == MessageType.WORKFLOW_MESSAGE;
    }

    /**
     * Python {@code is_workflow_completion} parity.
     *
     * @return whether this is a workflow completion message
     * @since 0.1.1
     */
    public boolean isWorkflowCompletion() {
        return messageType == MessageType.WORKFLOW_COMPLETION;
    }

    /**
     * Python {@code is_user_input} parity.
     *
     * @return whether this is a user input message
     * @since 0.1.1
     */
    public boolean isUserInput() {
        return messageType == MessageType.USER_INPUT;
    }

    /**
     * Python {@code is_global_intention} / {@code is_global_intent} parity — workflow interrupt
     * carrying the {@link MessageSubType#GLOBAL_INTENT} sub type.
     *
     * @return whether this is a global intent interrupt
     * @since 0.1.1
     */
    public boolean isGlobalIntention() {
        return messageType == MessageType.WORKFLOW_INTERRUPT && subType == MessageSubType.GLOBAL_INTENT;
    }

    /**
     * Alias of {@link #isGlobalIntention()} (Python defines both {@code is_global_intention} and
     * {@code is_global_intent} with identical bodies).
     *
     * @return whether this is a global intent interrupt
     * @since 0.1.1
     */
    public boolean isGlobalIntent() {
        return isGlobalIntention();
    }

    /**
     * Python {@code is_plugin_param_miss} parity.
     *
     * @return whether this is a plugin parameter miss interrupt
     * @since 0.1.1
     */
    public boolean isPluginParamMiss() {
        return messageType == MessageType.WORKFLOW_INTERRUPT && subType == MessageSubType.PLUGIN_PARAM_MISS;
    }

    /**
     * Python {@code is_plugin_call_confirm} parity.
     *
     * @return whether this is a plugin call confirm interrupt
     * @since 0.1.1
     */
    public boolean isPluginCallConfirm() {
        return messageType == MessageType.WORKFLOW_INTERRUPT && subType == MessageSubType.PLUGIN_CALL_CONFIRM;
    }

    /**
     * Python {@code workflow_id} property parity — reads {@code runtime_data["workflow_id"]}.
     *
     * @return associated workflow id or empty
     * @since 0.1.1
     */
    public Optional<String> workflowId() {
        Object id = runtimeData.get("workflow_id");
        return id == null ? Optional.empty() : Optional.of(String.valueOf(id));
    }

    /**
     * messageType.
     *
     * @return message type
     * @since 0.1.1
     */
    public MessageType getMessageType() {
        return messageType;
    }

    /**
     * Sets messageType.
     *
     * @param messageType message type
     * @since 0.1.1
     */
    public void setMessageType(MessageType messageType) {
        this.messageType = messageType;
    }

    /**
     * content.
     *
     * @return text or structured map
     * @since 0.1.1
     */
    public Object getContent() {
        return content;
    }

    /**
     * Sets content.
     *
     * @param content text or structured map
     * @since 0.1.1
     */
    public void setContent(Object content) {
        this.content = content;
    }

    /**
     * runtimeData.
     *
     * @return metadata map, never null
     * @since 0.1.1
     */
    public Map<String, Object> getRuntimeData() {
        return runtimeData;
    }

    /**
     * Sets runtimeData.
     *
     * @param runtimeData metadata map
     * @since 0.1.1
     */
    public void setRuntimeData(Map<String, Object> runtimeData) {
        this.runtimeData = runtimeData == null ? new LinkedHashMap<>() : runtimeData;
    }

    /**
     * subType.
     *
     * @return sub type, may be null
     * @since 0.1.1
     */
    public MessageSubType getSubType() {
        return subType;
    }

    /**
     * Sets subType.
     *
     * @param subType sub type, may be null
     * @since 0.1.1
     */
    public void setSubType(MessageSubType subType) {
        this.subType = subType;
    }

    /**
     * messageId.
     *
     * @return message id
     * @since 0.1.1
     */
    public String getMessageId() {
        return messageId;
    }

    /**
     * Sets messageId.
     *
     * @param messageId message id
     * @since 0.1.1
     */
    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }

    /**
     * Python {@code to_dict} parity (snake_case keys {@code type/content/message_id/metadata},
     * plus {@code sub_type} when present).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", messageType == null ? null : messageType.getValue());
        result.put("content", content);
        result.put("message_id", messageId);
        result.put("metadata", new LinkedHashMap<>(runtimeData));
        if (subType != null) {
            result.put("sub_type", subType.getValue());
        }
        return result;
    }

    /**
     * Python {@code from_dict} parity — unknown types raise (Python propagates the
     * {@code ValueError}), unknown sub types are dropped to {@code null} (Python swallows the
     * {@code ValueError} and {@code to_dict} omits the key); missing type defaults to
     * {@link MessageType#USER_INPUT}.
     *
     * @param data serialized message map
     * @return restored message
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static Message fromDict(Map<String, Object> data) {
        MessageType messageType;
        Object typeValue = data == null ? null : data.get("type");
        if (typeValue == null || String.valueOf(typeValue).isEmpty()) {
            // oracle: data.get("type") falsy → USER_INPUT(message.py:109-111)
            messageType = MessageType.USER_INPUT;
        } else {
            // oracle: MessageType(data["type"]) 未知值抛 ValueError,不回落
            messageType = MessageType.fromString(String.valueOf(typeValue));
        }

        MessageSubType subType = null;
        Object subTypeValue = data == null ? null : data.get("sub_type");
        if (subTypeValue != null) {
            // oracle: MessageSubType(...) 未命中吞 ValueError → sub_type 保持 None,
            // to_dict 不写该键;"none" 是合法成员保持 NONE
            subType = MessageSubType.strictFromString(String.valueOf(subTypeValue)).orElse(null);
        }

        Map<String, Object> runtimeData = new LinkedHashMap<>();
        Object metadata = data == null ? null : data.get("metadata");
        if (metadata instanceof Map<?, ?> map) {
            runtimeData.putAll((Map<String, Object>) map);
        }

        Message msg = new Message(
                messageType,
                data == null ? "" : data.get("content"),
                runtimeData,
                subType);

        Object messageId = data == null ? null : data.get("message_id");
        if (messageId != null) {
            msg.messageId = String.valueOf(messageId);
        }
        return msg;
    }
}
