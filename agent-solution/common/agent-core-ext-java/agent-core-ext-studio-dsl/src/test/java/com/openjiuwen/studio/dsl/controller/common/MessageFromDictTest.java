/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * D-12/D-13 parity:from_dict 未知 type 抛错、未知 sub_type 落 null 且 to_dict 省略。
 *
 * @since 0.1.1
 */
class MessageFromDictTest {
    @Test
    void unknownTypeThrowsInsteadOfFallingBackToUserInput() {
        // oracle: MessageType("bogus") → ValueError 未捕获向上传播
        assertThatThrownBy(() -> Message.fromDict(Map.of("type", "bogus", "content", "x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingOrEmptyTypeDefaultsToUserInput() {
        // oracle: data.get("type") falsy → USER_INPUT
        assertThat(Message.fromDict(Map.of("content", "x")).getMessageType())
                .isEqualTo(MessageType.USER_INPUT);
        assertThat(Message.fromDict(Map.of("type", "", "content", "x")).getMessageType())
                .isEqualTo(MessageType.USER_INPUT);
    }

    @Test
    void unknownSubTypeFallsToNullAndIsOmittedOnToDict() {
        Message msg = Message.fromDict(Map.of(
                "type", "workflow_interrupt", "sub_type", "unknown_thing", "content", ""));
        assertThat(msg.getSubType()).isNull();
        assertThat(msg.toDict()).doesNotContainKey("sub_type");
    }

    @Test
    void explicitNoneSubTypeRoundTrips() {
        // "none" 是 oracle MessageSubType 合法成员(message_type.py:41)
        Message msg = Message.fromDict(Map.of(
                "type", "workflow_interrupt", "sub_type", "none", "content", ""));
        assertThat(msg.getSubType()).isEqualTo(MessageSubType.NONE);
        assertThat(msg.toDict()).containsEntry("sub_type", "none");
    }
}
