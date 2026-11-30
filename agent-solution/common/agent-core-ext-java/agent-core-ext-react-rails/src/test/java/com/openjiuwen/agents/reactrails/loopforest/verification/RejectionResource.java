/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.verification;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 拒绝消息资源加载器（测试侧单一真源入口）。
 *
 * <p>同源纪律：断言须读资源文件本体，防硬编码副本漂移后全套静默绿。
 * 本类让所有测试从 {@code /prompts/veto-rejection.txt} 读真源——资源改动
 * 立即 RED，结构上消灭双源漂移。
 *
 * @since 2026-08
 */
final class RejectionResource {
    private RejectionResource() {
    }

    /**
     * 加载拒绝消息资源。
     *
     * @return 资源全文（trim）
     * @throws IllegalStateException 资源缺失（承重——不许静默回退硬编码）
     */
    static String load() {
        try (InputStream in = VetoRail.class
                .getResourceAsStream("/com/openjiuwen/agents/reactrails/loopforest/prompts/veto-rejection.txt")) {
            if (in == null) {
                throw new IllegalStateException("veto-rejection.txt missing from classpath — 真源不可缺");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException | IllegalStateException e) {
            throw new IllegalStateException("failed to load veto-rejection.txt", e);
        }
    }
}