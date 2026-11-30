/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.agents.toolguardrail.interrupt.GuardrailCancelResponse;
import com.openjiuwen.da.toolcontext.DaInjectionInbox;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 生产执行桥：复用与 A2A 入口同一 AgentHandler 实例的 streamQuery，
 * QueryStreamObserver 回调经事件翻译泵入缓冲。
 *
 * <p>FEAT-002 单实例约束：本桥只注入既有 AgentHandler Bean，不新建 Handler。
 * 协作式取消：每个 chunk 处检查注册表取消标志，命中即推 cancelled+done 终态组
 * 并停止后续推送；core 侧 run 的资源回收依赖 core 取消接线（结构偏差见 L2）。
 * 待答场景：流关闭且翻译泵标记待答时，不落终态、不标缓冲完成，任务保持可续跑。</p>
 *
 * @since 0.1.1
 */
public class DaHandlerTaskExecutor implements DaTaskExecutor {
    /** 权限确认续跑的框架既定槽位键（runtime buildInputs 把它变成按 toolCallId 取值的 InteractiveInput）。 */
    static final String RESUME_TOOL_RESULTS_KEY = "runtime.remoteToolResults";

    /** 清理续跑的一次性缓冲上限（事件不对外推，只防失控）。 */
    private static final int DRAIN_BUFFER_EVENTS = 256;

    private final AgentHandler handler;

    private final com.openjiuwen.da.team.DaTeamExecutionService teamService;

    /**
     * 构造执行桥（兼容形态——无团队通道）。
     *
     * @param handler 容器内唯一 AgentHandler Bean
     */
    public DaHandlerTaskExecutor(AgentHandler handler) {
        this(handler, null);
    }

    /**
     * 构造执行桥（FEAT-069 §3.7 分流：teamId 非空且团队通道在场走团队
     * 执行；团队通道不在场由 controller 503 前置拦截，此处不静默回落）。
     *
     * @param handler 容器内唯一 AgentHandler Bean
     * @param teamService 团队执行服务（可 null——数据面未启用形态）
     */
    public DaHandlerTaskExecutor(AgentHandler handler,
            com.openjiuwen.da.team.DaTeamExecutionService teamService) {
        this.handler = handler;
        this.teamService = teamService;
    }

