/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import java.util.Optional;

/**
 * Message sub types of the controller's internal messaging, mirroring the Python
 * {@code jiuwen/controller/common/message_type.py:MessageSubType} values.
 *
 * @since 0.1.1
 */
public enum MessageSubType {
    /**
     * No sub type.
     */
    NONE("none"),

    /**
     * Plugin parameter missing.
     */
    PLUGIN_PARAM_MISS("plugin_param_miss"),

    /**
     * Plugin call confirmation.
     */
    PLUGIN_CALL_CONFIRM("plugin_call_confirm"),

    /**
     * Plugin parameter error.
     */
    PLUGIN_PARAM_ERROR("plugin_param_error"),

    /**
     * Questioner asked the user.
     */
    QUESTIONER_ASK("question_ask"),

    /**
     * Controller asked the user.
     */
    CONTROLLER_ASK("controller_ask"),

    /**
     * Global intent interrupt.
     */
    GLOBAL_INTENT("global_intent_interrupt"),

    /**
     * Task termination.
     */
    TERMINATE_TASK("terminate");

    private final String value;

    MessageSubType(String value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return string value
     * @since 0.1.1
     */
    public String getValue() {
        return value;
    }

    /**
     * Python {@code MessageSubType.from_string} parity — returns {@link #NONE} when unmatched.
     *
     * @param s string value
     * @return matching enum or {@link #NONE}
     * @since 0.1.1
     */
    public static MessageSubType fromString(String s) {
        for (MessageSubType type : values()) {
            if (type.value.equals(s)) {
                return type;
            }
        }
        return NONE;
    }

    /**
     * Strict lookup — empty when unmatched (mirrors the oracle {@code MessageSubType(...)}
     * ValueError-swallow in {@code from_dict}); {@link #fromString} keeps its NONE default for
     * other callers.
     *
     * @param s sub type text
     * @return 命中的枚举;未命中时返回 {@code Optional.empty()}
     * @since 0.1.1
     */
    public static Optional<MessageSubType> strictFromString(String s) {
        for (MessageSubType type : values()) {
            if (type.value.equals(s)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
