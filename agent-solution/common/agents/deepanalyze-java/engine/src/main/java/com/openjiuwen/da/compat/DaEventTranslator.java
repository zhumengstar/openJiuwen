/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.agents.reactrails.toolkit.ToolCallIdLedger;
import com.openjiuwen.agents.toolguardrail.SecretArgsMasking;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.da.config.DaRunTimeout;
import com.openjiuwen.da.toolcontext.DaReservedArgsRail;
import com.openjiuwen.da.tools.DaJson;
import com.openjiuwen.service.spec.dto.QueryChunk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 事件翻译泵（per-task 有态）：core 主循环 chunk 实时映射为 DA 事件信封。
 *
 * <p>映射表见 L2 §2.11：llm_reasoning/llm_output 经段落状态机产出
 * thinking 与 content 系列事件；tool_call/tool_result 经同名配对产出工具执行事件；
 * llm_usage 产出 turn_usage；llm chunk index 回退（新一轮模型流式调用开始）合成轮次
 * 边界事件；answer/error 产出 complete+done / error+done 终态组。无源事件不伪造，
 * 未知 chunk 类型不映射、不报错（前向兼容）。</p>
 *
 * <p>index 语义（core ReActAgent.railedModelStreamCall 实测）：llm chunk 的 index 是
 * 单次模型流式调用内的 chunk 序号——轮内逐 token 递增、下一 ReAct 轮次归零重置，
 * 同一 AssistantMessageChunk 的 reasoning+content 共用一个 index；llm_usage 的 index 恒 0。
 * 因此 index 递增不是轮次信号，index 回退（或工具边界后未越过前值）才是。</p>
 *
 * <p>工具事件来源（core 0.1.17）：ReActAgent 原生生命周期 chunk——tool_call 载荷
 * {tool_call_id, tool_name, arguments(JSON 字符串)}，tool_output（旧名 tool_result）载荷
 * {tool_call_id, tool_name, status, result | error}；按 tool_call_id 去重与配对，兼容旧
 * ToolTrackingRail 形态（tool_args / tool_result，无 id 时按同名先进先出配对）。</p>
 *
 * <p>中断与收尾（core 0.1.17）：DeepAgent 在中断轮次仍会在流尾写一个输出为
 * deep_agent_result 的顶层 answer，随后 runtime 才发中断块。该 answer 暂存到关流再决定：
 * 先等到中断则发 ask_user、丢弃暂存；否则关流时拆包为正常完成。</p>
 *
 * <p>线程纪律：单任务单生产者（执行桥串行回调），本类不做并发保护。</p>
 *
 * @since 0.1.1
 */
