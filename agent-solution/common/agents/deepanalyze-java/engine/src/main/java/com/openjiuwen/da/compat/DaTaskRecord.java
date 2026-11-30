/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.agents.reactrails.toolkit.ToolCallIdLedger;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 任务运行态记录（compat 注册表条目）。
 *
 * @since 0.1.1
 */
public class DaTaskRecord {
    private final String taskId;
    private final String sessionId;
    private final String agentType;
    private final String input;
    private final long createdAt;
    private volatile String status = "running";
    private volatile long completedAt;
    private volatile String output;
    private volatile String error;
    private final AtomicBoolean isAwaitingQuestion = new AtomicBoolean();

    // 权限确认回答簿：已发出还没回答的确认、本次运行发出的确认、先到的回答；与待答标记同由本对象锁保护
    private final Set<String> openPermissionAsks = new LinkedHashSet<>();
    private final Set<String> runPermissionAsks = new LinkedHashSet<>();
    private final Map<String, Object> earlyAnswers = new LinkedHashMap<>();
    private final ToolCallIdLedger toolCallLedger = new ToolCallIdLedger();
    private volatile boolean isCancelRequested;
    private final AtomicInteger injectedCount = new AtomicInteger();
    private volatile Map<String, Object> carriedMetadata = Map.of();

    /**
     * 构造任务记录。
     *
     * @param taskId 任务 id
     * @param sessionId 会话 id
     * @param agentType agent 类型
     * @param input 用户输入
     */
    public DaTaskRecord(String taskId, String sessionId, String agentType, String input) {
        this.taskId = taskId;
        this.sessionId = sessionId;
        this.agentType = agentType;
        this.input = input;
        this.createdAt = System.currentTimeMillis();
    }

    /**
     * 续跑需沿用的请求级元数据（租户、知识库范围、联网开关——回答续跑的请求体不带这些，
     * 不沿用则续跑阶段的工具上下文丢范围）。
     *
     * @return 元数据（不可变）
     */
    public Map<String, Object> getCarriedMetadata() {
        return carriedMetadata;
    }

    /**
     * 设置续跑需沿用的请求级元数据。
     *
     * @param carriedMetadata 元数据
     */
    public void setCarriedMetadata(Map<String, Object> carriedMetadata) {
        this.carriedMetadata = carriedMetadata == null ? Map.of() : Map.copyOf(carriedMetadata);
    }

    /**
     * 任务 id。
     *
     * @return id
     */
    public String getTaskId() {
        return taskId;
    }

    /**
     * 会话 id。
     *
     * @return 会话 id
     */
    public String getSessionId() {
        return sessionId;
    }

    /**
     * agent 类型。
     *
     * @return 类型
     */
    public String getAgentType() {
        return agentType;
    }

    /**
     * 用户输入。
     *
     * @return 输入
     */
    public String getInput() {
        return input;
    }

    /**
     * 创建时刻（毫秒）。
     *
     * @return 时刻
     */
    public long getCreatedAt() {
        return createdAt;
    }

    /**
     * 状态（running/completed/failed/cancelled）。
     *
     * @return 状态
     */
    public String getStatus() {
        return status;
    }

    /**
     * 完成时刻。
     *
     * @return 毫秒
     */
    public long getCompletedAt() {
        return completedAt;
    }

    /**
     * 最终输出。
     *
     * @return 输出
     */
    public String getOutput() {
        return output;
    }

    /**
     * 错误信息。
     *
     * @return 错误
     */
    public String getError() {
        return error;
    }

    /**
     * 是否有待回答问题。
     *
     * @return true 表示等待回答
     */
    public boolean isAwaitingQuestion() {
        return isAwaitingQuestion.get();
    }

    /**
     * 原子认领待答问题（answer 端点用）：仅当当前处于待答时一次性迁移为非待答，
     * 并发两次回答只有一个成功（评审整改：check-then-set 原子化）。
     *
     * @return 认领成功返回 true
     */
    public synchronized boolean claimAnswer() {
        return isAwaitingQuestion.compareAndSet(true, false);
    }

    /**
     * 最近发出、还没回答的权限确认工具调用 id（无则 null；回答不带 toolCallId 时默认回填它）。
     *
     * @return 挂起的 toolCallId
     */
    public synchronized String getPendingPermissionToolCallId() {
        String latest = null;
        for (String id : openPermissionAsks) {
            latest = id;
        }
        return latest;
    }

    /**
     * 还没回答的权限确认（取消时按拒绝回填，清掉 core 里挂着的中断）。
     *
     * @return 工具调用 id 列表（副本）
     */
    public synchronized List<String> openPermissionAskIds() {
        return List.copyOf(openPermissionAsks);
    }

    /**
     * 一次运行（首轮或续跑）开始：清空“本次运行发出的确认”。
     */
    public synchronized void beginRun() {
        runPermissionAsks.clear();
    }

    /**
     * 运行中发出了一条权限确认（core 每次续跑都会把仍未回答的确认重发一遍）。
     *
     * @param toolCallId 工具调用 id
     * @return 这条确认不必再推给前端：已有先到的回答（收尾时自动续跑），或者本任务已经下发过、还没回答
     */
    public synchronized boolean notePermissionAsk(String toolCallId) {
        runPermissionAsks.add(toolCallId);
        if (earlyAnswers.containsKey(toolCallId)) {
            return true;
        }
        return !openPermissionAsks.add(toolCallId);
    }

