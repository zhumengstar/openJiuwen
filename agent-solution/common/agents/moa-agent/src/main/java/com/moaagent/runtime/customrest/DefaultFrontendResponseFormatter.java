/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 使用框架默认信封封装结构化前端输出。
 *
 * @since 0.1.0
 */
public final class DefaultFrontendResponseFormatter implements FrontendResponseFormatter {
    @Override
    public Response format(Request request) {
        return new Response(request.output().type(), request.output().content(),
                envelope(request, request.output().payload()), request.sseType());
    }

    /**
     * 封装前端响应的公共信封字段。
     *
     * @param request 当前输出事件及协议封装上下文
     * @param data 需要放入响应信封的数据
     * @return 包含公共响应字段与业务数据的响应信封
     */
    public static Map<String, Object> envelope(Request request, Object data) {
        var context = request.context();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", request.success());
        Object agentId = context.body().get("agent_id");
        result.put("agent_id", agentId != null && !String.valueOf(agentId).isBlank() ? String.valueOf(agentId)
                : context.pathVariables().getOrDefault("agent_id", ""));
        result.put("conversation_id", context.pathVariables().getOrDefault("conversation_id", ""));
        result.put("output", "");
        result.put("error", request.error());
        result.put("execution_time", "");
        result.put("custom_rsp_data", data);
        return result;
    }
}
