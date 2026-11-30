/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.advice;

import com.wealthpilot.domain.skill.SkillConflictException;
import com.wealthpilot.domain.skill.SkillNotFoundException;
import com.wealthpilot.domain.skill.SkillValidationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常 → FastAPI 风格错误体 {"detail": "..."}（前端契约依赖该形状，
 * 对齐 Python 基线 backend/app/api/auth.py 与 FastAPI HTTPException 的响应体）。
 *
 * <p>错误体一律 LinkedHashMap（键为字面量 "detail"，不受全局 SNAKE_CASE 命名策略影响）。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {
    /**
     * ResponseStatusException → 保持原状态码，detail=reason（控制器内主动抛出的 404/409 等业务语义）
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex) {
        HttpStatus status = HttpStatus.valueOf(ex.getStatusCode().value());
        String detail = ex.getReason() != null && !ex.getReason().isBlank()
                ? ex.getReason()
                : status.getReasonPhrase();
        return ResponseEntity.status(status).body(detailBody(detail));
    }

    /**
     *
     * @Valid 请求体校验失败 → 400，detail=首个字段错误消息（FastAPI 422 的简化对齐，契约定为 400）
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(fieldError -> fieldError.getDefaultMessage() != null && !fieldError.getDefaultMessage().isBlank()
                        ? fieldError.getDefaultMessage()
                        : fieldError.getField() + " 不合法")
                .orElse("请求参数不合法");
        return ResponseEntity.badRequest().body(detailBody(detail));
    }

    /**
     * 唯一约束等数据完整性冲突（models.name / mcp_servers.name UNIQUE）→ 409
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> handleDataIntegrity(DataIntegrityViolationException ex) {
        log.warn("Data integrity violation: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(detailBody("名称已存在"));
    }

/**
 *
 * handleSkillNotFound.
 *
 */

    /**
     * 技能域异常（domain/skill，文件系统真源）→ FastAPI 语义映射：
     * SkillValidationException 400 / SkillNotFoundException 404 / SkillConflictException 409，
     * detail=异常消息（与 Python admin_skills.py 各 HTTPException detail 文案逐字一致）。
     */
    @ExceptionHandler(SkillValidationException.class)
    public ResponseEntity<Map<String, Object>> handleSkillValidation(SkillValidationException ex) {
        return ResponseEntity.badRequest().body(detailBody(ex.getMessage()));
    }

    /**
     * handleSkillNotFound.
     *
     * @param ex ex
     * @return result
     */
    @ExceptionHandler(SkillNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleSkillNotFound(SkillNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(detailBody(ex.getMessage()));
    }

    /**
     * handleSkillConflict.
     *
     * @param ex ex
     */

    @ExceptionHandler(SkillConflictException.class)
    public ResponseEntity<Map<String, Object>> handleSkillConflict(SkillConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(detailBody(ex.getMessage()));
    }

    /**
     * 未知路径 / 静态资源缺失 → 404 {"detail":"Not Found"}（对齐 FastAPI 默认 404 体）。
     * 必须显式处理：否则会被下面的 Exception 兜底吞成 500（advice 优先级高于 MVC 默认解析器）。
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(detailBody("Not Found"));
    }

    /**
     * 方法不支持 → 405（对齐 FastAPI 默认 405 形状）
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(detailBody("Method Not Allowed"));
    }

    /**
     * 兜底 → 500 {"detail":"内部错误"} + error log（不向前端泄漏异常细节）
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception ex) {
        log.error("Unhandled exception", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(detailBody("内部错误"));
    }

    private Map<String, Object> detailBody(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", message);
        return body;
    }
}