    /**
     * 受理一条回答：任务停在提问处则认领；还在运行、回答指向一条已发出未回答的权限确认则先存下，
     * 等运行停到这条确认时自动续跑；其余拒绝。带 toolCallId 而本任务没有这条未回答的确认时拒绝。
     *
     * @param toolCallId 回答指向的工具调用 id（可空）
     * @param permissionPayload 按权限确认解读的回填载荷（先存下时用）
     * @return 受理结果；认领时附带要回填的权限确认 id（为空表示按普通文本续跑）
     */
    public synchronized AnswerAdmission admitAnswer(String toolCallId, Object permissionPayload) {
        boolean isTargeted = toolCallId != null && !toolCallId.isBlank();
        if (isTargeted && !openPermissionAsks.isEmpty() && !openPermissionAsks.contains(toolCallId)) {
            return AnswerAdmission.REJECTED;
        }
        if (isAwaitingQuestion.compareAndSet(true, false)) {
            String target = isTargeted && openPermissionAsks.contains(toolCallId)
                    ? toolCallId : getPendingPermissionToolCallId();
            if (target != null) {
                openPermissionAsks.remove(target);
            }
            return new AnswerAdmission(AnswerAdmission.Kind.CLAIMED, target);
        }
        if (isTargeted && openPermissionAsks.contains(toolCallId) && "running".equals(status)) {
            openPermissionAsks.remove(toolCallId);
            earlyAnswers.put(toolCallId, permissionPayload);
            return new AnswerAdmission(AnswerAdmission.Kind.QUEUED, toolCallId);
        }
        return AnswerAdmission.REJECTED;
    }

    /**
     * 运行停在提问处的收尾：本次运行发出的确认里有先到的回答时取出（不进入待答，由执行桥带着它们续跑），
     * 否则进入待答。不在本次运行确认之列的先到回答已失效，丢弃。
     *
     * @param canResume 调用方能否接着续跑（不能时一律进入待答）
     * @return 要回填的回答（toolCallId → 载荷）；空表示已进入待答
     */
    public synchronized Map<String, Object> settleAwaiting(boolean canResume) {
        Map<String, Object> matched = new LinkedHashMap<>();
        if (canResume) {
            for (String id : runPermissionAsks) {
                if (earlyAnswers.containsKey(id)) {
                    matched.put(id, earlyAnswers.get(id));
                }
            }
        }
        earlyAnswers.clear();
        openPermissionAsks.retainAll(runPermissionAsks);
        openPermissionAsks.removeAll(matched.keySet());
        runPermissionAsks.clear();
        if (matched.isEmpty()) {
            isAwaitingQuestion.set(true);
        }
        return matched;
    }

    /**
     * 本任务跨续跑沿用的工具调用编号簿。
     *
     * @return 编号簿
     */
    public ToolCallIdLedger getToolCallLedger() {
        return toolCallLedger;
    }

    /**
     * 是否已请求取消。
     *
     * @return true 表示已请求取消
     */
    public boolean isCancelRequested() {
        return isCancelRequested;
    }

    /**
     * 标记终态。
     *
     * @param finalStatus 终态
     * @param finalOutput 输出（可为空）
     * @param failure 错误（可为空）
     */
    public synchronized void markFinished(String finalStatus, String finalOutput, String failure) {
        this.status = finalStatus;
        this.output = finalOutput;
        this.error = failure;
        this.completedAt = System.currentTimeMillis();
        this.isAwaitingQuestion.set(false);
        openPermissionAsks.clear();
        runPermissionAsks.clear();
        earlyAnswers.clear();
    }

    /**
     * 设置待回答标记。
     *
     * @param awaiting 是否等待回答
     */
    public synchronized void setAwaitingQuestion(boolean awaiting) {
        this.isAwaitingQuestion.set(awaiting);
    }

    /**
     * 请求取消（协作式）。
     */
    public void requestCancel() {
        this.isCancelRequested = true;
    }

    /**
     * 累计一次注入消息并返回累计值（core 未暴露 steering 队列深度，
     * 适配层以本任务累计注入计数充当 queueLength 回值，语义偏差见 L2）。
     *
     * @return 累计注入次数
     */
    public int countInjection() {
        return injectedCount.incrementAndGet();
    }

    /**
     * 回答受理结果。
     *
     * @param kind 受理方式
     * @param permissionToolCallId 认领时要回填的权限确认 id、先存下时的 id（拒绝时为空）
     */
    public record AnswerAdmission(Kind kind, String permissionToolCallId) {
        /** 拒绝（没有可回答的提问）。 */
        public static final AnswerAdmission REJECTED = new AnswerAdmission(Kind.REJECTED, null);

        /**
         * 受理方式。
         */
        public enum Kind {
            /** 任务停在提问处，本次回答认领并续跑。 */
            CLAIMED,
            /** 任务还在运行，回答先存下，运行停到这条确认时自动续跑。 */
            QUEUED,
            /** 没有可回答的提问。 */
            REJECTED
        }
    }
}