    /**
     * 执行任务（阻塞至流结束）。
     *
     * @param execution 执行上下文
     */
    @Override
    public void execute(DaTaskExecution execution) {
        String teamId = execution.request().getMetadata()
                .get(com.openjiuwen.da.compat.DaRunParamMapper.META_TEAM_ID) instanceof String id
                ? id : null;
        if (teamService != null && teamService.isTeamTask(teamId)) {
            executeTeamTask(execution, teamId);
            return;
        }
        DaEventTranslator translator = execution.translator();
        AtomicBoolean followUp = new AtomicBoolean();
        AtomicBoolean interruptedAfterCancel = new AtomicBoolean();
        List<String> asksAfterCancel = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicReference<Map<String, Object>> earlyAnswers = new AtomicReference<>(Map.of());
        execution.record().beginRun();
        // 编排成员的进度事件（workflow_event）经旁路写进本任务的 SSE
        DaSessionEventTap.open(execution.record().getSessionId(), execution.taskId(), execution.buffer());
        handler.streamQuery(execution.request(), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (execution.record().isCancelRequested()) {
                    pushAll(translator.onCancelled(), execution);
                    noteInterruptAfterCancel(chunk, execution, interruptedAfterCancel, asksAfterCancel);
                    return;
                }
                pushAll(holdTerminalForInjections(translator.onChunk(chunk), execution, followUp), execution);
            }

            @Override
            public void onError(Throwable error) {
                pushAll(translator.onStreamError(error), execution);
                settle(execution);
            }

            @Override
            public void onComplete() {
                pushAll(holdTerminalForInjections(translator.onStreamClosed(), execution, followUp), execution);
                if (!followUp.get()) {
                    earlyAnswers.set(settle(execution, true));
                }
            }
        });
        if (interruptedAfterCancel.get()) {
            // 取消后这一轮还是停在了提问处：清掉 core 里挂着的中断，免得下一条消息被当成对它的回答
            execute(cancelDrain(execution.record(), execution.taskId(), asksAfterCancel));
        } else if (followUp.get()) {
            // 会话占用在 streamQuery 返回时才释放，续跑放在这里而不是回调里
            execute(withInjections(execution));
        } else {
            resumeWithEarlyAnswers(execution, earlyAnswers.get());
        }
    }

    // 停下来的这几条权限确认已有先到的回答：不进入待答，带着回答直接续跑；没有先到的回答时本轮到此结束
    private void resumeWithEarlyAnswers(final DaTaskExecution execution, final Map<String, Object> answers) {
        if (!answers.isEmpty()) {
            execute(withAnswers(execution, answers));
        }
    }

    /**
     * 续跑请求的公共部分：沿用请求级元数据，标明任务、agent 类型与续跑身份（消息与回填由调用方补）。
     *
     * @param record 任务记录
     * @param taskId 任务 id
     * @return 续跑请求
     */
    static ServeRequest continuationRequest(DaTaskRecord record, String taskId) {
        ServeRequest next = new ServeRequest();
        next.setConversationId(record.getSessionId());
        Map<String, Object> metadata = new LinkedHashMap<>(record.getCarriedMetadata());
        metadata.put(DaRunParamMapper.META_TASK_ID, taskId);
        metadata.put(DaRunParamMapper.META_AGENT_TYPE, record.getAgentType());
        metadata.put(DaRunParamMapper.META_CONTINUATION, Boolean.TRUE);
        next.setMetadata(metadata);
        return next;
    }

    /**
     * 权限确认回答的续跑请求：经框架既定槽位 runtime.remoteToolResults 按 toolCallId 回填（一次可回填多条，
     * core 续跑时每个被中断的工具按自己的 id 取回答，没有回答的再次中断）。
     *
     * @param record 任务记录
     * @param taskId 任务 id
     * @param answers toolCallId → {approved, feedback}
     * @return 续跑请求
     */
    static ServeRequest permissionContinuation(DaTaskRecord record, String taskId, Map<String, Object> answers) {
        ServeRequest next = continuationRequest(record, taskId);
        next.getMetadata().put(RESUME_TOOL_RESULTS_KEY, new LinkedHashMap<>(answers));
        next.setMessages(List.of());
        return next;
    }

    /**
     * 取消后清理挂起中断的续跑（待答时取消，core 里的中断还挂着，同一会话的下一条消息会被当成对它的回答、执行被取消的
     * 调用）。挂起的权限确认一律按拒绝回填，普通提问按“用户已取消”作答；带取消标记，模型调用前直接收尾。事件写进
     * 一次性缓冲、不对外推，任务记录也是一次性的，原任务的取消终态不变。
     *
     * <p>要在任务落定取消终态之前调用：落定时会清空待答的确认。</p>
     *
     * @param record 被取消的任务
     * @param taskId 任务 id
     * @return 清理续跑的执行上下文
     */
    public static DaTaskExecution cancelDrain(final DaTaskRecord record, final String taskId) {
        return cancelDrain(record, taskId, record.openPermissionAskIds());
    }

    /**
     * 取消后清理挂起中断的续跑（挂起的权限确认 id 由调用方给出）。
     *
     * @param record 被取消的任务
     * @param taskId 任务 id
     * @param asks 挂起的权限确认工具调用 id；空表示挂起的是普通提问
     * @return 清理续跑的执行上下文
     */
    static DaTaskExecution cancelDrain(final DaTaskRecord record, final String taskId, final List<String> asks) {
        ServeRequest drain;
        if (asks.isEmpty()) {
            drain = continuationRequest(record, taskId);
            drain.setMessages(List.of(Map.of("role", "user", "content", GuardrailCancelResponse.CANCELLED_DEFAULT)));
        } else {
            Map<String, Object> answers = new LinkedHashMap<>();
            asks.forEach(id -> answers.put(id, Map.of("approved", false, "feedback",
                    GuardrailCancelResponse.CANCELLED_DEFAULT)));
            drain = permissionContinuation(record, taskId, answers);
        }
        drain.getMetadata().put(DaRunParamMapper.META_CANCEL_DRAIN, Boolean.TRUE);
        String drainId = taskId + "-cancel-drain";
        DaTaskRecord scratch = new DaTaskRecord(drainId, record.getSessionId(), record.getAgentType(), "");
        scratch.setCarriedMetadata(record.getCarriedMetadata());
        return new DaTaskExecution(drainId, drain,
                new DaEventTranslator(drainId, record.getAgentType(), record.getToolCallLedger()),
                new DaTaskEventBuffer(DRAIN_BUFFER_EVENTS, 0), scratch);
    }

    // 已取消的任务这一轮又停在了提问处（取消请求与中断前后脚到达）：记下挂起的权限确认，流结束后清理
    private static void noteInterruptAfterCancel(final QueryChunk chunk, final DaTaskExecution execution,
            final AtomicBoolean interruptedAfterCancel, final List<String> asks) {
        if (!QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
            return;
        }
        DaTaskRecord record = execution.record();
        DaEventTranslator scratch = new DaEventTranslator(execution.taskId(), record.getAgentType(),
                new com.openjiuwen.agents.reactrails.toolkit.ToolCallIdLedger());
        for (DaEvent event : scratch.onChunk(chunk)) {
            if (!"ask_user".equals(event.event()) || !(event.data() instanceof Map<?, ?> data)) {
                continue;
            }
            interruptedAfterCancel.set(true);
            if (DaEventTranslator.PERMISSION_CONFIRM_KIND.equals(data.get("kind"))
                    && data.get("toolCallId") instanceof String toolCallId && !toolCallId.isBlank()) {
                asks.add(toolCallId);
            }
        }
    }

    private static DaTaskExecution withAnswers(final DaTaskExecution execution, final Map<String, Object> answers) {
        return continuation(execution, permissionContinuation(execution.record(), execution.taskId(), answers));
    }

    // 同一任务的续跑：新请求配新的翻译泵，沿用缓冲、任务记录与工具调用编号簿
    private static DaTaskExecution continuation(final DaTaskExecution execution, final ServeRequest next) {
        DaTaskRecord record = execution.record();
        return new DaTaskExecution(execution.taskId(), next,
                new DaEventTranslator(execution.taskId(), record.getAgentType(), record.getToolCallLedger()),
                execution.buffer(), record);
    }

    // 任务自然收尾时还有没送到的追加消息（最后一次模型调用期间才到，之后没有下一次调用）：先不发 complete / done，
    // 流结束后带着消息续跑一轮。DA agent-runner 同样在自然结束前检查。
    private static List<DaEvent> holdTerminalForInjections(final List<DaEvent> events, final DaTaskExecution execution,
            final AtomicBoolean followUp) {
        if (!DaInjectionInbox.hasPending(execution.record().getSessionId())) {
            return events;
        }
        List<DaEvent> kept = new java.util.ArrayList<>();
        for (DaEvent event : events) {
            boolean isTerminal = "complete".equals(event.event()) || "done".equals(event.event())
                    && event.data() instanceof Map<?, ?> data && "completed".equals(data.get("status"));
            if (isTerminal) {
                followUp.set(true);
            } else {
                kept.add(event);
            }
        }
        return kept;
    }

    private static DaTaskExecution withInjections(final DaTaskExecution execution) {
        ServeRequest next = continuationRequest(execution.record(), execution.taskId());
        next.setMessages(List.of(Map.of("role", "user",
                "content", String.join("\n\n", DaInjectionInbox.drain(execution.record().getSessionId())))));
        return continuation(execution, next);
    }

    /**
     * 终态落定（供脚本化执行器等自定义桥复用同一纪律）：待答保持运行态，
     * 否则按翻译泵终态回报注册表并标记缓冲完成。
     *
     * @param execution 执行上下文
     */
    public static void settle(DaTaskExecution execution) {
        settle(execution, false);
    }

    // 待答且未落终态时按提问收尾（能续跑时取出先到的回答），否则落定终态；返回要带着续跑的回答
    private static Map<String, Object> settle(final DaTaskExecution execution, final boolean canResume) {
        DaEventTranslator translator = execution.translator();
        if (translator.isAwaitingAnswer() && translator.getTerminalStatus().isEmpty()) {
            return execution.record().settleAwaiting(canResume);
        }
        execution.record().markFinished(translator.getTerminalStatus(), translator.getTerminalOutput(),
                translator.getTerminalError());
        DaSessionEventTap.close(execution.record().getSessionId(), execution.taskId());
        DaInjectionInbox.clear(execution.record().getSessionId());
        execution.buffer().markCompleted(execution.taskId());
        return Map.of();
    }

    private static void pushAll(List<DaEvent> events, DaTaskExecution execution) {
        stopAbortedRound(execution);
        for (DaEvent event : events) {
            if (trackPendingPermission(event, execution)) {
                // 续跑重发的确认已有先到的回答：不再推给前端，本次运行收尾时带着回答自动续跑
                continue;
            }
            DaEvent shown = execution.record().isCancelRequested() ? event : withTruthfulCancel(event);
            execution.buffer().push(execution.taskId(), shown.event(), shown.data());
        }
    }

    // 单轮到点被中止：core 取消这一轮时不打断正在跑的工具，sleep 会睡满、bash 会跑完。
    // 把会话的工具上下文标成已取消：sleep 等轮询取消的工具即时退出，后台那一轮的下一次模型调用直接收尾。
    // 必须在推出 done 之前：前端收到 done 后同一会话的下一条消息会重新登记上下文、清掉取消标记
    private static void stopAbortedRound(final DaTaskExecution execution) {
        if (execution.translator().isRunAborted()) {
            com.openjiuwen.da.toolcontext.DaToolContextRegistry.markCancelled(execution.record().getSessionId());
        }
    }

    // 用户没取消的任务里，core 报的“工具被用户取消”其实是工具线程上的意外错误，前端看到的结果改成真实情况
    private static DaEvent withTruthfulCancel(final DaEvent event) {
        if (!"tool_result".equals(event.event()) || !(event.data() instanceof Map<?, ?> data)
                || !(data.get("output") instanceof String output)) {
            return event;
        }
        String truthful = com.openjiuwen.da.toolcontext.DaToolContextRail.truthfulCancelText(output);
        if (truthful.equals(output)) {
            return event;
        }
        Map<String, Object> rewritten = new LinkedHashMap<>();
        data.forEach((key, value) -> rewritten.put(String.valueOf(key), value));
        rewritten.put("output", truthful);
        return new DaEvent(event.event(), rewritten);
    }

    private static boolean trackPendingPermission(DaEvent event, DaTaskExecution execution) {
        // issue #438：权限确认 ask_user 事件的 toolCallId 记录到任务档案，
        // 回答端点据此把文本回答转换为结构化确认载荷定向回填
        if (!"ask_user".equals(event.event()) || !(event.data() instanceof Map<?, ?> data)) {
            return false;
        }
        if (!DaEventTranslator.PERMISSION_CONFIRM_KIND.equals(data.get("kind"))) {
            return false;
        }
        Object toolCallId = data.get("toolCallId");
        return toolCallId instanceof String id && !id.isBlank() && execution.record().notePermissionAsk(id);
    }

    /**
     * 团队任务执行：同步 run 后把产出以 answer 事件补推入翻译泵观察者
     * （一期声明限制——执行期 SSE 静默由心跳保活，成员事件结束后合成；
     * 取消语义一期为标记后等当前成员结束，见 L2 §3.7）。
     *
     * @param execution 执行上下文
     * @param teamId 团队标识
     */
    private void executeTeamTask(DaTaskExecution execution, String teamId) {
        DaEventTranslator translator = execution.translator();
        String sessionId = execution.request().getConversationId();
        String tenantId = execution.request().getMetadata()
                .get(com.openjiuwen.da.compat.DaRunParamMapper.META_TENANT_ID) instanceof String t
                ? t : com.openjiuwen.da.toolcontext.DaTenantResolver.defaultTenant();
        String taskId = execution.request().getMetadata()
                .get(com.openjiuwen.da.compat.DaRunParamMapper.META_TASK_ID) instanceof String id
                ? id : null;
        String input = extractTextInput(execution.request());
        java.util.Map<String, String> roleLabels = teamService.roleLabelsOf(teamId);
        // 执行体经 FutureTask 桥（RuntimeException/Error 统一封装
        // ExecutionException——捕获面不落基类；原语义：RuntimeException→
        // 翻译为流错误、Error→翻译后照抛）
        java.util.concurrent.FutureTask<Void> stream = new java.util.concurrent.FutureTask<>(() -> {
            // L2 §3.7 取消语义：执行前查（已取消→直接 cancelled 终态）
            if (execution.record().isCancelRequested()) {
                pushAll(translator.onCancelled(), execution);
                return;
            }
            com.openjiuwen.da.workflow.DaWorkflowRunOutcome outcome =
                    teamService.execute(teamId, input, sessionId, tenantId, taskId);
            // 成员级事件补推（L2 §3.7b：执行结束后按拓扑序合成）；推送循环查取消
            for (String memberLine : teamService.memberSummaries(outcome, roleLabels)) {
                if (execution.record().isCancelRequested()) {
                    break;
                }
                pushAll(translator.onChunk(memberChunk(memberLine)), execution);
            }
            if (execution.record().isCancelRequested()) {
                pushAll(translator.onCancelled(), execution);
                return;
            }
            pushAll(translator.onChunk(answerChunk(
                    com.openjiuwen.da.team.DaTeamExecutionService.outcomeJson(outcome))), execution);
            pushAll(translator.onStreamClosed(), execution);
        }, null);
        stream.run();
        try {
            stream.get();
        } catch (java.util.concurrent.ExecutionException ex) {
            pushAll(translator.onStreamError(ex.getCause()), execution);
            if (ex.getCause() instanceof Error error) {
                // Error 原语义为传播（非翻译吞没）——翻译后照抛
                throw error;
            }
        } catch (InterruptedException ex) {
            pushAll(translator.onStreamError(ex), execution);
        } finally {
            settle(execution);
        }
    }

    private static com.openjiuwen.service.spec.dto.QueryChunk memberChunk(String text) {
        com.openjiuwen.service.spec.dto.QueryChunk chunk = new com.openjiuwen.service.spec.dto.QueryChunk();
        chunk.setType(com.openjiuwen.service.spec.dto.QueryChunk.TYPE_CHUNK);
        chunk.setData(Map.of("type", "llm_output", "index", 0, "payload", text));
        return chunk;
    }

    /**
     * 提取纯文本输入（媒体信封 {@code {"text":...,"media":[...]}} 取 text 字段）。
     *
     * @param request 服务请求（取首条消息 content）
     * @return 纯文本输入（无消息或非文本为空串）
     */
    private static String extractTextInput(com.openjiuwen.service.spec.dto.ServeRequest request) {
        if (request.getMessages().isEmpty()) {
            return "";
        }
        Object content = request.getMessages().get(0).get("content");
        String text = content == null ? "" : String.valueOf(content);
        if (text.startsWith("{") && text.contains("\"media\"")) {
            try {
                Object parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(text, Map.class);
                if (parsed instanceof Map<?, ?> envelope && envelope.get("text") != null) {
                    return String.valueOf(envelope.get("text"));
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                return text;
            }
        }
        return text;
    }

    private static com.openjiuwen.service.spec.dto.QueryChunk answerChunk(String text) {
        com.openjiuwen.service.spec.dto.QueryChunk chunk = new com.openjiuwen.service.spec.dto.QueryChunk();
        chunk.setType(com.openjiuwen.service.spec.dto.QueryChunk.TYPE_CHUNK);
        chunk.setData(Map.of("type", "answer", "index", 0, "payload", text));
        return chunk;
    }
}
