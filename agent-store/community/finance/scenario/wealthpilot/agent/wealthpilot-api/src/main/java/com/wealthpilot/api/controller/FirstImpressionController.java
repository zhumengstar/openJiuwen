/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.wealthpilot.agent.impression.ImpressionService;
import com.wealthpilot.api.sse.SseStreamPump;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;

/**
 * 客户初印象 SSE 端点（计划 Phase 4 重写；对齐 Python backend/app/api/customers.py
 * customer_first_impression_stream）。
 *
 * <p>GET /api/customers/{customerId}/first-impression/stream → SseEmitter(75s)：
 * ImpressionService 事件流经 SseStreamPump 泵成 data-only 帧——{type:text} 增量正文 →
 * {type:done}；缓存命中整段一次性回放；业务失败一律折叠为 {type:error} 帧后仍发 done
 * 收尾（绝不 completeWithError）。</p>
 *
 * <p>相对 Phase 3a 最小胶水的改动（计划明确要求）：删除客户不存在路径的
 * Executors.newSingleThreadExecutor() 每请求线程泄漏；删除本地 IMPRESSION_PROMPT
 * 常量（逐字版移交 agent 模块 ImpressionPrompt）与 AgentRuntime 依赖——初印象不走
 * DeepAgent/ReAct，直连 impression 模型 one-shot。旧 session_id 查询参数一并移除
 * （Python 端点无此参数，前端也不发送）。</p>
 *
 * <p>前端看门狗（15s 响应头 + 12s 无完整帧，frontend/src/api.ts runImpression）由
 * 服务端 15s 停滞守卫先行触发 error 帧兜底（计划 Phase 4）。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api/customers/{customerId}/first-impression")
@RequiredArgsConstructor
@Slf4j
public class FirstImpressionController {
    /**
     * 初印象 SSE 超时（计划定值 75s：服务端 60s 总守卫 + error/done 帧收尾余量；MVC async timeout=-1，emitter 自管）
     */
    static final long IMPRESSION_TIMEOUT_MS = 75_000L;

    private final ImpressionService impressionService;

    /**
     * streamFirstImpression.
     *
     * @param customerId customerId
     * @param response response
     * @return result
     */

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamFirstImpression(@PathVariable Integer customerId, HttpServletResponse response) {
        // Python StreamingResponse headers：no-cache + 关 nginx 缓冲
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        SseEmitter emitter = new SseEmitter(IMPRESSION_TIMEOUT_MS);
        ImpressionStreamState state = new ImpressionStreamState(emitter, customerId);
        SseStreamPump.pump(emitter, impressionService.stream(customerId), state);

        // 线程池拒绝（Phase 3b SessionController 同款模式）：拒绝同步到达时 emitter 尚未返回，
        // 仍可改抛 503 JSON；异步到达时 emitter 已交给 MVC，onAgentError 已发 error+done 帧收尾。
        if (state.rejection != null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "服务繁忙");
        }
        return emitter;
    }

    /**
     * 泵回调：初印象无 DB 落库（进程内缓存由 ImpressionService 自管），onComplete 空操作；
     * 业务失败已在服务内折叠为 {type:error} 事件帧走 onComplete 路径，此处 onAgentError
     * 只兜线程池拒绝与意外异常。
     */
    private final class ImpressionStreamState implements SseStreamPump.StreamHandlers {
        private final SseEmitter emitter;
        private final int customerId;

        /**
         * subscribe 期线程池拒绝标记（非 null 且同步到达 → controller 抛 503 服务繁忙）
         */
        volatile Throwable rejection;

        ImpressionStreamState(SseEmitter emitter, Integer customerId) {
            this.emitter = emitter;
            this.customerId = customerId == null ? 0 : customerId;
        }

        /**
         * onAgentError.
         *
         * @param t t
         */
        @Override
        public void onAgentError(Throwable t) {
            // isRejection 复用 SessionController 的包内判定（Phase 3b 交接：同包直接复用）
            boolean rejected = SessionController.isRejection(t);
            if (rejected) {
                rejection = t;
            }
            log.error("First impression stream error for customer {}", customerId, t);
            String message = rejected ? "服务繁忙"
                    : (t.getMessage() != null && !t.getMessage().isBlank()
                            ? t.getMessage() : t.getClass().getSimpleName());
            sendQuietly(SseStreamPump.errorFrame(message));
            sendQuietly(SseStreamPump.doneFrame());
            completeQuietly();
        }

        /**
         * onComplete.
         */
        @Override
        public void onComplete() {
            // 无落库；done 帧与 emitter.complete() 由泵负责
        }

        /**
         * onDisconnect.
         */
        @Override
        public void onDisconnect() {
            log.info("First impression SSE client disconnected for customer {} (nothing to persist)", customerId);
        }

        private void sendQuietly(Map<String, Object> frame) {
            try {
                SseStreamPump.sendFrame(emitter, frame);
            } catch (IOException | IllegalStateException e) {
                log.warn("First impression SSE frame send failed for customer {}: {}", customerId, e.toString());
            }
        }

        private void completeQuietly() {
            try {
                emitter.complete();
            } catch (RuntimeException e) {
                log.debug("SSE emitter complete failed (ignored): {}", e.toString());
            }
        }
    }
}
