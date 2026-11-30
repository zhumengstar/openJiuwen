/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 定义本地智能体委派的启动和续接接口。
 *
 * @since 0.1.0
 */
public interface LocalAgentDelegate {
    /**
     * 启动一次本地委派，返回真实中断或最终结果。
     *
     * @param session 当前请求所属会话
     * @param parentCallId 父智能体工具调用标识
     * @param request 待处理请求
     * @return 启动一次本地委派，返回真实中断或最终结果
     */
    Step start(AgentSessionApi session, String parentCallId, LocalExecutionRequest request);

    /**
     * 恢复此前挂起的本地委派，保留子智能体中断语义。
     *
     * @param session 当前请求所属会话
     * @param parentCallId 父智能体工具调用标识
     * @param answer 当前中断的响应内容
     * @return 恢复此前挂起的本地委派，保留子智能体中断语义
     */
    Step resume(AgentSessionApi session, String parentCallId, Object answer);

    record Step(InterruptRequest interruption, Object result, Map<String, Object> responseMetadata,
            Map<String, Object> completionFacts) {
        public Step(InterruptRequest interruption, Object result, Map<String, Object> responseMetadata) {
            this(interruption, result, responseMetadata, Map.of());
        }

        public Step {
            if ((interruption == null) == (result == null)) {
                throw new IllegalArgumentException("本地委派必须返回中断或结果之一");
            }
            responseMetadata = interruption != null || responseMetadata == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(responseMetadata));
            completionFacts = interruption != null || completionFacts == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(completionFacts));
        }
    }
}
