/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.policy;

import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.RoutingServices;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.Map;

/**
 * 决定需要重新分析的新请求如何处理；任务恢复、唯一显式意图和 TARGET/COMPOSE 交接由框架优先处理。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface RequestRoutingPolicy {
    /**
     * 结合输入、候选及业务策略决定本次请求的处理路径。
     *
     * @param request 当前业务请求
     * @param services 框架提供的请求级分析服务，可按需调用；委托默认策略时继续复用本轮缓存
     * @return 当前请求的快路径、慢路径、候选选择或直接应答决策
     */
    IntentRouter.Decision route(Request request, RoutingServices services);

    record Request(String query, String explicitIntent, AgentSessionApi session, Map<String, Object> serviceLeadOut) {
        public Request {
            serviceLeadOut = IntentHandoff.projection(serviceLeadOut);
        }
    }
}
