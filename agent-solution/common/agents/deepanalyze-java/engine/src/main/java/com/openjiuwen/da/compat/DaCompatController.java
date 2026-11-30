/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * DA 兼容端点：标准 A2A 入口之外的 DA 形态适配（Versatile 适配器范式，Controller 层）。
 *
 * <p>流式面：线格式经 StreamingResponseBody 手写帧保证与 DA 前端解析逐字节兼容
 * （SseEmitter 的 event 字段不带空格、DA 前端只认 "event: " 带空格前缀，不可用）；
 * 15 秒 : keepalive 心跳、done 到达后关流、Last-Event-ID 续传重放、已完成任务补
 * reconnect_done；断连不取消任务（DA 同源语义）。控制面：取消/中断回答/注入/同步
 * 执行/状态查询/任务列表/技能读面/provider 探测，错误体与 DA 同源 {error} 形态。
 * 执行复用同一 AgentHandler Bean（FEAT-002 单实例约束）。</p>
 *
 * @since 0.1.1
 */
@RestController
@RequestMapping("/api/agents")
@ConditionalOnProperty(prefix = "deepanalyze.compat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DaCompatController {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaCompatController.class);

    private static final String HEARTBEAT_FRAME = ": keepalive\n\n";

    /** 批准话术白名单（大小写不敏感；其余文本一律视为拒绝并携带原文为 feedback）。 */
    private static final java.util.Set<String> APPROVAL_WORDS =
            java.util.Set.of("允许", "同意", "批准", "确认", "是", "yes", "y", "ok", "approve", "approved");

    /** 慢客户端溢出哨兵：订阅队列写满时置位，泵见到即断连（客户端经 Last-Event-ID 重连补齐）。 */
    private static final DaEventEnvelope OVERFLOW_MARKER =
            new DaEventEnvelope("", "overflow_disconnect", Map.of(), 0L, 0L);

    /** 泵中断哨兵（issue #386）：poll 被 InterruptedException 打断时置位，泵见到即优雅关流（不向容器抛 500）。 */
    private static final DaEventEnvelope PUMP_INTERRUPTED_MARKER =
            new DaEventEnvelope("", "pump_interrupted", Map.of(), 0L, 0L);

    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fa5]");

    private static final String STATUS_RUNNING = "running";

    /** 推送队列容量。 */
    private static final int PUSH_QUEUE_CAPACITY = 256;

    /** 按名对账名集上限（约束同步对账的实例锁持有时间；超限 400，调用方可改走全量对账）。 */
    private static final int MAX_RECONCILE_NAMES = 500;

    /** 触发原因入日志的截断长度（避免调用方长文本或敏感内容写进引擎日志）。 */
    private static final int MAX_REASON_LOG_CHARS = 200;

    /** SSE 心跳间隔（毫秒）。 */
    private static final long POLL_INTERVAL_MS = 15_000L;

    /** SSE 心跳帧（注释行——客户端忽略但不超时）。 */
    private static final byte[] SSE_HEARTBEAT = ": heartbeat\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private final DaTaskEventBuffer buffer;
    private final DaTaskRegistry registry;
    private final DaTaskExecutor taskExecutor;
    private final DaRunParamMapper paramMapper;
    private final DaCompatProperties properties;
    private final java.util.List<com.openjiuwen.agents.reactrails.toolkit.ToolContract> toolContracts;
    private final ObjectMapper objectMapper;
    private final ExecutorService taskExecutorService;
    private final ObjectProvider<AgentInstanceManager> agentManagerProvider;
    private final ObjectProvider<DaSharedPgRepository> pgRepositoryProvider;
    private final ObjectProvider<DaMediaStore> mediaStoreProvider;
    private final DaProviderTester providerTester;

    private final com.openjiuwen.da.autoconfigure.DaProvidersProperties providersConfig;

    private final org.springframework.beans.factory.ObjectProvider
            <com.openjiuwen.da.team.DaTeamExecutionService> teamServices;
    private final DaFileWhitelistValidator fileWhitelistValidator;
    private final DaAnswerWaitRegistry answerWaits;
    private final ObjectProvider<com.openjiuwen.da.config.DaInitResult> initResultProvider;
    private final ObjectProvider<DaSkillMaterializer> skillMaterializerProvider;

    /**
     * 构造兼容端点（依赖按通道/控制两组聚合，门禁方法参数上限纪律）。
     *
     * @param channel 流式通道依赖组
     * @param control 控制面与数据面依赖组
     */
    public DaCompatController(DaCompatChannel channel, DaCompatControl control) {
        this.buffer = channel.buffer();
        this.registry = channel.registry();
        this.taskExecutor = channel.taskExecutor();
        this.paramMapper = new DaRunParamMapper();
        this.properties = channel.properties();
        this.toolContracts = channel.toolContracts();
        this.objectMapper = channel.objectMapper();
        this.taskExecutorService = control.taskExecutorService();
        this.agentManagerProvider = control.agentManagerProvider();
        this.pgRepositoryProvider = control.pgRepositoryProvider();
        this.mediaStoreProvider = control.mediaStoreProvider();
        this.providerTester = control.providerTester();
        this.providersConfig = control.providersConfig();
        this.teamServices = control.teamServices();
        this.fileWhitelistValidator = control.fileWhitelistValidator();
        this.answerWaits = control.answerWaits();
        this.initResultProvider = control.initResultProvider();
        this.skillMaterializerProvider = control.skillMaterializerProvider();
    }

    /**
     * DA 形态流式执行端点。
     *
     * @param body DA run-stream 入体
     * @param tenantId X-Da-Tenant-Id header（RLS 租户收窄，缺省 default-user）
     * @return SSE 响应
     */
    @PostMapping("/run-stream")
    public ResponseEntity<StreamingResponseBody> runStream(@RequestBody DaRunRequest body,
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        DaTaskExecution execution = prepareExecution(body, tenantId);
        BlockingQueue<DaEventEnvelope> live = newLiveQueue();
        DaTaskEventBuffer.Subscription subscription = buffer.subscribe(execution.taskId(),
                envelope -> offerOrOverflow(live, envelope));
        buffer.push(execution.taskId(), "start",
                Map.of("taskId", execution.taskId(), "agentType", execution.record().getAgentType()));
        submit(execution);
        return sse(output -> pumpLive(output, live, subscription));
    }

    /**
     * DA 形态同步执行端点：复用流式通道，聚合事件流为结果（DA /run 同源响应形态）。
     *
     * @param body DA run 入体
     * @param tenantId X-Da-Tenant-Id header（RLS 租户收窄，缺省 default-user）
     * @return 聚合结果（失败为 {taskId:null,status:"failed",error,code}——code 取 error 事件信封、取消终态无；
     *         拥塞类 409、其余 500）
     */
    @PostMapping("/run")
    public ResponseEntity<Map<String, Object>> runSync(@RequestBody DaRunRequest body,
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        if (body == null || body.sessionId() == null || body.sessionId().isBlank() || body.input() == null
                || body.input().isBlank()) {
            throw new DaCompatValidationException("sessionId and input are required");
        }
        DaTaskExecution execution = prepareExecution(body, tenantId);
        BlockingQueue<DaEventEnvelope> live = newLiveQueue();
        DaTaskEventBuffer.Subscription subscription = buffer.subscribe(execution.taskId(),
                envelope -> offerOrOverflow(live, envelope));
        buffer.push(execution.taskId(), "start",
                Map.of("taskId", execution.taskId(), "agentType", execution.record().getAgentType()));
        submit(execution);
        try {
            return collectSyncResult(execution.taskId(), live, execution.record());
        } finally {
            subscription.close();
        }
    }

    /**
     * SSE 断线重连端点：Last-Event-ID 续传重放 + 实时续订。
     *
     * <p>属主校验（IDOR 防护）：任务创建时绑定 sessionId；重放请求经
     * X-Da-Session-Id header 或 sessionId query 携带的 sessionId 与绑定值
     * 不一致时按 404 处理（通用错误体，不泄露任务是否存在）；未携带时按
     * deepanalyze.compat.require-session-binding 决定拒绝或放行。</p>
     *
     * @param taskId 任务 id
     * @param lastEventIdHeader Last-Event-ID header（优先）
     * @param lastEventIdQuery lastEventId query（兜底）
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return SSE 响应
     */

    /**
     * SSE 推送流（SSE 单协议统一端点）——文档处理进度＋工作流跟踪的实时推送。
     *
     * <p>与 /stream/{taskId}（单任务事件流）分属两层：推送流面向全局事件
     * （多任务/多实体聚合），经 DaPushEventBus 分发。订阅经查询参数声明
     * （kbIds/workflowIds），动态变更由客户端关闭重连实现——SSE 单向，
     * 不做双向订阅协议。</p>
     *
     * @param kbIds 知识库 id 列表（订阅文档处理事件）
     * @param workflowIds 工作流 id 列表（订阅工作流跟踪事件）
     * @return SSE 推送流
     */
    @GetMapping("/push-stream")
    public ResponseEntity<StreamingResponseBody> pushStream(
            @RequestParam(value = "kbIds", required = false) List<String> kbIds,
            @RequestParam(value = "workflowIds", required = false) List<String> workflowIds) {
        BlockingQueue<DaEventEnvelope> pushQueue = new LinkedBlockingQueue<>(PUSH_QUEUE_CAPACITY);
        List<DaPushEventBus.Unsubscribe> subscriptions = new ArrayList<>();
        if (kbIds != null) {
            for (String kbId : kbIds) {
                subscriptions.add(DaPushEventBus.getInstance().subscribe(
                        "doc:" + kbId,
                        event -> offerPush(pushQueue, event)));
            }
        }
        if (workflowIds != null) {
            for (String workflowId : workflowIds) {
                subscriptions.add(DaPushEventBus.getInstance().subscribe(
                        "workflow:" + workflowId,
                        event -> offerPush(pushQueue, event)));
            }
        }
        return sse(output -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    DaEventEnvelope envelope = pushQueue.poll(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (envelope != null) {
                        writeEvent(output, envelope);
                    } else {
                        output.write(SSE_HEARTBEAT);
                        output.flush();
                    }
                }
            } catch (InterruptedException ex) {
                // 中断即协作取消：不重设中断位，直接退出泵循环（finally 清理）
            } catch (IOException ex) {
                // 客户端断开，正常退出
            } finally {
                for (DaPushEventBus.Unsubscribe sub : subscriptions) {
                    sub.unsubscribe();
                }
            }
        });
    }

    private void offerPush(final BlockingQueue<DaEventEnvelope> queue, final DaEvent event) {
        DaEventEnvelope envelope = new DaEventEnvelope(
                String.valueOf(System.nanoTime()), event.event(), event.data(),
                0, System.currentTimeMillis());
        if (!queue.offer(envelope)) {
            // 推送队列满时丢弃最旧（推送是尽力而为，不阻塞发布方）
            queue.poll();
            queue.offer(envelope);
        }
    }

    /**
     * 任务 SSE 事件流重连端点——Last-Event-ID 续传重放＋实时续订。
     *
     * @param taskId 任务 id
     * @param lastEventIdHeader Last-Event-ID header（优先）
     * @param lastEventIdQuery lastEventId query（兜底）
     * @param sessionIdHeader X-Da-Session-Id header（属主校验）
     * @param sessionIdQuery sessionId query（属主校验）
     * @return SSE 事件流
     */
    @GetMapping("/stream/{taskId}")
    public ResponseEntity<StreamingResponseBody> stream(@PathVariable String taskId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader,
            @RequestParam(value = "lastEventId", required = false) String lastEventIdQuery,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        if (!buffer.has(taskId)) {
            throw new DaTaskNotFoundException("Task not found or buffer expired");
        }
        String presentedSessionId = sessionIdHeader != null ? sessionIdHeader : sessionIdQuery;
        if (presentedSessionId != null && !buffer.isOwner(taskId, presentedSessionId)) {
            throw new DaTaskNotFoundException("Task not found or buffer expired");
        }
        if (presentedSessionId == null && properties.isRequireSessionBinding()) {
            throw new DaTaskNotFoundException("Task not found or buffer expired");
        }
        String lastEventId = lastEventIdHeader != null ? lastEventIdHeader : lastEventIdQuery;
        BlockingQueue<DaEventEnvelope> live = newLiveQueue();
        DaTaskEventBuffer.Subscription subscription = buffer.subscribe(taskId,
                envelope -> offerOrOverflow(live, envelope));
        return sse(output -> pumpReplayThenLive(output, taskId, lastEventId, live, subscription));
    }

    /**
     * 取消运行中任务（协作式；DA 同源：不存在或非运行中即 404）。
     *
     * <p>属主校验与重放端点同纪律（IDOR 防护，2026-09-18 安全评审整改扩展到控制面）：
     * 经 X-Da-Session-Id header 或 sessionId query 携带的 sessionId 与注册表记录
     * 失配即按 404 处理；require-session-binding=true 时未携带一律 404。</p>
     *
     * @param taskId 任务 id
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return {taskId, status:"cancelled"}
     */
    @PostMapping("/cancel/{taskId}")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable String taskId,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        DaTaskRecord record = requireOwnedRecord(taskId, presentedSession(sessionIdHeader, sessionIdQuery),
                "Task not found or not running");
        if (!registry.requestCancel(taskId)) {
            throw new DaTaskNotFoundException("Task not found or not running");
        }
        answerWaits.release(taskId);
        com.openjiuwen.da.toolcontext.DaToolContextRegistry.markCancelled(record.getSessionId());
        com.openjiuwen.da.toolcontext.DaInjectionInbox.clear(record.getSessionId());
        // 让 core 不再起新轮、尽快释放会话占用（否则取消后十几秒内同会话仍报忙）
        AgentInstanceManager manager = agentManagerProvider.getIfAvailable();
        if (manager != null && manager.get(record.getSessionId()) instanceof DeepAgent running) {
            running.requestAbort();
        }
        if (record.isAwaitingQuestion()) {
            // core 里的中断还挂着：不清掉的话同一会话的下一条消息会被当成对它的回答；
            // 清理续跑要在落定终态之前取待答的确认（落定会清空）
            DaTaskExecution drain = DaHandlerTaskExecutor.cancelDrain(record, taskId);
            // 待答任务的 run 已在 run 边界收尾，无执行桥在场，控制面直接落定取消终态
            DaEventTranslator terminator =
                    new DaEventTranslator(taskId, record.getAgentType(), record.getToolCallLedger());
            for (DaEvent event : terminator.onCancelled()) {
                buffer.push(taskId, event.event(), event.data());
            }
            record.markFinished("cancelled", null, null);
            buffer.markCompleted(taskId);
            submitCancelDrain(drain, taskId);
        }
        return ResponseEntity.ok(Map.of("taskId", taskId, "status", "cancelled"));
    }

    /**
     * 中断回答端点（双挂载：feature doc 定名 /agent/answer 与 DA 同源路由 /agent/message 并存，
     * 满足"DA 前端零改动"承诺）。
     *
     * <p>结构偏差（L2 记录）：core 中断恢复为 run 边界语义，回答以同会话续跑实现，
     * 事件续写同一 taskId 事件流（seq 连续），在途/重连 SSE 订阅者无感。</p>
     *
     * @param taskId 任务 id
     * @param body {answer}
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return {taskId, status:"answered"}；回答先存下时另带 queued:true 与 toolCallId
     */
    @PostMapping({"/answer/{taskId}", "/message/{taskId}"})
    public ResponseEntity<Map<String, Object>> answer(@PathVariable String taskId,
            @RequestBody(required = false) DaAnswerRequest body,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        if (body == null || body.answer() == null || body.answer().isBlank()) {
            throw new DaCompatValidationException("answer is required");
        }
        DaTaskRecord record = requireOwnedRecord(taskId, presentedSession(sessionIdHeader, sessionIdQuery),
                "No pending question for this task");
        // issue #438：权限确认的回答不是普通文本续跑——core 只认结构化
        // {approved, feedback} 载荷（纯文本会被 parseConfirmPayload 丢成 null 原地重发，
        // 形成死循环）。经框架既定槽位 runtime.remoteToolResults 按 toolCallId 定向回填
        boolean isApproved = isApprovalText(body.answer());
        Map<String, Object> permissionPayload = Map.of("approved", isApproved,
                "feedback", isApproved ? body.answer() : denialFeedback(body.answer()));
        // 原子认领（评审整改）：并发两次回答只有一个通过，杜绝双 continuation 写同一事件流。
        // 同一轮并行的几条确认，后面几条可能在前一条续跑期间就答了——带 toolCallId、
        // 这条确认已发出还没答时先存下，续跑停到它时自动带上（对前端仍回 answered，queued 标明是先存下的）
        DaTaskRecord.AnswerAdmission admission = record.admitAnswer(body.toolCallId(), permissionPayload);
        if (admission.kind() == DaTaskRecord.AnswerAdmission.Kind.REJECTED) {
            throw new DaTaskNotFoundException("No pending question for this task");
        }
        if (admission.kind() == DaTaskRecord.AnswerAdmission.Kind.QUEUED) {
            return ResponseEntity.ok(Map.of("taskId", taskId, "status", "answered", "queued", Boolean.TRUE,
                    "toolCallId", admission.permissionToolCallId()));
        }
        answerWaits.complete(taskId, body.answer());
        buffer.reopen(taskId);
        // 页面只渲染最新的确认，默认回填最近一个；回答带了 toolCallId 时按它定向
        String permissionToolCallId = admission.permissionToolCallId();
        ServeRequest continuation;
        if (permissionToolCallId != null) {
            continuation = DaHandlerTaskExecutor.permissionContinuation(record, taskId,
                    Map.of(permissionToolCallId, permissionPayload));
        } else {
            continuation = DaHandlerTaskExecutor.continuationRequest(record, taskId);
            continuation.setMessages(List.of(Map.of("role", "user", "content", body.answer())));
            // 普通提问的回答先推给页面：续跑段不流式（core N13），ask_user 的工具结果要到任务结束才下发且是空的，
            // 页面看不到用户选了什么；回答带了 toolCallId 时原样带上，页面按它删掉对应的待答题
            Map<String, Object> answered = new LinkedHashMap<>(Map.of("taskId", taskId, "answer", body.answer()));
            if (body.toolCallId() != null && !body.toolCallId().isBlank()) {
                answered.put("toolCallId", body.toolCallId());
            }
            buffer.push(taskId, "ask_user_answered", answered);
        }
        submit(new DaTaskExecution(taskId, continuation,
                new DaEventTranslator(taskId, record.getAgentType(), record.getToolCallLedger()), buffer, record));
        return ResponseEntity.ok(Map.of("taskId", taskId, "status", "answered"));
    }

    /**
     * 等待用户回答端点（Remote 缺口定案）：与 /answer 配对的长轮询面——ask_user
     * 触发后 TS 经本端点阻塞等待，回答到达（/answer 认领成功）即返回；超时按配置
     * 释放并带 timeout 标记；取消经 /cancel 立即释放。
     *
     * <p>属主校验与控制面同纪律（X-Da-Session-Id 优先、sessionId query 兜底、
     * 失配 404）。</p>
     *
     * @param taskId 任务 id
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return {answer}，超时/释放时附 {timeout:true}
     */
    @PostMapping("/wait-user-answer/{taskId}")
    public ResponseEntity<Map<String, Object>> waitUserAnswer(@PathVariable String taskId,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        requireOwnedRecord(taskId, presentedSession(sessionIdHeader, sessionIdQuery), "Task not found");
        DaAnswerWaitRegistry.WaitOutcome outcome = answerWaits.await(taskId,
                properties.getWaitAnswerTimeoutMs());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", outcome.answer());
        if (outcome.timedOut()) {
            body.put("timeout", Boolean.TRUE);
        }
        return ResponseEntity.ok(body);
    }

    /**
     * 工具 manifest 端点（Remote 缺口定案 + 054 逐端点明细承诺）：运行时工具注册表
     * 快照（name/description/deferred/readOnly），数据源为模板 Agent 注册表左联
     * tool-metadata.yaml 可见性分量；排序稳定；不含凭据与内部实现细节。
     *
     * <p>响应为裸数组（TS client listTools 按 Array.isArray 直读，与 skills
     * 读面同形态）。</p>
     *
     * @return ToolInfo 行列表
     */
    @GetMapping("/tools")
    public ResponseEntity<List<Map<String, Object>>> tools() {
        com.openjiuwen.da.config.DaInitResult init = initResultProvider.getIfAvailable();
        Map<String, com.openjiuwen.core.foundation.tool.ToolCard> registered = init == null
                ? Map.of() : init.getDeepAgent().getAgent().getAbilityManager().getTools();
        return ResponseEntity.ok(DaToolManifest.build(registered, toolContracts));
    }

    /**
     * 注入消息端点：消息加框（DA 框架文本 zh/en 双语同源）后按会话暂存，下一次模型调用前写进上下文
     * （{@link com.openjiuwen.da.toolcontext.DaInjectionInbox}；走 DeepAgent.steer 时权限确认续跑后会丢失；
     * 待答期间也能追加）。
     *
     * <p>queueLength 偏差（L2 记录）：core 0.1.15 未暴露 steering 队列深度，
     * 回本任务累计注入计数。</p>
     *
     * @param taskId 任务 id
     * @param body {message}
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return {taskId, status:"injected", queueLength}
     */
    @PostMapping("/inject/{taskId}")
    public ResponseEntity<Map<String, Object>> inject(@PathVariable String taskId,
            @RequestBody(required = false) DaInjectRequest body,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        if (body == null || body.message() == null || body.message().isBlank()) {
            throw new DaCompatValidationException("message is required");
        }
        DaTaskRecord record = requireOwnedRecord(taskId, presentedSession(sessionIdHeader, sessionIdQuery),
                "Task not found or already completed");
        if (!STATUS_RUNNING.equals(record.getStatus())) {
            throw new DaTaskNotFoundException("Task not found or already completed");
        }
        com.openjiuwen.da.toolcontext.DaInjectionInbox.offer(record.getSessionId(),
                frameInjectedMessage(body.message()));
        return ResponseEntity.ok(Map.of("taskId", taskId, "status", "injected",
                "queueLength", record.countInjection()));
    }

    /**
     * 任务状态查询（双挂载：feature doc 定名 /agent/status 与 DA 同源路由 /agent/task 并存；
     * DA taskToResponse 同源投影；属主校验与重放端点同纪律）。
     *
     * @param taskId 任务 id
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return 任务快照
     */
    @GetMapping({"/status/{taskId}", "/task/{taskId}"})
    public ResponseEntity<Map<String, Object>> status(@PathVariable String taskId,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        DaTaskRecord record = requireOwnedRecord(taskId, presentedSession(sessionIdHeader, sessionIdQuery),
                "Task not found");
        return ResponseEntity.ok(toTaskResponse(record));
    }

    /**
     * 会话任务列表（创建时刻升序）。
     *
     * <p>属主校验（DA 读侧租户谓词同源：异属主谓词过滤为空数组而非 404）：
     * 携带的 sessionId 与路径 sessionId 不一致返回空数组；require-session-binding=true
     * 时未携带同样返回空数组（不泄露会话是否存在任务）。</p>
     *
     * @param sessionId 会话 id
     * @param sessionIdHeader X-Da-Session-Id header（属主校验，优先）
     * @param sessionIdQuery sessionId query（属主校验，兜底）
     * @return 任务快照数组
     */
    @GetMapping("/tasks/{sessionId}")
    public ResponseEntity<List<Map<String, Object>>> tasks(@PathVariable String sessionId,
            @RequestHeader(value = "X-Da-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "sessionId", required = false) String sessionIdQuery) {
        String presented = presentedSession(sessionIdHeader, sessionIdQuery);
        boolean isDenied = presented == null ? properties.isRequireSessionBinding()
                : !sessionId.equals(presented);
        List<Map<String, Object>> tasks = new ArrayList<>();
        if (!isDenied) {
            for (DaTaskRecord record : registry.listBySession(sessionId)) {
                tasks.add(toTaskResponse(record));
            }
        }
        return ResponseEntity.ok(tasks);
    }

    /**
     * 技能列表（共享 PG agent_skills 读面，按请求租户收窄——RLS 自动放行本租户与共享技能）。
     *
     * @param tenantId X-Da-Tenant-Id header（缺省 default-user）
     * @return 技能数组
     */
    @GetMapping("/skills")
    public ResponseEntity<List<Map<String, Object>>> skills(
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        List<Map<String, Object>> skills = new ArrayList<>();
        for (DaAgentSkill skill : requirePg().inTenant(tenantId, DaSharedPgRepository::listAgentSkills)) {
            skills.add(toSkillResponse(skill));
        }
        return ResponseEntity.ok(skills);
    }

    /**
     * 启用中技能列表。
     *
     * @param tenantId X-Da-Tenant-Id header（缺省 default-user）
     * @return 技能数组
     */
    @GetMapping("/skills/active")
    public ResponseEntity<List<Map<String, Object>>> activeSkills(
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        List<Map<String, Object>> skills = new ArrayList<>();
        for (DaAgentSkill skill : requirePg().inTenant(tenantId, DaSharedPgRepository::listAgentSkills)) {
            if (skill.isActive()) {
                skills.add(toSkillResponse(skill));
            }
        }
        return ResponseEntity.ok(skills);
    }

    /**
     * 技能详情。
     *
     * @param id 技能 id
     * @param tenantId X-Da-Tenant-Id header（缺省 default-user）
     * @return 技能
     */
    @GetMapping("/skills/{id}")
    public ResponseEntity<Map<String, Object>> skill(@PathVariable String id,
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        DaAgentSkill skill = requirePg().inTenant(tenantId, repo -> repo.getAgentSkill(id))
                .orElseThrow(() -> new DaTaskNotFoundException("Agent skill \"" + id + "\" not found."));
        return ResponseEntity.ok(toSkillResponse(skill));
    }

    /**
     * 技能即时对账（写后触发）：names 为空执行全量对账，非空按名增量对账。
     *
     * <p>接口幂等、可重复调用，不返回技能内容（避免租户数据外泄）。物化为
     * 进程级目录，租户隔离本期不扩大——X-Da-Tenant-Id 仅作触发留痕。认证沿用
     * 服务过滤器（X-Engine-Secret）。名集超过上限时 400（调用方可改走全量对账），
     * 避免同步对账长时间持有物化器实例锁拖慢周期对账。</p>
     *
     * @param body 请求体（names/reason，可缺省）
     * @param tenantId X-Da-Tenant-Id header（缺省 default-user）
     * @return {status, rebuilt, removed, syncedAt}
     */
    @PostMapping("/skills/reconcile")
    public ResponseEntity<Map<String, Object>> reconcileSkills(
            @RequestBody(required = false) DaSkillReconcileRequest body,
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        DaSkillMaterializer materializer = requireSkillMaterializer();
        List<String> names = body == null || body.names() == null ? List.of() : body.names();
        if (names.size() > MAX_RECONCILE_NAMES) {
            throw new DaCompatValidationException("names exceeds limit: " + names.size()
                    + " > " + MAX_RECONCILE_NAMES);
        }
        LOGGER.info("skill reconcile triggered tenant={} names={} reason={}", tenantId, names.size(),
                abbreviate(body == null ? null : body.reason()));
        DaSkillMaterializer.ReconcileReport report = names.isEmpty()
                ? materializer.reconcileAll()
                : materializer.reconcileNames(names);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "ok");
        response.put("rebuilt", report.rebuilt());
        response.put("removed", report.removed());
        response.put("syncedAt", Instant.now().toString());
        return ResponseEntity.ok(response);
    }

    /**
     * provider 连通性探测（探测策略与 DA 同源，见 DaProviderTester）。
     *
     * @param id provider id
     * @param tenantId X-Da-Tenant-Id header（缺省 default-user）
     * @return 探测结果
     */
    @PostMapping("/providers/{id}/test")
    public ResponseEntity<Map<String, Object>> providerTest(@PathVariable String id,
            @RequestHeader(value = "X-Da-Tenant-Id", required = false) String tenantId) {
        // FEAT-069 读方消失：providers 探测数据源改宿主配置面（出参结构不变）
        DaProviderConfig provider = providersConfig.getProviders().stream()
                .map(entry -> new DaProviderConfig(entry.getId(), entry.getName(),
                        "openai", entry.getBaseUrl(), entry.getApiKey(), entry.getModel()))
                .filter(candidate -> candidate.id().equals(id)).findFirst()
                .orElseThrow(() -> new DaTaskNotFoundException("Provider not found"));
        return ResponseEntity.ok(providerTester.test(provider));
    }

    /**
     * 团队通道缺席：503 {error}（FEAT-069 §7.3——不静默回落单 Agent）。
     *
     * @param failure 团队通道缺席异常
     * @return 503 响应
     */
    @ExceptionHandler(DaTeamUnavailableException.class)
    public ResponseEntity<Map<String, String>> teamUnavailable(DaTeamUnavailableException failure) {
        return ResponseEntity.status(503).body(Map.of("error", failure.getMessage()));
    }

    /**
     * 入参校验失败：DA 同源 400 {error} 体。
     *
     * @param failure 校验异常
     * @return 400 响应
     */
    @ExceptionHandler(DaCompatValidationException.class)
    public ResponseEntity<Map<String, String>> validationFailed(DaCompatValidationException failure) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(failure.getMessage())));
    }

    /**
     * 资源未命中：DA 同源 404 {error} 体（消息由抛出点给定，统一走通用语义）。
     *
     * @param failure 未命中异常
     * @return 404 响应
     */
    @ExceptionHandler(DaTaskNotFoundException.class)
    public ResponseEntity<Map<String, String>> taskNotFound(DaTaskNotFoundException failure) {
        return ResponseEntity.status(404).body(Map.of("error", String.valueOf(failure.getMessage())));
    }

    /**
     * 共享 PG 数据面未配置：503 {error} 体。
     *
     * @param failure 数据面异常
     * @return 503 响应
     */
    @ExceptionHandler(DaDataPlaneUnavailableException.class)
    public ResponseEntity<Map<String, String>> dataPlaneUnavailable(DaDataPlaneUnavailableException failure) {
        return ResponseEntity.status(503).body(Map.of("error", String.valueOf(failure.getMessage())));
    }

    /**
     * 任务执行池饱和：503 {error} 体（评审整改：有界池拒绝的对外形态）。
     *
     * @param failure 饱和异常
     * @return 503 响应
     */
    @ExceptionHandler(DaServerBusyException.class)
    public ResponseEntity<Map<String, String>> serverBusy(DaServerBusyException failure) {
        return ResponseEntity.status(503).body(Map.of("error", String.valueOf(failure.getMessage())));
    }

    private DaTaskExecution prepareExecution(DaRunRequest body, String tenantId) {
        // DA 同源顺序：入参 400 校验先于会话存在性 404
        paramMapper.validate(body);
        DaSharedPgRepository pg = pgRepositoryProvider.getIfAvailable();
        // FEAT-069 读方消失：会话存在性校验移除（载荷即信任，需求文档 §3.2）
        // §3.7/§6.4 gating：teamId 携带而团队通道缺席（数据面未启用）显式 503
        com.openjiuwen.da.team.DaTeamExecutionService teamService = teamServices.getIfAvailable();
        if (body.teamId() != null && !body.teamId().isBlank()) {
            if (teamService == null) {
                throw new DaTeamUnavailableException();
            }
            // L2 §7.3：teamId 不存在 404（HTTP 面兑现——异步桥接后只能 SSE）
            if (!teamService.teamExists(body.teamId())) {
                throw new DaTaskNotFoundException("team not found");
            }
        }
        String taskId = UUID.randomUUID().toString();
        ServeRequest serveRequest = paramMapper.toServeRequest(body, taskId,
                validatingMediaResolver(body.sessionId()));
        // FEAT-069 §5.3：租户入 metadata（记录/团队/遥测落键的既有键——
        // 此前只有读者没有写者，全链租户恒 default-user）。写侧归一空白
        // （null/blank→default-user）——三读者（Handler/Observer/TaskExecutor）
        // 对空白的解析语义不一，单源归一后读者不再分叉
        serveRequest.getMetadata().put(DaRunParamMapper.META_TENANT_ID,
                tenantId == null || tenantId.isBlank()
                        ? DaSharedPgRepository.DEFAULT_TENANT : tenantId);
        enrichFromDataPlane(serveRequest, pg, tenantId);
        DaTaskRecord record = new DaTaskRecord(taskId, body.sessionId(), paramMapper.resolveAgentType(body),
                body.input() == null ? "" : body.input());
        record.setCarriedMetadata(DaRunParamMapper.carriedForContinuation(serveRequest.getMetadata()));
        registry.register(record);
        buffer.bindOwner(taskId, body.sessionId());
        return new DaTaskExecution(taskId, serveRequest,
                new DaEventTranslator(taskId, record.getAgentType(), record.getToolCallLedger()), buffer, record);
    }

    private Function<String, Optional<DaMediaStore.DaMediaMeta>> validatingMediaResolver(String sessionId) {
        Function<String, Optional<DaMediaStore.DaMediaMeta>> resolver = mediaResolver(sessionId);
        return mediaId -> {
            Optional<DaMediaStore.DaMediaMeta> meta = resolver.apply(mediaId);
            // issue #367：媒体路径纳入文件类型白名单（宿主新增约束，L2 §2.12 记录边界）；
            // 校验器未启用为空操作，拒绝面与 A2A 通道同源（DA-FILE-003），对外按 400 {error} 返回
            meta.ifPresent(this::checkMediaWhitelist);
            return meta;
        };
    }

    private void checkMediaWhitelist(DaMediaStore.DaMediaMeta meta) {
        try {
            fileWhitelistValidator.validateFileName(meta.fileName());
        } catch (IllegalArgumentException failure) {
            throw new DaCompatValidationException(String.valueOf(failure.getMessage()));
        }
    }

    private Function<String, Optional<DaMediaStore.DaMediaMeta>> mediaResolver(String sessionId) {
        DaMediaStore store = mediaStoreProvider.getIfAvailable();
        if (store == null) {
            return mediaId -> {
                // 没配 DA_DATA_DIR 时附件被跳过、模型看不到用户上传的文件，打一条告警说明原因
                LOGGER.warn("media {} of session {} ignored: deepanalyze.data.media-dir (DA_DATA_DIR) not set, "
                        + "it must be the TS backend's DATA_DIR", mediaId, sessionId);
                return Optional.empty();
            };
        }
        return mediaId -> {
            Optional<DaMediaStore.DaMediaMeta> meta = store.getMeta(sessionId, mediaId);
            if (meta.isEmpty()) {
                LOGGER.warn("media {} of session {} not found under DA_DATA_DIR: the engine and the TS backend "
                        + "are not sharing the same data directory", mediaId, sessionId);
                throw new DaCompatValidationException("Media file not found: " + mediaId);
            }
            return meta;
        };
    }

    private void enrichFromDataPlane(ServeRequest serveRequest, DaSharedPgRepository pg, String tenantId) {
        if (pg == null) {
            return;
        }
        String sessionId = serveRequest.getConversationId();
        try {
            pg.inTenant(tenantId, repo -> {
                repo.loadSessionMemory(sessionId).ifPresent(memory ->
                        serveRequest.getMetadata().put(DaRunParamMapper.META_SESSION_MEMORY, memory));
                // FEAT-069 读方消失：settings 读移除（运行配置宿主自带）
                return Boolean.TRUE;
            });
        } catch (DataAccessException | TransactionException failure) {
            // DA 同源：session memory 加载为非关键路径，失败降级不阻断（#469：原白名单 catch 漏
            // CannotCreateTransactionException 族——死库时逃逸成 500 打挂全入口；现显式列 PG 访问族
            // 与事务族两族，WARN 带异常类型供排障）
            LOGGER.warn("shared PG enrichment degraded sessionId={} ({}): {}",
                    sessionId, failure.getClass().getSimpleName(), failure.getMessage());
        }
    }

    /**
     * 新建有界订阅队列（评审整改：容量对齐单任务事件上限，慢客户端不再无界堆积）。
     *
     * @return 订阅队列
     */
    private BlockingQueue<DaEventEnvelope> newLiveQueue() {
        return new ArrayBlockingQueue<>(Math.max(1, properties.getMaxEventsPerTask()));
    }

    /**
     * 订阅写入（溢出断连策略）：队列写满时清空积压并置哨兵，泵见到哨兵即关闭本连接；
     * 客户端经 Last-Event-ID 重连，由缓冲重放补齐断开期间事件。
     *
     * @param live 订阅队列
     * @param envelope 事件信封
     */
    static void offerOrOverflow(BlockingQueue<DaEventEnvelope> live, DaEventEnvelope envelope) {
        if (!live.offer(envelope)) {
            LOGGER.debug("sse subscriber queue overflow, disconnecting client");
            live.clear();
            live.offer(OVERFLOW_MARKER);
        }
    }

    private static boolean isOverflowMarker(DaEventEnvelope envelope) {
        return envelope == OVERFLOW_MARKER;
    }

    private static boolean isPumpInterruptedMarker(DaEventEnvelope envelope) {
        return envelope == PUMP_INTERRUPTED_MARKER;
    }

    private void submit(DaTaskExecution execution) {
        try {
            taskExecutorService.submit(() -> executeGuarded(execution));
        } catch (RejectedExecutionException rejection) {
            // 有界池饱和拒绝（评审整改）：缓冲落定 error+done 终态组保持重连一致性，对外 503
            for (DaEvent event : execution.translator().onStreamError(
                    new IllegalStateException("task executor saturated"))) {
                execution.buffer().push(execution.taskId(), event.event(), event.data());
            }
            DaHandlerTaskExecutor.settle(execution);
            throw new DaServerBusyException("server busy: too many running tasks");
        }
    }

    private void submitCancelDrain(DaTaskExecution drain, String taskId) {
        try {
            submit(drain);
        } catch (DaServerBusyException busy) {
            // 取消本身已生效；清理没排上时下一条消息仍可能被挂起的中断接走，只记日志
            LOGGER.warn("cancel drain not submitted taskId={}: task executor saturated", taskId);
        }
    }

    private void executeGuarded(DaTaskExecution execution) {
        boolean handled = false;
        try {
            taskExecutor.execute(execution);
            handled = true;
        } catch (AgentExecutionException | IllegalStateException | IllegalArgumentException failure) {
            // issue #389：任务体执行期异常（ext 会话槽位忙拒绝等）必须落成该任务终态——
            // 与流内 onError/池饱和同一纪律：error+done{failed}+settle，
            // 不得吞成永久 running（DFX-002 任务执行隔离 MUST）
            settleTaskFailure(execution, failure);
            handled = true;
        } finally {
            if (!handled) {
                // PR !690 评审：未列出的运行时异常/错误逃逸任务体同属悬挂类——兜底落终态
                // 成功标记走 finally；不 catch RuntimeException/Error（故障向上传播）
                settleTaskFailure(execution, new IllegalStateException("task execution failed unexpectedly"));
            }
        }
    }

    private void settleTaskFailure(DaTaskExecution execution, RuntimeException failure) {
        // 原异常直达 translator：ext 结构化失败码（AgentFailureDescriptor）不被拍平成文案（#473）
        LOGGER.warn("task body failed before stream terminal taskId={}: {}", execution.taskId(), failure.getMessage());
        for (DaEvent event : execution.translator().onStreamError(failure)) {
            execution.buffer().push(execution.taskId(), event.event(), event.data());
        }
        DaHandlerTaskExecutor.settle(execution);
    }

    private ResponseEntity<Map<String, Object>> collectSyncResult(String taskId, BlockingQueue<DaEventEnvelope> live,
            DaTaskRecord record) {
        // 订阅先于 start 推送，live 队列覆盖全量事件，无需缓冲重放兜底
        DaSyncAggregator aggregator = new DaSyncAggregator();
        while (!aggregator.isTerminal() && !record.isAwaitingQuestion()) {
            Optional<DaEventEnvelope> polled = pollQuietly(live);
            if (polled.isEmpty()) {
                continue;
            }
            if (isOverflowMarker(polled.get())) {
                return syncOverflowFailure();
            }
            aggregator.accept(polled.get());
        }
        if (record.isAwaitingQuestion() && !aggregator.isTerminal()) {
            // 待答收尾（core run 边界语义的同步形态，结构偏差见 L2）：任务转待答，
            // 同步调用即返回，回答经 /agent/answer 续跑
            Map<String, Object> awaiting = new LinkedHashMap<>();
            awaiting.put("taskId", taskId);
            awaiting.put("status", "awaiting_answer");
            awaiting.put("output", aggregator.getOutput());
            awaiting.put("turnsUsed", aggregator.getTurnsUsed());
            awaiting.put("usage", aggregator.getUsage());
            return ResponseEntity.ok(awaiting);
        }
        if (aggregator.isFailed()) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("taskId", null);
            failure.put("status", "failed");
            failure.put("error", aggregator.getError());
            // code 取 error 事件信封（DaErrorCodes 单次派生，stream 面同源）；取消终态无 error 事件——
            // 用户主动取消不是错误，不贴错误码
            String code = aggregator.getCode();
            if (!code.isEmpty()) {
                failure.put("code", code);
            }
            // #473：会话忙拒绝是暂时性冲突不是服务器错误（500 误导客户端告警升级、不敢重试；
            // 409 表「此刻冲突稍后可试」）
            return ResponseEntity.status(DaErrorCodes.BUSY.equals(code) ? 409 : 500).body(failure);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", taskId);
        result.put("status", "completed");
        result.put("output", aggregator.getOutput());
        result.put("turnsUsed", aggregator.getTurnsUsed());
        result.put("usage", aggregator.getUsage());
        result.put("toolCalls", aggregator.getToolCalls());
        return ResponseEntity.ok(result);
    }

    private ResponseEntity<Map<String, Object>> syncOverflowFailure() {
        Map<String, Object> failure = new LinkedHashMap<>();
        failure.put("taskId", null);
        failure.put("status", "failed");
        failure.put("error", "event stream overflow (slow consumer)");
        failure.put("code", DaErrorCodes.INTERNAL);
        return ResponseEntity.status(500).body(failure);
    }

    private Optional<DaEventEnvelope> pollQuietly(BlockingQueue<DaEventEnvelope> live) {
        try {
            return Optional.ofNullable(live.poll(1L, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            LOGGER.debug("sync collect poll interrupted: {}", failure.getMessage());
            return Optional.empty();
        }
    }

    private DaSharedPgRepository requirePg() {
        DaSharedPgRepository pg = pgRepositoryProvider.getIfAvailable();
        if (pg == null) {
            throw new DaDataPlaneUnavailableException("shared PG data plane not configured");
        }
        return pg;
    }

    /**
     * 技能物化器（共享 PG 未配置时缺席——503 同源错误面）。
     *
     * @return 物化器
     */
    private DaSkillMaterializer requireSkillMaterializer() {
        DaSkillMaterializer materializer = skillMaterializerProvider.getIfAvailable();
        if (materializer == null) {
            throw new DaDataPlaneUnavailableException("skill materializer not configured");
        }
        return materializer;
    }

    /**
     * 日志字段截断（触发原因不落原样长文本）。
     *
     * @param value 原值
     * @return 截断值（null 原样返回）
     */
    private static String abbreviate(final String value) {
        if (value == null || value.length() <= MAX_REASON_LOG_CHARS) {
            return value;
        }
        return value.substring(0, MAX_REASON_LOG_CHARS) + "...";
    }

    /**
     * 控制面属主校验（IDOR 防护，与重放端点同纪律）：未携带 sessionId 时按
     * require-session-binding 决定拒绝或放行；携带但与注册表记录失配一律拒绝；
     * 拒绝统一走该端点的 DA 同源 404 消息（不区分不存在与无权访问）。
     *
     * @param taskId 任务 id
     * @param presentedSessionId 请求携带的 sessionId（可为空）
     * @param notFoundMessage 端点 DA 同源 404 消息
     * @return 任务记录
     */
    private DaTaskRecord requireOwnedRecord(String taskId, String presentedSessionId, String notFoundMessage) {
        DaTaskRecord record = registry.get(taskId)
                .orElseThrow(() -> new DaTaskNotFoundException(notFoundMessage));
        if (presentedSessionId == null) {
            if (properties.isRequireSessionBinding()) {
                throw new DaTaskNotFoundException(notFoundMessage);
            }
            return record;
        }
        if (!record.getSessionId().equals(presentedSessionId)) {
            throw new DaTaskNotFoundException(notFoundMessage);
        }
        return record;
    }

    /**
     * 拒绝时交给模型的工具结果：core 把 feedback 原样当结果，只回“拒绝”两字时模型会以为是系统没权限，
     * 换路径、换工具反复重试。用户另写了理由时一并带上。
     *
     * @param answer 用户的回答
     * @return 拒绝说明
     */
    static String denialFeedback(String answer) {
        String text = answer == null ? "" : answer.strip();
        String reason = text.isEmpty() || DaEventTranslator.PERMISSION_OPTIONS.contains(text) ? ""
                : " User's reason: " + text + ".";
        return "[PERMISSION_DENIED] The user rejected this call." + reason + " Do not retry the same operation "
                + "with other arguments, paths or tools; tell the user what was not done, or ask how to proceed.";
    }

    private static boolean isApprovalText(String answer) {
        return APPROVAL_WORDS.contains(answer.trim().toLowerCase(java.util.Locale.ROOT));
    }

    private static String presentedSession(String header, String query) {
        return header != null ? header : query;
    }

    private String frameInjectedMessage(String message) {
        if (CJK.matcher(message).find()) {
            return "以下是用户在任务执行期间追加的新消息。请评估此消息对当前任务的影响："
                    + "如果是对当前任务的追问或调整，在完成当前工作后处理；如果是紧急指令（如停止、改变方向），优先响应。"
                    + "\n\n" + message;
        }
        return "The following is a new message from the user sent during task execution. "
                + "Evaluate its impact on the current task: if it's a follow-up or adjustment, handle after "
                + "current work completes; if it's an urgent instruction (e.g., stop, change direction), "
                + "prioritize it.\n\n" + message;
    }

    private Map<String, Object> toTaskResponse(DaTaskRecord record) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", record.getTaskId());
        response.put("agentType", record.getAgentType());
        response.put("status", record.getStatus());
        response.put("input", record.getInput());
        response.put("output", record.getOutput());
        response.put("error", record.getError());
        response.put("parentId", null);
        response.put("sessionId", record.getSessionId());
        response.put("createdAt", Instant.ofEpochMilli(record.getCreatedAt()).toString());
        response.put("completedAt",
                record.getCompletedAt() > 0L ? Instant.ofEpochMilli(record.getCompletedAt()).toString() : null);
        return response;
    }

    private Map<String, Object> toSkillResponse(DaAgentSkill skill) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", skill.id());
        response.put("name", skill.name());
        response.put("description", skill.description());
        response.put("prompt", skill.prompt());
        response.put("tools", skill.tools());
        response.put("model_role", skill.modelRole());
        response.put("is_active", skill.isActive());
        // DA 034-044 同步通知 §2：包字段按 DA 响应形态 camelCase 输出，可 null
        response.put("packageDir", skill.packageDir());
        response.put("packageFileCount", skill.packageFileCount());
        return response;
    }

    private void pumpLive(OutputStream output, BlockingQueue<DaEventEnvelope> live,
            DaTaskEventBuffer.Subscription subscription) throws IOException {
        try {
            while (true) {
                DaEventEnvelope envelope = poll(live);
                if (envelope == null) {
                    writeFrame(output, HEARTBEAT_FRAME);
                    continue;
                }
                if (isOverflowMarker(envelope)) {
                    LOGGER.info("sse live pump disconnected slow client (queue overflow)");
                    return;
                }
                if (isPumpInterruptedMarker(envelope)) {
                    return;
                }
                writeEvent(output, envelope);
                if ("done".equals(envelope.event())) {
                    return;
                }
            }
        } finally {
            subscription.close();
        }
    }

    void pumpReplayThenLive(OutputStream output, String taskId, String lastEventId,
            BlockingQueue<DaEventEnvelope> live, DaTaskEventBuffer.Subscription subscription) throws IOException {
        long lastSentSeq = 0L;
        boolean isDoneSent = false;
        try {
            for (DaEventEnvelope envelope : buffer.getEventsSince(taskId, lastEventId)) {
                if (envelope.seq() > lastSentSeq) {
                    writeEvent(output, envelope);
                    lastSentSeq = envelope.seq();
                    isDoneSent = "done".equals(envelope.event());
                }
            }
            // done 为终态事件：重放已含 done 即视为任务已收尾（覆盖 markCompleted 写入竞态）
            if (isDoneSent || buffer.isCompleted(taskId)) {
                writeFrame(output, "event: reconnect_done\ndata: {}\n\n");
                return;
            }
            while (true) {
                DaEventEnvelope envelope = poll(live);
                if (envelope == null) {
                    writeFrame(output, HEARTBEAT_FRAME);
                    continue;
                }
                if (isOverflowMarker(envelope)) {
                    LOGGER.info("sse replay pump disconnected slow client taskId={} (queue overflow)", taskId);
                    return;
                }
                // PR !672 评审：中断哨兵 seq=0，必须先于 seq 去重判定，否则被 continue 吞掉、
                // 重连泵永远心跳挂起（与 pumpLive 同语义：优雅关流，客户端经 Last-Event-ID 重连补齐）
                if (isPumpInterruptedMarker(envelope)) {
                    return;
                }
                if (envelope.seq() <= lastSentSeq) {
                    continue;
                }
                writeEvent(output, envelope);
                lastSentSeq = envelope.seq();
                if ("done".equals(envelope.event())) {
                    return;
                }
            }
        } finally {
            subscription.close();
        }
    }

    DaEventEnvelope poll(BlockingQueue<DaEventEnvelope> live) {
        try {
            return live.poll(properties.getHeartbeatMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            // issue #386：泵线程被中断（同会话共享调度器收尾波及等待中的兄弟泵等）时
            // 不得把 IOException 抛给容器收 500——以哨兵驱动优雅关流，
            // 客户端按断连语义经 Last-Event-ID 重连由缓冲补齐
            LOGGER.info("sse live pump interrupted, closing stream gracefully");
            return PUMP_INTERRUPTED_MARKER;
        }
    }

    private void writeEvent(OutputStream output, DaEventEnvelope envelope) throws IOException {
        writeFrame(output, "id: " + envelope.id() + "\nevent: " + envelope.event() + "\ndata: "
                + toJson(envelope.data()) + "\n\n");
    }

    private void writeFrame(OutputStream output, String frame) throws IOException {
        output.write(frame.getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private String toJson(Object data) throws IOException {
        try {
            return objectMapper.writeValueAsString(data);
        } catch (JsonProcessingException failure) {
            throw new IOException("sse event serialization failed", failure);
        }
    }

    private ResponseEntity<StreamingResponseBody> sse(StreamingResponseBody body) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("Cache-Control", "no-cache")
                .header("Connection", "keep-alive").header("X-Accel-Buffering", "no").body(body);
    }
}
