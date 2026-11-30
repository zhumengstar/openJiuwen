/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ChatCommand;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.ReasoningEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.dto.ChatRequestDto;
import com.wealthpilot.api.dto.MemoryDto;
import com.wealthpilot.api.dto.MessageDto;
import com.wealthpilot.api.dto.SessionCreateDto;
import com.wealthpilot.api.dto.SessionDto;
import com.wealthpilot.api.dto.SessionPatchDto;
import com.wealthpilot.api.sse.SseStreamPump;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.CustomerMemory;
import com.wealthpilot.domain.entity.Session;
import com.wealthpilot.domain.service.MemoryExtractor;
import com.wealthpilot.domain.store.MemoryStore;
import com.wealthpilot.domain.store.MessageStore;
import com.wealthpilot.domain.store.SessionStore;
import com.wealthpilot.mcp.McpClient;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/**
 * 会话域控制器（重写自旧 Map 包装版，逐端点对齐 Python backend/app/api/sessions.py
 * 与 frontend/src/api.ts 契约）：
 *
 * <ul>
 * <li>GET /api/customers/{id}/sessions → List&lt;SessionDto&gt; 裸数组（include_archived 支持）</li>
 * <li>POST /api/customers/{id}/sessions → 201 SessionDto 裸对象</li>
 * <li>PATCH /api/sessions/{id} → SessionDto；DELETE → 204 + runtime.dropAgent</li>
 * <li>GET /api/sessions/{id}/messages 与 /api/customers/{id}/sessions/{sid}/messages → List&lt;MessageDto&gt;</li>
 * <li>GET /api/customers/{id}/memory → List&lt;MemoryDto&gt;（先验客户存在）</li>
 * <li>POST /api/sessions/{id}/chat → SSE（data-only 帧，SseStreamPump 泵送）</li>
 * </ul>
 *
 * <p>已删除的非契约端点（前端只用 /api/customers/{id}/sessions 形态）：
 * GET /api/sessions（Map 包装版）、POST /api/sessions（customer_id query 版）、
 * GET /api/sessions/{id}（Python 基线无此端点）。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
@Slf4j
public class SessionController {
    /**
     * chat SSE 超时（毫秒）。SDK 任务循环单轮可达数分钟（glm-5.3 长思考），旧定值 600s 会在
     * 任务中途静默掐断 SSE（2026-09-08 卡死复盘）；现取 wealthpilot.agent.chat-stream-timeout-seconds
     * （默认 3600s，对齐 Python StreamingResponse 无超时语义）。SseEmitter 自管超时，
     * MVC async request-timeout=-1。
     */
    static long chatTimeoutMs(WealthpilotProperties properties) {
        return properties.getAgent().getChatStreamTimeoutSeconds() * 1000L;
    }

    /**
     * GET /api/customers/{id}/memory 条数上限（Python db.py list_memory limit=50）
     */
    static final int MEMORY_LIMIT = 50;

    private final SessionStore sessionStore;
    private final MessageStore messageStore;
    private final MemoryStore memoryStore;
    private final AgentRuntime agentRuntime;
    private final McpClient mcpClient;
    private final MemoryExtractor memoryExtractor;
    private final WealthpilotProperties properties;

    // ---------- 会话 CRUD ----------

    /**
     * Python sessions.py list_sessions：先 _validate_customer_exists，再按 updated_at DESC 返回裸数组
     */
    @GetMapping("/customers/{customerId}/sessions")
    public List<SessionDto> listCustomerSessions(
            @PathVariable Integer customerId,
            @RequestParam(value = "include_archived", required = false, defaultValue = "false") boolean includeArchived) {
        validateCustomerExists(customerId);
        return sessionStore.listSessions(customerId, includeArchived).stream()
                .map(SessionDto::from)
                .toList();
    }

    /**
     * Python sessions.py create_session（status_code=201）：title 缺省「新会话」由 SessionCreateDto/服务层兜底
     */
    @PostMapping("/customers/{customerId}/sessions")
    public ResponseEntity<SessionDto> createCustomerSession(@PathVariable Integer customerId,
                                                            @Valid @RequestBody SessionCreateDto dto) {
        validateCustomerExists(customerId);
        Session session = sessionStore.createSession(customerId, dto.getTitle());
        return ResponseEntity.status(HttpStatus.CREATED).body(SessionDto.from(session));
    }

    /**
     * Python sessions.py patch_session：不存在 → 404 会话不存在
     *
     * @param id id
     * @param dto dto
     * @return result
     */
    @PatchMapping("/sessions/{id}")
    public SessionDto patchSession(@PathVariable String id, @Valid @RequestBody SessionPatchDto dto) {
        Session session = sessionStore.updateSession(id, dto.getTitle(), dto.getStatus())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在"));
        return SessionDto.from(session);
    }

    /**
     * Python sessions.py delete_session（204）：级联删消息 + runtime.drop_agent 释放 agent 缓存
     *
     * @param id id
     * @return result
     */
    @DeleteMapping("/sessions/{id}")
    public ResponseEntity<Void> deleteSession(@PathVariable String id) {
        if (!sessionStore.deleteSession(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        agentRuntime.dropAgent(id);
        return ResponseEntity.noContent().build();
    }

    // ---------- 消息回放 ----------

    /**
     * Python sessions.py list_messages：session 404 校验后返回裸数组
     *
     * @param id id
     * @return result
     */
    @GetMapping("/sessions/{id}/messages")
    public List<MessageDto> listMessages(@PathVariable String id) {
        requireSession(id);
        return messageStore.listMessages(id).stream()
                .map(MessageDto::from)
                .toList();
    }

    /**
     * 前端历史用过的客户作用域别名（与 /api/sessions/{id}/messages 同语义）
     *
     * @param customerId customerId
     * @param id id
     * @return result
     */
    @GetMapping("/customers/{customerId}/sessions/{id}/messages")
    public List<MessageDto> listCustomerMessages(@PathVariable Integer customerId, @PathVariable String id) {
        requireSession(id);
        return messageStore.listMessages(id).stream()
                .map(MessageDto::from)
                .toList();
    }

    // ---------- 客户记忆查看（审计用） ----------

    /**
     * Python sessions.py customer_memory：先 _validate_customer_exists，
     * 再 store.list_memory(customer_id)——其实现为 created_at DESC LIMIT 50 后 [::-1]
     * 反转 → 返回升序（旧→新），此处等价复刻。
     *
     * @param customerId customerId
     * @return result
     */
    @GetMapping("/customers/{customerId}/memory")
    public List<MemoryDto> customerMemory(@PathVariable Integer customerId) {
        validateCustomerExists(customerId);
        List<CustomerMemory> recent = memoryStore.recent(customerId, MEMORY_LIMIT);
        List<MemoryDto> result = new ArrayList<>(recent.size());
        for (CustomerMemory memory : recent) {
            result.add(MemoryDto.from(memory));
        }
        Collections.reverse(result); // Python list_memory 的 [::-1]
        return result;
    }

    // ---------- 对话（SSE） ----------

    /**
     * Python sessions.py chat 的完整流程（含 event_stream 生成器的落库/记忆提取段）：
     * (1) session 404/归档 409 → (2) message 校验（ChatRequestDto 1~8000）→
     * (3) customerId 由服务端从 session 解析（隔离硬约束①，请求体不可指定）+ 客户 404 校验 +
     * _normalize_customer/customerName → (4) 先存 user 消息 → (5) 泵送（线程池拒绝 → 503 服务繁忙）→
     * (7) 收集 text/reasoning/tool_call/final → (8) onComplete 落库 assistant + 记忆提取 → done 帧。
     */
    @PostMapping(value = "/sessions/{id}/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@PathVariable String id,
                           @Valid @RequestBody ChatRequestDto dto,
                           HttpServletResponse response) {
        // Python StreamingResponse headers：no-cache + 关 nginx 缓冲
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        // (1) 会话校验
        Session session = requireSession(id);
        if (!"active".equals(session.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "会话已归档");
        }

        // (3) customerId 从 session 解析；客户不存在 → 404（Python _load_customer）
        Integer customerId = session.getCustomerId();
        Map<String, Object> customerFull = mcpClient.getCustomerFull(customerId).block();

        // Python _load_customer 仅判 is None：ok=true+data:{}（unwrapEnvelope 返回空 Map）放行，
        // customerName 回落 "?"；仅 Mono.empty()（ok=false → block()==null）→ 404
        if (customerFull == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "客户不存在");
        }

        // Python runtime.py AgentRuntime._normalize_customer：customer_detail 完整包取内层 customer
        Map<String, Object> customer = normalizeCustomer(customerFull);
        String customerName = customerName(customer);

        // (4) 先存 user 消息（Python：store.add_message 在 event_stream 之前）
        messageStore.addMessage(id, "user", dto.getMessage(), null, null);

        // (5)(9) emitter：超时取 wealthpilot.agent.chat-stream-timeout-seconds（默认 60 分钟）；
        // onTimeout/onError/onCompletion 清理钩子在 pump 内注册（Disposable 只有泵持有）
        SseEmitter emitter = new SseEmitter(chatTimeoutMs(properties));
        ChatStreamState state = new ChatStreamState(emitter, id, customerId);

        // (6)(7) runtime.chat 冷流 + doOnNext 收集（在泵发帧之前执行，对齐 Python 先收集再 yield）
        Flux<AgentEvent> events = agentRuntime
                .chat(new ChatCommand(id, customerId == null ? 0 : customerId, customerName, dto.getMessage()))
                .doOnNext(state::collect);
        SseStreamPump.pump(emitter, events, state);

        // 线程池拒绝（agentStreamExecutor SynchronousQueue+AbortPolicy 打满）：reactor 实证经
        // onError 同步到达（ReactorRejectedExecutionException），不从 subscribe() 抛出；
        // 此时 emitter 尚未返回、响应未提交 → 仍可走 advice 产出 503 JSON（计划：503 服务繁忙）。
        if (state.rejection != null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "服务繁忙");
        }
        return emitter;
    }

    // ---------- 客户解析（Python runtime.py 同名逻辑） ----------

    /**
     * Python AgentRuntime._normalize_customer：完整包（customer/assetInfo/...）取内层 customer 对象
     */
    static Map<String, Object> normalizeCustomer(Map<String, Object> full) {
        Object inner = full.get("customer");
        if (inner instanceof Map<?, ?> innerMap) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            innerMap.forEach((key, value) -> normalized.put(String.valueOf(key), value));
            return normalized;
        }
        return full;
    }

    /**
     * Python get_pair：customer.get("CUST_NAME") or customer.get("name") or "?"（or → 空串也回落）
     */
    static String customerName(Map<String, Object> customer) {
        for (String key : List.of("CUST_NAME", "name")) {
            Object value = customer.get(key);
            if (value != null && !String.valueOf(value).isEmpty()) {
                return String.valueOf(value);
            }
        }
        return "?";
    }

    private Session requireSession(String id) {
        Session session = sessionStore.getSession(id);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        return session;
    }

    /**
     * Python sessions.py _validate_customer_exists：仅 getCustomerFull 为 null（Mono.empty）→ 404；data:{} 放行
     *
     * @param customerId customerId
     */
    private void validateCustomerExists(Integer customerId) {
        Map<String, Object> full = mcpClient.getCustomerFull(customerId).block();
        if (full == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "客户不存在");
        }
    }

    /**
     * 线程池拒绝判定：ReactorRejectedExecutionException 本身即 REE，cause 链兜底再查一层
     */
    static boolean isRejection(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof RejectedExecutionException) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单轮 chat 的收集器 + 泵回调（移植 Python sessions.py chat 的 event_stream 闭包：
     * text_parts/reasoning_parts/tool_events/final_content 收集与落库/记忆提取段）。
     *
     * <p>信号由 Reactor 串行化（同一线程顺序回调），普通字段即可；rejection 在
     * controller 方法体内读取（同步拒绝场景与回调同线程），volatile 兜底可见性。</p>
     */
    private final class ChatStreamState implements SseStreamPump.StreamHandlers {
        private final SseEmitter emitter;
        private final String sessionId;
        private final Integer customerId;

        /**
         * Python text_parts / reasoning_parts / tool_events / final_content
         */
        private final StringBuilder textParts = new StringBuilder();
        private final StringBuilder reasoningParts = new StringBuilder();
        private final List<Map<String, Object>> toolEvents = new ArrayList<>();
        private Object finalContent;

        /**
         * subscribe 期线程池拒绝标记（非 null → controller 抛 503，跳过错误帧/落库）
         */
        private volatile Throwable rejection;

        ChatStreamState(SseEmitter emitter, String sessionId, Integer customerId) {
            this.emitter = emitter;
            this.sessionId = sessionId;
            this.customerId = customerId;
        }

        /**
         * (7) 泵内收集：对齐 Python event_stream 对 frame["type"] 的四分支
         *
         * @param event 流事件
         */
        void collect(AgentEvent event) {
            if (event instanceof TextEvent e) {
                textParts.append(e.getText() == null ? "" : e.getText());
            } else if (event instanceof ReasoningEvent e) {
                reasoningParts.append(e.getText() == null ? "" : e.getText());
            } else if (event instanceof ToolCallEvent e) {
                toolEvents.add(SseStreamPump.toolPayload(e)); // 落库元素 == 已发帧的 tool 内层（Python 同款）
            } else if (event instanceof FinalEvent e) {
                finalContent = e.getContent(); // null 也覆盖（Python: final_content = frame.get("content")）
            }
        }

        /**
         * onAgentError.
         *
         * @param t t
         */
        @Override
        public void onAgentError(Throwable t) {
            if (isRejection(t)) {
                // 线程池拒绝：不发帧不落库，controller 随后抛 503 服务繁忙
                rejection = t;
                return;
            }

            // Python except 分支：yield {"type":"error","error":str(e)[:1000]} 后继续落库 + done
            log.error("Agent stream error for session {}", sessionId, t);
            String message = t.getMessage() != null && !t.getMessage().isBlank()
                    ? t.getMessage()
                    : t.getClass().getSimpleName();
            sendQuietly(SseStreamPump.errorFrame(message));
            persistAssistant();
            sendQuietly(SseStreamPump.doneFrame());
            completeQuietly();
        }

        /**
         * onComplete.
         */
        @Override
        public void onComplete() {
            // (8) 落库 assistant + 记忆提取；done 帧与 complete() 由泵负责
            persistAssistant();
        }

        /**
         * onDisconnect.
         */
        @Override
        public void onDisconnect() {
            // Python GeneratorExit：客户端断连 → yield 之后的落库/记忆提取不执行
            log.info("SSE client disconnected for session {} (assistant message not persisted)", sessionId);
        }

        private void persistAssistant() {
            // Python: content = (final_content if isinstance(final_content, str) else "".join(text_parts)) or ""
            String content = finalContent instanceof String s ? s : textParts.toString();
            try {
                messageStore.addMessage(sessionId, "assistant", content, reasoningParts.toString(), toolEvents);

                // Python: _maybe_extract_memory(store, session["customer_id"], content)
                memoryExtractor.maybeExtract(customerId == null ? 0 : customerId, content);
            } catch (RuntimeException e) {
                // Python 中落库异常会断流；Java 侧记日志后仍发 done 帧（前端可拿到已流出的正文）
                log.error("Failed to persist assistant message for session {}", sessionId, e);
            }
        }

        private void sendQuietly(Map<String, Object> frame) {
            try {
                SseStreamPump.sendFrame(emitter, frame);
            } catch (IOException | IllegalStateException e) {
                log.warn("SSE frame send failed for session {}: {}", sessionId, e.toString());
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
