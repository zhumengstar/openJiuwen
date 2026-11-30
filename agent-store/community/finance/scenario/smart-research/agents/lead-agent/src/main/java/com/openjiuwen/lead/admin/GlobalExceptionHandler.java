/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常处理 — 统一错误响应形状 {@code {"status":code,"message":...}}。
 * 
 * <ul>
 *   <li>IllegalArgumentException → 400 + 校验原因（Skill 上传校验失败等，原默认 500）。</li>
 *   <li>ResponseStatusException → 按 reason 的状态码 + reason 进 message。
 *       否则 Spring Boot 默认 include-message=never，ResponseStatusException 的 reason
 *       （如"用户未绑定岗位"/"用户已禁用"）不会进响应体，前端拿不到真实原因。</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    /**
     * 执行 handleIllegalArgument 相关逻辑。
     *
     * @param e 异常。
     * @return 返回处理结果。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("message", e.getMessage()));
    }

    /**
     * 处理响应状态。
     *
     * @param e 异常。
     * @return 返回处理响应状态的结果。
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException e) {
        HttpStatus status = HttpStatus.valueOf(e.getStatusCode().value());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status.value());
        body.put("message", e.getReason() != null ? e.getReason() : status.getReasonPhrase());
        return ResponseEntity.status(status).body(body);
    }
}