public class DaEventTranslator {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaEventTranslator.class);

    /** 权限确认中断的事件 kind（前端按它渲染允许/拒绝按钮而非自由文本框）。 */
    public static final String PERMISSION_CONFIRM_KIND = "permission_confirm";

    /** 模型主动提问（ask_user 工具）的 kind：与权限确认区分。 */
    public static final String QUESTION_KIND = "question";

    /** 权限确认的固定选项（顺序即语义：先允许后拒绝）。 */
    public static final List<String> PERMISSION_OPTIONS = List.of("允许", "拒绝");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SEGMENT_NONE = "none";
    private static final String SEGMENT_THINKING = "thinking";
    private static final String SEGMENT_CONTENT = "content";
    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_COMPLETED = "completed";
    private static final String STATUS_FAILED = "failed";
    private static final String RESULT_TYPE_KEY = "result_type";

    /** 结束前自动推送的门槛（DA agent-runner.ts 同值）：回答正文短于此、写入的文件长于此。 */
    private static final int AUTO_PUSH_THRESHOLD = 500;

    /** tool_result 另带解析后 result 对象的推送工具：前端后端按 result 对象生成推送卡片并存进会话。 */
    private static final Set<String> RESULT_OBJECT_TOOLS = Set.of("push_content", "push_file");

    // 权限确认问句里的入参是 Map.toString 形态（{k=v, …}）：兜底去掉其中的会话 / 租户保留键
    private static final java.util.regex.Pattern RESERVED_IN_TEXT =
            java.util.regex.Pattern.compile(",?\\s*__da_[A-Za-z]+=[^,}\\n]*");

    private final String taskId;
    private final String agentType;
    private final List<Map<String, Object>> toolCalls = new ArrayList<>();
    private final StringBuilder turnText = new StringBuilder();
    private final StringBuilder accumulated = new StringBuilder();
    private final Map<String, Map<String, Object>> callsByCoreId = new HashMap<>();
    private final Set<String> askedKeys = new HashSet<>();
    private final ToolCallIdLedger ledger;

    // 权限确认续跑：core 续跑时不再推模型的流式输出，最终回答只在结果里
    private final boolean isContinuation;

    private String segment = SEGMENT_NONE;
    private long segmentStartedAt;
    private int currentTurn = -1;
    private int lastLlmIndex = -1;
    private boolean toolBoundarySinceLastLlm;
    private boolean isTerminalEmitted;
    private boolean isAwaitingAnswer;
    private boolean isRunAborted;
    private String terminalStatus;
    private String terminalOutput;
    private String terminalError;
    private Object pendingTopAnswer;

    /**
     * 构造 per-task 翻译器。
     *
     * @param taskId 任务 id
     * @param agentType DA agentType（start 事件回显用，本类不消费，保留在事件载荷口径内）
     */
    public DaEventTranslator(String taskId, String agentType) {
        this(taskId, agentType, new ToolCallIdLedger());
    }

    /**
     * 构造翻译器，沿用任务的工具调用编号簿（续跑时传入同一编号簿）。
     *
     * @param taskId 任务 id
     * @param agentType DA agentType
     * @param ledger 工具调用编号簿
     */
    public DaEventTranslator(String taskId, String agentType, ToolCallIdLedger ledger) {
        this.taskId = taskId;
        this.agentType = agentType;
        this.ledger = ledger;
        this.isContinuation = ledger.beginRun() > 0;
    }

    /**
     * 翻译一个 core chunk。
     *
     * @param chunk runtime 规范化后的 QueryChunk
     * @return 0..n 个 DA 事件（有序）
     */
    public List<DaEvent> onChunk(QueryChunk chunk) {
        if (isTerminalEmitted || chunk == null) {
            return List.of();
        }
        if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            return failureOrPendingResult(extractErrorMessage(chunk.getData()), null);
        }
        if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
            List<DaEvent> asks = askUserEvents(chunk.getData());
            if (!asks.isEmpty()) {
                // 中断优先：本轮暂存的顶层 deep_agent_result 不是完成
                pendingTopAnswer = null;
            }
            return asks;
        }
        if (chunk.getData() instanceof Map<?, ?> data) {
            return dispatchCoreChunk(copyMap(data));
        }
        LOGGER.debug("da translator skips chunk with non-map data type={}", chunk.getType());
        return List.of();
    }

    /**
     * 流异常收尾（执行桥 onError）。
     *
     * @param error 失败原因
     * @return error+done 终态组（已终态则空）
     */
    public List<DaEvent> onStreamError(Throwable error) {
        if (isTerminalEmitted) {
            return List.of();
        }
        String message = error == null || error.getMessage() == null ? "unknown error" : error.getMessage();
        return failureOrPendingResult(message, error);
    }

    /**
     * 本轮是否被中止（core 任务循环没拿到这一轮的结果：到点、取消、中断）。执行桥据此在推出终态前
     * 停掉 core 留在后台的那一轮（core 取消一轮时不打断正在跑的工具）。
     *
     * @return true 表示被中止
     */
    public boolean isRunAborted() {
        return isRunAborted;
    }

    /**
     * 流以错误结束时的收尾。顶层结果已经到了、错误发生在 core 收尾时（如内存检查点逐出了还在跑的会话，收尾提交报
     * agent store not found），结果已定，以结果为准：中止（到点等）报可读原因，正常回答照常完成；收尾错误只记日志，
     * 不替代结果。中断轮次（等用户确认）的结果不算数——中断没能发出，按错误收尾。
     *
     * @param message 错误文本
     * @param cause 失败异常（流内错误 chunk 无异常对象时为 null；结构化失败码由此读取）
     * @return 终态事件
     */
    private List<DaEvent> failureOrPendingResult(String message, Throwable cause) {
        Object pending = pendingTopAnswer;
        pendingTopAnswer = null;
        if (pending == null || isInterruptRound(pending)) {
            return errorEvents(message, cause);
        }
        Object result = unwrapDeepAgentResult(pending);
        if (isErrorResult(result) || isPostRunCommitError(message)) {
            LOGGER.warn("da translator keeps the run result over a late stream error taskId={}: {}", taskId, message);
            return answerEvents(result);
        }
        return errorEvents(message, cause);
    }

    private static boolean isInterruptRound(Object pending) {
        return pending instanceof Map<?, ?> map && map.get("output") instanceof Map<?, ?> result
                && "interrupt".equals(result.get(RESULT_TYPE_KEY));
    }

    // core 收尾提交检查点失败（StatusCode CHECKPOINTER_POST_AGENT_EXECUTION_ERROR 111123）
    private static boolean isPostRunCommitError(String message) {
        return message != null && message.toLowerCase(java.util.Locale.ROOT).contains("post agent execute error");
    }

    /**
     * 流正常关闭收尾（执行桥 onComplete）。
     *
     * <p>中断待答（ask_user 已发、core run 已在 run 边界收尾）时不产出终态组：
     * 任务保持待答，SSE 由心跳保活，回答续跑后事件续写同一事件流（结构偏差见 L2）。
     * 否则兜底 done，保证关流事件恒在场。</p>
     *
     * @return 兜底 done（已终态或待答则空）
     */
    public List<DaEvent> onStreamClosed() {
        if (isTerminalEmitted || isAwaitingAnswer) {
            return List.of();
        }
        if (pendingTopAnswer != null) {
            Object pending = pendingTopAnswer;
            pendingTopAnswer = null;
            return answerEvents(unwrapDeepAgentResult(pending));
        }
        List<DaEvent> events = new ArrayList<>();
        endSegment(events, "complete");
        closeTurn(events);
        events.add(new DaEvent("done", Map.of("taskId", taskId, "status", STATUS_COMPLETED)));
        markTerminal(STATUS_COMPLETED, accumulated.toString(), null);
        return events;
    }

    /**
     * 取消收尾：cancelled + done(cancelled) 终态组（协作式取消由执行桥在下一 chunk 处触发；
     * 待答任务的取消由控制面直接调用）。
     *
     * @return cancelled 终态组（已终态则空）
     */
    public List<DaEvent> onCancelled() {
        if (isTerminalEmitted) {
            return List.of();
        }
        List<DaEvent> events = new ArrayList<>();
        endSegment(events, "cancelled");
        isAwaitingAnswer = false;
        pendingTopAnswer = null;
        events.add(new DaEvent("cancelled", Map.of("taskId", taskId)));
        events.add(new DaEvent("done", Map.of("taskId", taskId, "status", "cancelled")));
        markTerminal("cancelled", accumulated.toString(), null);
        return events;
    }

    /**
     * 是否有未终态的待回答问题（ask_user 已发且本 run 未终态）。
     *
     * @return true 表示待答
     */
    public boolean isAwaitingAnswer() {
        return isAwaitingAnswer;
    }

    /**
     * 终态（completed/failed/cancelled；未终态为空字符串）。
     *
     * @return 终态名
     */
    public String getTerminalStatus() {
        return terminalStatus == null ? "" : terminalStatus;
    }

    /**
     * 终态输出（无则为空字符串）。
     *
     * @return 输出
     */
    public String getTerminalOutput() {
        return terminalOutput == null ? "" : terminalOutput;
    }

    /**
     * 终态错误（无则为空字符串）。
     *
     * @return 错误
     */
    public String getTerminalError() {
        return terminalError == null ? "" : terminalError;
    }

    private List<DaEvent> dispatchCoreChunk(Map<String, Object> data) {
        Object type = data.get("type");
        int index = data.get("index") instanceof Number number ? number.intValue() : 0;
        Object payload = data.get("payload");
        if ("answer".equals(type)) {
            if (isDeepAgentResult(payload)) {
                pendingTopAnswer = payload;
                return List.of();
            }
            return answerEvents(payload);
        }
        if ("error".equals(type)) {
            return errorEvents(extractErrorMessage(payload));
        }
        List<DaEvent> events = new ArrayList<>();
        if ("llm_reasoning".equals(type)) {
            updateTurnForLlmChunk(events, index);
            appendTextDelta(events, payload, SEGMENT_THINKING);
        } else if ("llm_output".equals(type)) {
            updateTurnForLlmChunk(events, index);
            appendTextDelta(events, payload, SEGMENT_CONTENT);
        } else if ("llm_usage".equals(type)) {
            appendUsage(events, payload);
        } else if ("tool_call".equals(type)) {
            toolBoundarySinceLastLlm = true;
            appendToolCall(events, payload);
        } else if ("tool_result".equals(type) || "tool_output".equals(type)) {
            // tool_output 为 core 原生结果块的现行类型名(由 tool_result 改名);旧名保留兼容
            toolBoundarySinceLastLlm = true;
            appendToolResult(events, payload);
        } else if (TodoProgressRail.CHUNK_TYPE.equals(type) && payload instanceof Map<?, ?> todos) {
            // 待办进度（TodoProgressRail 按 core todo_* 改动写出整份清单）原样转给前端进度面板
            events.add(new DaEvent("todo_update", copyMap(todos)));
        } else {
            LOGGER.debug("da translator skips unknown core chunk type={}", type);
        }
        return events;
    }

    private List<DaEvent> answerEvents(Object payload) {
        // issue #387：core 模型重试耗尽等错误分支产出 result_type=error + 失败说明 output
        // （ReActAgent.buildErrorResult），必须走 error+done{failed} 映射，
        // 不得把失败文本当正常 output 落 complete+done{completed}（静默失败）
        if (isErrorResult(payload)) {
            return errorEvents(errorMessageOf(payload));
        }
        List<DaEvent> events = new ArrayList<>();
        Object output = payload instanceof Map<?, ?> map ? map.get("output") : payload;
        if (isContinuation && accumulated.length() == 0 && output instanceof String text && !text.isBlank()) {
            // 续跑没有流式正文：把最终回答补成一段正文，页面按正常消息展示，不必只靠 complete
            appendTextDelta(events, Map.of("content", text), SEGMENT_CONTENT);
        }
        endSegment(events, "complete");
        closeTurn(events);
        autoPushUnpushedFile(events, output == null ? accumulated.toString() : String.valueOf(output));
        Map<String, Object> completeData = new LinkedHashMap<>();
        completeData.put("taskId", taskId);
        completeData.put("output", output);
        completeData.put("toolCalls", List.copyOf(toolCalls));
        events.add(new DaEvent("complete", completeData));
        Map<String, Object> doneData = new LinkedHashMap<>();
        doneData.put("taskId", taskId);
        doneData.put("status", STATUS_COMPLETED);
        doneData.put("output", output);
        events.add(new DaEvent("done", doneData));
        markTerminal(STATUS_COMPLETED, output == null ? accumulated.toString() : String.valueOf(output), null);
        return events;
    }

    private List<DaEvent> errorEvents(String rawMessage) {
        return errorEvents(rawMessage, null);
    }

    private List<DaEvent> errorEvents(String rawMessage, Throwable cause) {
        // core 流式帧间隔超时的原文看不出是运行太久没有输出，换成可读说明（原文保留在括号里）
        String message = DaRunTimeout.describeStreamError(rawMessage);
        List<DaEvent> events = new ArrayList<>();
        endSegment(events, "complete");
        // 错误码唯一派生点：结构化失败码优先，文案启发式兜底（同步口直接消费本信封的 code）
        String code = DaErrorCodes.fromFailure(cause, message);
        String display = message + DaErrorCodes.guidanceOf(code);
        events.add(new DaEvent("error", Map.of("taskId", taskId, "error", display, "code", code)));
        events.add(new DaEvent("done", Map.of("taskId", taskId, "status", STATUS_FAILED, "error", display)));
        markTerminal(STATUS_FAILED, null, display);
        return events;
    }

    private void markTerminal(String status, String output, String error) {
        isTerminalEmitted = true;
        terminalStatus = status;
        terminalOutput = output;
        terminalError = error;
    }

    private static boolean isErrorResult(Object payload) {
        return payload instanceof Map<?, ?> map && "error".equals(map.get(RESULT_TYPE_KEY));
    }

    private static String errorMessageOf(Object payload) {
        if (payload instanceof Map<?, ?> map && map.get("output") != null) {
            return String.valueOf(map.get("output"));
        }
        return "task failed";
    }

    private static boolean isDeepAgentResult(Object payload) {
        return payload instanceof Map<?, ?> map && map.get("output") instanceof Map<?, ?> output
                && "deep_agent_result".equals(output.get("type"));
    }

    /**
     * 拆包顶层 deep_agent_result：错误轮次映射为 error；否则取其字符串输出，非字符串输出
     * （中断轮次的工具快照等）回落为本任务已累积的正文，不把原始对象当输出。
     *
     * @param payload 顶层 answer 载荷
     * @return answerEvents 可消费的载荷
     */
    private Object unwrapDeepAgentResult(Object payload) {
        Map<?, ?> result = (Map<?, ?>) ((Map<?, ?>) payload).get("output");
        if ("error".equals(result.get(RESULT_TYPE_KEY))) {
            return Map.of(RESULT_TYPE_KEY, "error", "output", String.valueOf(result.get("output")));
        }
        Optional<String> abort = runAbortOf(result);
        if (abort.isPresent()) {
            isRunAborted = true;
            return Map.of(RESULT_TYPE_KEY, "error", "output", abort.get());
        }
        Object output = result.get("output");
        String text = output instanceof String value && !value.isBlank() ? value : accumulated.toString();
        return Map.of(RESULT_TYPE_KEY, "answer", "output", text);
    }

    /**
     * 任务循环没拿到本轮结果：core 等一轮超时（completion_timeout）、被取消、被中断或这一轮失败时，
     * 最后一轮结果只有 error 键（TaskLoopEventHandler.waitCompletion）；运行被拒绝时 error 在顶层。
     * 这些都不是完成，不能报 completed 空回答。
     *
     * @param result 顶层 deep_agent_result
     * @return 可读的失败原因
     */
    private static Optional<String> runAbortOf(Map<?, ?> result) {
        Object error = result.get("error");
        if (error == null && result.get("final_result") instanceof Map<?, ?> finalRound) {
            error = finalRound.get("error");
        }
        if (error == null || String.valueOf(error).isBlank()) {
            return Optional.empty();
        }
        return Optional.of(DaRunTimeout.describeAbort(String.valueOf(error)));
    }

    private void appendTextDelta(List<DaEvent> events, Object payload, String targetSegment) {
        if (!(payload instanceof Map<?, ?> map) || !(map.get("content") instanceof String text) || text.isBlank()) {
            return;
        }
        openSegment(events, targetSegment);
        String deltaEvent = SEGMENT_THINKING.equals(targetSegment) ? "thinking_delta" : "content_delta";
        events.add(new DaEvent(deltaEvent, Map.of("delta", text, "taskId", taskId, "turn", Math.max(currentTurn, 0))));
        if (SEGMENT_CONTENT.equals(targetSegment)) {
            turnText.append(text);
            accumulated.append(text);
        }
    }

    private void appendUsage(List<DaEvent> events, Object payload) {
        Object usage = payload instanceof Map<?, ?> map ? map.get("usage_metadata") : null;
        if (usage == null) {
            return;
        }
        events.add(new DaEvent("turn_usage",
                Map.of("taskId", taskId, "turn", Math.max(currentTurn, 0), "usage", usage)));
    }

    private void appendToolCall(List<DaEvent> events, Object payload) {
        if (!(payload instanceof Map<?, ?> map) || !(map.get("tool_name") instanceof String toolName)) {
            return;
        }
        Optional<String> coreId = coreToolCallId(map);
        if (coreId.isPresent() && callsByCoreId.containsKey(coreId.get())) {
            return;
        }
        Optional<String> knownId = coreId.flatMap(ledger::displayIdOf);
        if (knownId.isPresent()) {
            // 续跑时 core 重发了前一次运行已发出的调用：只在本地挂上原 id 供结果配对，不再发事件
            Map<String, Object> resumed = new LinkedHashMap<>(Map.of("id", knownId.get(), "toolName", toolName,
                    "status", STATUS_RUNNING));
            resumed.put("input", SecretArgsMasking.maskArgs(toolInput(map).orElse(null)));
            toolCalls.add(resumed);
            callsByCoreId.put(coreId.get(), resumed);
            ledger.takePending(coreId.get());
            return;
        }
        endSegment(events, "tool_call");
        int sameNameCount = ledger.nextSeq(toolName);
        String toolCallId = taskId + "-tc-" + Math.max(currentTurn, 0) + "-" + sameNameCount + "-" + toolName;
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("id", toolCallId);
        call.put("toolName", toolName);
        call.put("input", SecretArgsMasking.maskArgs(toolInput(map).orElse(null)));
        call.put("status", STATUS_RUNNING);
        toolCalls.add(call);
        coreId.ifPresent(id -> {
            callsByCoreId.put(id, call);
            // 10-22 core 0b58282c 起续跑段只发被确认调用的结果、不再重发调用：记下调用，续跑的翻译器从编号簿取回
            ledger.recordStarted(id, toolCallId, call);
        });
        // 发出事件持快照：toolCalls 列表里的可变实例随后由 tool_result 回填 status/output
        // （complete 汇总需要终态），已发出的 tool_call 事件不得被二次改写
        // （重放与实况同源契约）；快照为浅拷贝即够（回填只动顶层键）
        events.add(new DaEvent("tool_call", copyMap(call)));
    }

    private void appendToolResult(List<DaEvent> events, Object payload) {
        if (!(payload instanceof Map<?, ?> map) || !(map.get("tool_name") instanceof String toolName)) {
            return;
        }
        String output = payloadResultText(map);
        Optional<String> resultCoreId = coreToolCallId(map);
        // 10-22 core 0b58282c 的流式续跑：被确认的调用不再重发 tool_call、直接来结果。本段没见过这个调用时
        // 从编号簿取回前一段记下的调用（名称、入参），本段的 complete 汇总与结束前自动推送才看得到它
        // （第五次全量实测 FIN-01：写了报告没推送、回答很短，却没有自动补推）
        resultCoreId.filter(id -> !callsByCoreId.containsKey(id)).flatMap(ledger::takePending).ifPresent(pending -> {
            pending.put("status", STATUS_RUNNING);
            toolCalls.add(pending);
            callsByCoreId.put(resultCoreId.get(), pending);
        });
        Optional<Map<String, Object>> paired = resultCoreId.map(callsByCoreId::get)
                .or(() -> findRunningCall(toolName));
        if (paired.isPresent() && !STATUS_RUNNING.equals(paired.get().get("status"))) {
            return;
        }
        String toolCallId = paired.map(call -> String.valueOf(call.get("id")))
                .or(() -> coreToolCallId(map).flatMap(ledger::displayIdOf))
                .orElse(taskId + "-tc-" + Math.max(currentTurn, 0) + "-" + toolName);
        String finalStatus = "error".equals(map.get("status")) ? STATUS_FAILED : STATUS_COMPLETED;
        paired.ifPresent(call -> {
            call.put("status", finalStatus);
            call.put("output", output);
            ledger.recordFinished(call);
        });
        resultCoreId.ifPresent(ledger::takePending);
        Map<String, Object> data = new LinkedHashMap<>(
                Map.of("id", toolCallId, "toolName", toolName, "output", output));
        // 前端后端（TS 事件约定 tool_result.result 是工具返回对象）只在 result 是对象时生成推送卡片、存进会话；
        // 只有 output 字符串时卡片一律不出现
        if (RESULT_OBJECT_TOOLS.contains(toolName)) {
            tryParseObject(output).ifPresent(result -> data.put("result", result));
        }
        events.add(new DaEvent("tool_result", data));
        appendToolResultSpecials(events, toolName, output);
    }

    /**
     * 结束前自动推送（迁移自 DA agent-runner.ts 的 auto-push compensation，原版 finish 工具里做）：本次运行写过
     * 文件却一次都没推送、回答正文又很短时，把写入内容最长的文件补推成卡片，免得用户只看到一句“已写入”。
     * 正文取 write_file 的入参；之后被 edit_file 改过的文件不补推（内容可能已变）；
     * 推送类调用不论成败都视为模型已自行处理推送。
     *
     * @param events 事件列表
     * @param answer 最终回答
     */
    private void autoPushUnpushedFile(List<DaEvent> events, String answer) {
        if (answer.strip().length() >= AUTO_PUSH_THRESHOLD) {
            return;
        }
        Map<String, String> written = new LinkedHashMap<>();
        // 跨续跑看全任务：权限确认前后的调用分属不同翻译器，已完成的调用记在本任务共用的 ledger 里；本段未完成的也算
        List<Map<String, Object>> calls = new ArrayList<>(ledger.finishedCalls());
        toolCalls.stream().filter(call -> !STATUS_COMPLETED.equals(call.get("status"))).forEach(calls::add);
        for (Map<String, Object> call : calls) {
            String tool = String.valueOf(call.get("toolName"));
            if (tool.startsWith("push_")) {
                return;
            }
            if (call.get("input") instanceof Map<?, ?> args && args.get("path") != null) {
                String path = String.valueOf(args.get("path"));
                boolean isWritten = "write_file".equals(tool) && args.get("content") instanceof String
                        && STATUS_COMPLETED.equals(call.get("status"))
                        && !String.valueOf(call.get("output")).contains("\"error\"");
                if ("edit_file".equals(tool)) {
                    written.remove(path);
                }

                // isWritten 只认 write_file，与上面的 edit_file 分支互斥
                if (isWritten) {
                    written.put(path, String.valueOf(args.get("content")));
                }
            }
        }
        written.entrySet().stream().filter(entry -> entry.getValue().strip().length() > AUTO_PUSH_THRESHOLD)
                .max(java.util.Comparator.comparingInt(entry -> entry.getValue().length()))
                .ifPresent(entry -> {
                    String path = entry.getKey();
                    LOGGER.info("auto-pushed unpushed file {} ({} chars) task={}", path, entry.getValue().length(),
                            taskId);
                    events.add(new DaEvent("push_content", Map.of("type", "markdown",
                            "title", path.substring(path.lastIndexOf('/') + 1), "data", entry.getValue(),
                            "dataLength", entry.getValue().length(), "filePath", path, "autoPushed", true)));
                });
    }

    private void appendToolResultSpecials(List<DaEvent> events, String toolName, String output) {
        Optional<Map<String, Object>> parsed = tryParseObject(output);
        if (parsed.isEmpty()) {
            return;
        }
        Map<String, Object> result = parsed.get();
        if ("ask_user".equals(toolName) && result.containsKey("answer")) {
            events.add(new DaEvent("ask_user_answered", Map.of("taskId", taskId, "answer", result.get("answer"))));
            return;
        }
        if ("push_content".equals(toolName) && Boolean.TRUE.equals(result.get("pushed"))
                && result.get("error") == null) {
            events.add(new DaEvent("push_content", pushContentData(result)));
        }
        // push_file 不再另发 push_content 事件：前端从这个事件生成的文件卡不带文件名、下载地址，与它按 tool_result 的
        // result 对象（RESULT_OBJECT_TOOLS）生成的文件卡去重不上，页面会多出一张空文件卡；push_content（Markdown 等）
        // 两张卡内容相同、前端能去重，照旧发。
    }

    private Map<String, Object> pushContentData(Map<String, Object> parsed) {
        Map<String, Object> data = new LinkedHashMap<>();
        copyIfPresent(data, parsed, "type");
        copyIfPresent(data, parsed, "title");
        String content = parsed.get("data") instanceof String text ? text : "";
        data.put("data", content);
        Object dataLength = parsed.get("dataLength");
        data.put("dataLength", dataLength instanceof Number number ? number.intValue() : content.length());
        copyIfPresent(data, parsed, "format");
        copyIfPresent(data, parsed, "timestamp");
        copyIfPresent(data, parsed, "filePath");
        return data;
    }

    private List<DaEvent> askUserEvents(Object data) {
        if (!(data instanceof Map<?, ?> map)) {
            return List.of();
        }
        Object items = map.get("items");
        if (items instanceof List<?> list) {
            List<DaEvent> events = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> itemMap) {
                    askUserEvent(itemMap).forEach(events::add);
                }
            }
            return events;
        }
        return askUserEvent(map);
    }

    private List<DaEvent> askUserEvent(Map<?, ?> interrupt) {
        Object question = interrupt.get("message");
        if (!(question instanceof String text) || text.isBlank()) {
            LOGGER.debug("da translator skips interrupt without extractable question");
            return List.of();
        }
        if (!askedKeys.add(interruptKey(interrupt, text))) {
            return List.of();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", SecretArgsMasking.maskText(withoutReservedText(text)));
        data.put("options", extractOptions(interrupt.get("context")));
        flattenSingleQuestion(data, interrupt.get("context"));
        data.put("taskId", taskId);
        if (isPermissionInterrupt(interrupt)) {
            // issue #438：权限确认中断要带身份与选项——前端按 options 渲染允许/拒绝按钮，
            // toolCallId 是回答经 runtime.remoteToolResults 定向回填的键
            data.put("kind", PERMISSION_CONFIRM_KIND);
            data.put("options", PERMISSION_OPTIONS);
            copyFirstPresent(data, interrupt, "toolCallId", "toolCallId", "tool_call_id", "id");
            copyFirstPresent(data, interrupt, "toolName", "toolName", "tool_name");
            copyFromInterruptRequest(data, interrupt);
        } else {
            data.put("kind", QUESTION_KIND);
            copyFirstPresent(data, interrupt, "toolCallId", "toolCallId", "tool_call_id", "id");
            copyFirstPresent(data, interrupt, "toolName", "toolName", "tool_name");
            data.putIfAbsent("toolName", "ask_user");
        }
        isAwaitingAnswer = true;
        return List.of(new DaEvent("ask_user", data));
    }

    static String withoutReservedText(String text) {
        return text == null || !text.contains("__da_") ? text : RESERVED_IN_TEXT.matcher(text).replaceAll("");
    }

    private static String interruptKey(Map<?, ?> interrupt, String message) {
        if (interrupt.get("toolCallId") instanceof String id && !id.isBlank()) {
            return id;
        }
        if (interrupt.get("payload") instanceof InteractionOutput interaction && interaction.getId() != null) {
            return String.valueOf(interaction.getId());
        }
        return message;
    }

    private static boolean isPermissionInterrupt(Map<?, ?> interrupt) {
        Object schema = extractPayloadSchema(interrupt);
        if (!(schema instanceof Map<?, ?> schemaMap)) {
            return false;
        }
        // 真实 schema 形态（core PermissionInterruptRail.permissionPayloadSchema）：
        // JSON-schema 风格 {type, properties:{approved, feedback, persist_allow}}
        if (schemaMap.get("properties") instanceof Map<?, ?> properties) {
            return properties.containsKey("approved");
        }
        // 容错：扁平形态（序列化/第三方适配变体）
        return schemaMap.containsKey("approved");
    }

    private static Object extractPayloadSchema(Map<?, ?> interrupt) {
        // 真实链路（agent-service-adapters-agentcore toInterruptData 实测）：顶层只拍平
        // message/context/toolCallId/toolName，payloadSchema 不透传；payload 键携带活对象
        // InteractionOutput(value=InterruptRequest)，schema 须从对象读取（!808 评审整改）
        Object schema = extractInterruptRequest(interrupt)
                .map(InterruptRequest::getPayloadSchema)
                .orElse(null);
        if (schema == null) {
            schema = interrupt.get("payloadSchema");
        }
        if (schema == null) {
            schema = interrupt.get("payload_schema");
        }
        if (schema == null && interrupt.get("payload") instanceof Map<?, ?> payloadMap) {
            schema = payloadMap.get("payloadSchema");
            if (schema == null) {
                schema = payloadMap.get("payload_schema");
            }
        }
        return schema;
    }

    private static Optional<InterruptRequest> extractInterruptRequest(Map<?, ?> interrupt) {
        if (interrupt.get("payload") instanceof InteractionOutput interaction
                && interaction.getValue() instanceof InterruptRequest request) {
            return Optional.of(request);
        }
        return Optional.empty();
    }

    private static void copyFromInterruptRequest(Map<String, Object> data, Map<?, ?> interrupt) {
        // 顶层拍平缺失时的兜底：从 payload 活对象取身份键
        if (!(extractInterruptRequest(interrupt).orElse(null) instanceof ToolCallInterruptRequest toolRequest)) {
            return;
        }
        if (!data.containsKey("toolCallId") && toolRequest.getToolCallId() != null
                && !toolRequest.getToolCallId().isBlank()) {
            data.put("toolCallId", toolRequest.getToolCallId());
        }
        if (!data.containsKey("toolName") && toolRequest.getToolName() != null
                && !toolRequest.getToolName().isBlank()) {
            data.put("toolName", toolRequest.getToolName());
        }
    }

    private static void copyFirstPresent(Map<String, Object> data, Map<?, ?> interrupt, String targetKey,
            String... candidateKeys) {
        for (String key : candidateKeys) {
            Object value = interrupt.get(key);
            if (value instanceof String text && !text.isBlank()) {
                data.put(targetKey, text);
                return;
            }
        }
        Object context = interrupt.get("context");
        if ("toolName".equals(targetKey) && context instanceof Map<?, ?> contextMap
                && contextMap.get("tool_name") instanceof String name && !name.isBlank()) {
            data.put(targetKey, name);
        }
    }

    /**
     * ask_user 提问（core AskUserRail：context.questions=[{question, header, options:[{label}]}]）：
     * 只有一个问题时把问题文本与选项标签拍平到 question / options，前端按原有单问题卡片渲染；
     * 多个问题时保留 core 拼好的整段文案，并附结构化 questions。
     *
     * @param data 事件载荷（就地改写）
     * @param context 中断上下文
     */
    private static void flattenSingleQuestion(Map<String, Object> data, Object context) {
        if (!(context instanceof Map<?, ?> map) || !(map.get("questions") instanceof List<?> questions)
                || questions.isEmpty()) {
            return;
        }
        data.put("questions", questions);
        if (questions.size() != 1 || !(questions.get(0) instanceof Map<?, ?> single)
                || !(single.get("question") instanceof String questionText) || questionText.isBlank()) {
            return;
        }
        data.put("question", questionText);
        List<String> labels = new ArrayList<>();
        if (single.get("options") instanceof List<?> options) {
            for (Object option : options) {
                Object label = option instanceof Map<?, ?> optionMap ? optionMap.get("label") : option;
                if (label != null && !String.valueOf(label).isBlank()) {
                    labels.add(String.valueOf(label));
                }
            }
        }
        data.put("options", labels);
    }

    private Object extractOptions(Object context) {
        if (context instanceof Map<?, ?> map && map.get("options") instanceof List<?> options) {
            return options;
        }
        return List.of();
    }

    /**
     * llm chunk 轮次判定：index 是单次模型流式调用内的 chunk 序号（轮内递增、轮间归零），
     * 新轮次 = index 回退，或工具边界后 index 未越过前值（单 chunk 短回复两轮首 chunk 同为 0，
     * 只能靠工具边界识别）。index 递增只是同轮内的下一个 token，不合成任何边界事件。
     * 模型流重试也会回退 index——此时按新轮次收段，下游重新开段，优于漏掉真实轮次。
     *
     * @param events 事件产出列表（就地追加）
     * @param index 当前 llm chunk 的轮内序号
     */
    private void updateTurnForLlmChunk(List<DaEvent> events, int index) {
        if (currentTurn == -1) {
            currentTurn = 0;
            lastLlmIndex = index;
            return;
        }
        boolean isNewModelCall = index < lastLlmIndex || (toolBoundarySinceLastLlm && index <= lastLlmIndex);
        if (isNewModelCall) {
            closeTurn(events);
            currentTurn++;
            toolBoundarySinceLastLlm = false;
        }
        lastLlmIndex = index;
    }

    private void closeTurn(List<DaEvent> events) {
        endSegment(events, "turn_end");
        if (currentTurn < 0) {
            return;
        }
        events.add(new DaEvent("turn", Map.of("turn", currentTurn, "taskId", taskId)));
        if (turnText.length() > 0) {
            events.add(new DaEvent("content",
                    Map.of("content", turnText.toString(), "accumulated", accumulated.toString())));
        }
        turnText.setLength(0);
    }

    private void openSegment(List<DaEvent> events, String targetSegment) {
        if (!segment.equals(targetSegment) && !SEGMENT_NONE.equals(segment)) {
            endSegment(events, "segment_switch");
        }
        if (!segment.equals(targetSegment)) {
            events.add(new DaEvent(targetSegment + "_start",
                    Map.of("taskId", taskId, "turn", Math.max(currentTurn, 0))));
            segmentStartedAt = System.currentTimeMillis();
            segment = targetSegment;
        }
    }

    private void endSegment(List<DaEvent> events, String reason) {
        if (SEGMENT_NONE.equals(segment)) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", taskId);
        data.put("turn", Math.max(currentTurn, 0));
        data.put("durationMs", System.currentTimeMillis() - segmentStartedAt);
        data.put("reason", reason);
        events.add(new DaEvent(segment + "_end", data));
        segment = SEGMENT_NONE;
    }

    private Optional<Map<String, Object>> findRunningCall(String toolName) {
        for (Map<String, Object> call : toolCalls) {
            if (toolName.equals(call.get("toolName")) && STATUS_RUNNING.equals(call.get("status"))) {
                return Optional.of(call);
            }
        }
        return Optional.empty();
    }

    private static String payloadResultText(Map<?, ?> map) {
        if ("error".equals(map.get("status"))) {
            return String.valueOf(map.get("error"));
        }
        Object result = map.containsKey("result") ? map.get("result") : map.get("tool_result");
        return result == null ? "" : String.valueOf(result);
    }

    private static Optional<String> coreToolCallId(Map<?, ?> map) {
        return map.get("tool_call_id") instanceof String id && !id.isBlank() ? Optional.of(id) : Optional.empty();
    }

    private static Optional<Object> toolInput(Map<?, ?> map) {
        // 会话 / 租户保留键不给前端看
        Object args = DaReservedArgsRail.withoutReserved(DaJson.callArguments(map));
        if (args instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                return Optional.of(DaJson.parse(trimmed).orElse(text));
            }
            return "null".equals(trimmed) ? Optional.empty() : Optional.of(text);
        }
        return Optional.ofNullable(args);
    }

    private static Optional<Map<String, Object>> tryParseObject(String text) {
        if (text == null || !text.startsWith("{")) {
            return Optional.empty();
        }
        try {
            Object parsed = MAPPER.readValue(text, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                return Optional.of(copyMap(map));
            }
            return Optional.empty();
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            return Optional.empty();
        }
    }

    private static String extractErrorMessage(Object data) {
        if (data instanceof Map<?, ?> map) {
            // runtime 规范化信封 {type,index,payload}：解包到 payload 再取错误文本
            if (map.get("payload") instanceof Map<?, ?> payload) {
                return extractErrorMessage(payload);
            }
            if (map.get("output") != null) {
                return String.valueOf(map.get("output"));
            }
            if (map.get("error") != null) {
                return String.valueOf(map.get("error"));
            }
        }
        return data == null ? "unknown error" : String.valueOf(data);
    }

    private static void copyIfPresent(Map<String, Object> target, Map<String, Object> source, String key) {
        if (source.get(key) != null) {
            target.put(key, source.get(key));
        }
    }

    private static Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    /**
     * 读取本任务的 agentType（构造时固定）。
     *
     * @return agentType
     */
    public String getAgentType() {
        return agentType;
    }
}
