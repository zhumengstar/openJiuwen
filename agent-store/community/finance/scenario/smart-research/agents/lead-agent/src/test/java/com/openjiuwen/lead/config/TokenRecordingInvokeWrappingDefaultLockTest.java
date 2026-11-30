/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 流式开关默认值锁 —— 防「对话框流式输出」再次被静默关掉。
 *
 * <p>背景（2026-10-13）：{@code writing.invoke-wrapping.enabled} 在 2026-09-24 A++ 转正
 * （{@code d2de72df7}）时被置为默认 {@code true}，代价是 stream 被包装成单 chunk、
 * <b>对话框失去流式输出</b>。灰度上一直靠服务器 start-lead.sh 里的
 * {@code -Dwriting.invoke-wrapping.enabled=false} 手工救回，但该参数<b>仓库零记录</b>，
 * 换环境/重建即静默丢失。现已把代码默认反转为 {@code false}，本测试把该默认值钉住。
 *
 * <p>为什么锁注解字面量而不是跑 Spring 上下文：本类要锁的就是「<b>版本受控的默认值</b>」本身——
 * 只要 {@code @Value} 的缺省段不是 {@code false}，无论谁来翻转都会红。
 */
class TokenRecordingInvokeWrappingDefaultLockTest {
    @Test
    void defaultOffInvokeWrapping_keepsDialogStreamingOutput() throws Exception {
        Field f = TokenRecordingConfig.class.getDeclaredField("isInvokeWrappingEnabled");
        Value v = f.getAnnotation(Value.class);

        assertNotNull(v, "isInvokeWrappingEnabled 必须由 @Value 注入（缺省段=版本受控默认值）");
        assertEquals("${writing.invoke-wrapping.enabled:false}", v.value(),
                "默认必须为 false（保留流式）。改成 true 会让对话框静默失去流式输出——"
                        + "若确需 A++ 换行无损，请由 .env 显式置 WRITING_INVOKE_WRAPPING_ENABLED=true，不要动默认值。");
    }
}
