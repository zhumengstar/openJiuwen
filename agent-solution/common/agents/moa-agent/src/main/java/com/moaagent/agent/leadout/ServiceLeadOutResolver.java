/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import java.util.Optional;

/**
 * 业务可替换的服务带出解析 SPI。Resolver 只负责从结构化业务上下文产生候选结果，目录和风险校验由基座完成。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface ServiceLeadOutResolver {
    /**
     * 根据已完成任务和业务执行结果解析服务带出。
     *
     * @param context 只读服务带出上下文
     * @return 结构化带出结果；无结果时返回空
     */
    Optional<ServiceLeadOut> resolve(ServiceLeadOutContext context);
}
