/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

/**
 * DeepAgent 构建的注入式封装：把静态工厂 {@link HarnessFactory#createDeepAgent(DeepAgentConfig)}
 * 包成可 mock 的实例方法，便于 DeepAgentRuntimeTest 不触碰真实 SDK/网关。
 *
 * <p>默认实现 {@link DefaultAgentStreamFactory} 直调 HarnessFactory。</p>
 *
 * @since 0.1.0
 */
public interface AgentStreamFactory {
    /**
     * create.
     *
     * @param config config
     * @return result
     */
    DeepAgent create(DeepAgentConfig config);

    /**
     * 默认实现：直接委托 SDK 静态工厂。
     */
    class DefaultAgentStreamFactory implements AgentStreamFactory {
        /**
         * create.
         *
         * @param config config
         * @return result
         */
        @Override
        public DeepAgent create(DeepAgentConfig config) {
            return HarnessFactory.createDeepAgent(config);
        }
    }
}
