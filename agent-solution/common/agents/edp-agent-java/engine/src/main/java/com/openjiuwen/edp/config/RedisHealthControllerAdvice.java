/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import com.openjiuwen.service.spec.dto.HealthResponse;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 拦截 /health 端点响应，在进程状态不可用时将 status 改为 unhealthy 并返回 HTTP 503。
 * 使注册中心 MvpHealthProbeScheduler 通过 HTTP 状态码感知故障，摘除流量。
 *
 * <p>FEAT-053（DEC-03）：自建 Redis PING 探测（线程池 + 2s 超时）已随统一接入删除——
 * Redis 连接与可用性观测归 agent-runtime 统一中间件诊断，本类仅保留
 * processUp=false → unhealthy + HTTP 503 映射；类名沿用历史调用方引用。</p>
 *
 * @since 2026-08-29
 */
@RestControllerAdvice
public class RedisHealthControllerAdvice implements ResponseBodyAdvice<HealthResponse> {
    @Override
    public boolean supports(MethodParameter returnType,
            Class converterType) {
        // 仅拦截返回 HealthResponse 类型的方法（即 HealthController.health()）
        return HealthResponse.class.isAssignableFrom(returnType.getParameterType());
    }

    @Override
    public HealthResponse beforeBodyWrite(HealthResponse payload, MethodParameter handlerMethod,
            MediaType selectedMediaType, Class selectedHttpMessageConverter,
            ServerHttpRequest httpRequest, ServerHttpResponse httpResponse) {
        // 仅进程不可用时降级改写：健康体与空体原样透出（空体交由 MVC 既有语义处理）
        if (payload != null && !payload.isProcessUp()) {
            payload.setStatus("unhealthy");
            httpResponse.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return payload;
    }
}
