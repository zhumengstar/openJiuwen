/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

/**
 * 提供服务带出展示内容的业务扩展点。
 *
 * @since 0.1.0
 */
public interface ServiceLeadOutTextProvider {
    default String content(ServiceLeadOutContext context, ServiceLeadOut result) {
        return "";
    }

    /**
     * 生成单项服务带出的展示提示。
     *
     * @param context 当前服务带出生成上下文
     * @param item 待展示的服务带出条目
     * @return 该服务带出条目的展示提示
     */
    default String hint(ServiceLeadOutContext context, ServiceLeadOutItem item) {
        return item.hint();
    }
}
