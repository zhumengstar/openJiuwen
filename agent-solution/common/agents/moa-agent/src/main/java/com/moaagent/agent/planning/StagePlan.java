/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import com.moaagent.agent.discovery.CandidateCard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 保存分阶段规划的任务清单、候选绑定、确认和执行状态。
 *
 * @since 0.1.0
 */
public final class StagePlan {
    private Phase phase = Phase.EMPTY;

    private int revision;

    private boolean formal;

    private boolean fast;

    private String request = "";

    private List<CandidateCard> recalled = List.of();

    private String pendingCall;

    private String pendingTool;

    private List<Todo> todos = new ArrayList<>();

    private Map<String, Map<String, Object>> receipts = new LinkedHashMap<>();

    /**
     * 判断整份规划是否已经进入终态。
     *
     * @return 是否满足所述条件
     */
    public boolean terminal() {
        return List.of(Phase.COMPLETED, Phase.REJECTED, Phase.NO_EXECUTABLE, Phase.FAILED, Phase.SUSPENDED, Phase
                .BLOCKED, Phase.CANCELLED).contains(getPhase());
    }

    /**
     * 生成 Checkpointer 使用的完整状态快照，不作为前端或模型展示数据。
     *
     * @return 可序列化的规划状态快照
     */
    Map<String, Object> snapshot() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("phase", getPhase().name());
        state.put("revision", getRevision());
        state.put("formal", getFormal());
        state.put("fast", getFast());
        state.put("request", getRequest());
        state.put("recalled", getRecalled());
        state.put("pendingCall", getPendingCall());
        state.put("pendingTool", getPendingTool());
        state.put("todos", getTodos());
        state.put("receipts", getReceipts());
        return state;
    }

    /**
     * 生成任务列表的对外展示视图，不包含整份规划状态。
     *
     * @return 任务列表展示数据
     */
    List<Map<String, Object>> todoViews() {
        return getTodos().stream().map(todo -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", todo.getId());
            item.put("key", todo.getKey() == null ? todo.getId() : todo.getKey());
            item.put("content", todo.getQuery());
            item.put("status", todo.getStatus().name());
            item.put("risk", todo.getRisk().name());
            item.put("candidates", todo.getCandidates().stream().map(StagePlan::candidateView).toList());
            item.put("execution_strategy", todo.getBinding() == null ? Map.of() : candidateView(todo.getBinding()));
            item.put("result", todo.getResult());
            item.put("depends_on", todo.getDependsOn());
            item.put("when", todo.getWhen());
            item.put("condition_outcome", todo.getConditionOutcome());
            item.put("condition_reason", todo.getConditionReason());
            item.put("condition_decision", todo.getConditionEvaluation() == null ? ""
                    : todo.getConditionEvaluation().decision().name());
            return item;
        }).toList();
    }

    private static Map<String, String> candidateView(CandidateCard candidate) {
        return Map.of("id", candidate.id(), "name", candidate.name());
    }

    /**
     * 生成阶段工具和异常返回使用的状态视图，避免暴露持久化快照结构。
     *
     * @return 当前规划的状态展示数据
     */
    Map<String, Object> statusView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("phase", getPhase().name());
        view.put("revision", getRevision());
        view.put("formal", getFormal());
        view.put("fast", getFast());
        view.put("request", getRequest());
        view.put("pendingCall", getPendingCall());
        view.put("pendingTool", getPendingTool());
        view.put("todos", todoViews());
        return view;
    }

    /**
     * 返回整份规划当前所处阶段。
     *
     * @return 整份规划当前所处阶段
     */
    public Phase getPhase() {
        return phase;
    }

    /**
     * 设置整份规划当前所处阶段。
     *
     * @param value 整份规划当前所处阶段
     */
    public void setPhase(Phase value) {
        phase = value;
    }

    /**
     * 返回当前状态版本。
     *
     * @return 当前状态版本
     */
    public int getRevision() {
        return revision;
    }

    /**
     * 设置当前状态版本。
     *
     * @param value 当前状态版本
     */
    public void setRevision(int value) {
        revision = value;
    }

    /**
     * 返回规划是否已冻结。
     *
     * @return 规划是否已冻结
     */
    public boolean getFormal() {
        return formal;
    }

    /**
     * 设置规划是否已冻结。
     *
     * @param value 规划是否已冻结
     */
    public void setFormal(boolean value) {
        formal = value;
    }

    /**
     * 返回是否采用快路径执行。
     *
     * @return 是否采用快路径执行
     */
    public boolean getFast() {
        return fast;
    }

    /**
     * 设置是否采用快路径执行。
     *
     * @param value 是否采用快路径执行
     */
    public void setFast(boolean value) {
        fast = value;
    }

    /**
     * 返回触发本次规划的原始请求。
     *
     * @return 触发本次规划的原始请求
     */
    public String getRequest() {
        return request;
    }

    /**
     * 设置触发本次规划的原始请求。
     *
     * @param value 触发本次规划的原始请求
     */
    public void setRequest(String value) {
        request = value;
    }

    /**
     * 返回本次请求召回的能力候选。
     *
     * @return 本次请求召回的能力候选
     */
    public List<CandidateCard> getRecalled() {
        return recalled;
    }

    /**
     * 设置本次请求召回的能力候选。
     *
     * @param value 本次请求召回的能力候选
     */
    public void setRecalled(List<CandidateCard> value) {
        recalled = value;
    }

    /**
     * 返回等待回调的工具调用标识。
     *
     * @return 等待回调的工具调用标识
     */
    public String getPendingCall() {
        return pendingCall;
    }

    /**
     * 设置等待回调的工具调用标识。
     *
     * @param value 等待回调的工具调用标识
     */
    public void setPendingCall(String value) {
        pendingCall = value;
    }

    /**
     * 返回等待回调的工具名称。
     *
     * @return 等待回调的工具名称
     */
    public String getPendingTool() {
        return pendingTool;
    }

    /**
     * 设置等待回调的工具名称。
     *
     * @param value 等待回调的工具名称
     */
    public void setPendingTool(String value) {
        pendingTool = value;
    }

    /**
     * 返回有序任务清单。
     *
     * @return 有序任务清单
     */
    public List<Todo> getTodos() {
        return todos;
    }

    /**
     * 设置有序任务清单。
     *
     * @param value 有序任务清单
     */
    public void setTodos(List<Todo> value) {
        todos = value;
    }

    /**
     * 返回已验证的执行回执。
     *
     * @return 已验证的执行回执
     */
    public Map<String, Map<String, Object>> getReceipts() {
        return receipts;
    }

    /**
     * 设置已验证的执行回执。
     *
     * @param value 已验证的执行回执
     */
    public void setReceipts(Map<String, Map<String, Object>> value) {
        receipts = value;
    }

    /**
     * 表示整份任务规划当前所处的阶段。
     *
     * @since 0.1.0
     */
    public enum Phase {
        EMPTY,
        SELECTING,
        BINDING,
        BOUND,
        CONFIRMING,
        READY,
        EXECUTING,
        COMPLETED,
        REJECTED,
        NO_EXECUTABLE,
        FAILED,
        SUSPENDED,
        BLOCKED,
        CANCELLED
    }

    /**
     * 表示单个任务的规划和执行状态。
     *
     * @since 0.1.0
     */
    public enum Status {
        DRAFT,
        BOUND,
        NO_CANDIDATE,
        PENDING,
        RUNNING,
        SUCCEEDED,
        FAILED,
        SUSPENDED,
        SKIPPED,
        BLOCKED,
        CANCELLED
    }

    /**
     * 保存单个任务的内容、绑定、依赖条件及执行结果。
     *
     * @since 0.1.0
     */
    public static final class Todo {
        private String id;

        private String key;

        private String query;

        private CandidateCard.Risk risk;

        private Status status = Status.DRAFT;

        private List<CandidateCard> candidates = List.of();

        private CandidateCard binding;

        private String result = "";

        private Map<String, Object> responseMetadata = Map.of();

        @com.fasterxml.jackson.annotation.JsonIgnore
        private Map<String, Object> completionFacts = Map.of();

        private List<String> dependsOn = List.of();

        private Map<String, Object> when = Map.of();

        private String conditionOutcome = "";

        private String conditionReason = "";

        private com.moaagent.agent.planning.condition.ConditionDecision conditionEvaluation;

        private String conditionInputHash = "";

        @com.fasterxml.jackson.annotation.JsonIgnore
        public Map<String, Object> getCompletionFacts() {
            return completionFacts;
        }

        public void setCompletionFacts(Map<String, Object> value) {
            completionFacts = value == null ? Map.of() : Map.copyOf(value);
        }

        public Map<String, Object> getResponseMetadata() {
            return responseMetadata;
        }

        public void setResponseMetadata(Map<String, Object> value) {
            responseMetadata = com.moaagent.agent.leadout.ServiceLeadOutMetadata.project(value);
        }

        public com.moaagent.agent.planning.condition.ConditionDecision getConditionEvaluation() {
            return conditionEvaluation;
        }

        public void setConditionEvaluation(com.moaagent.agent.planning.condition.ConditionDecision value) {
            conditionEvaluation = value;
        }

        public String getConditionInputHash() {
            return conditionInputHash;
        }

        public void setConditionInputHash(String value) {
            conditionInputHash = value;
        }

        /**
         * 返回任务稳定标识。
         *
         * @return 任务稳定标识
         */
        public String getId() {
            return id;
        }

        /**
         * 设置任务稳定标识。
         *
         * @param value 任务稳定标识
         */
        public void setId(String value) {
            id = value;
        }

        /**
         * 返回条件表达式引用的任务键。
         *
         * @return 条件表达式引用的任务键
         */
        public String getKey() {
            return key;
        }

        /**
         * 设置条件表达式引用的任务键。
         *
         * @param value 条件表达式引用的任务键
         */
        public void setKey(String value) {
            key = value;
        }

        /**
         * 返回当前任务的业务请求。
         *
         * @return 当前任务的业务请求
         */
        public String getQuery() {
            return query;
        }

        /**
         * 设置当前任务的业务请求。
         *
         * @param value 当前任务的业务请求
         */
        public void setQuery(String value) {
            query = value;
        }

        /**
         * 返回已绑定任务的风险等级。
         *
         * @return 已绑定任务的风险等级
         */
        public CandidateCard.Risk getRisk() {
            return risk;
        }

        /**
         * 设置已绑定任务的风险等级。
         *
         * @param value 已绑定任务的风险等级
         */
        public void setRisk(CandidateCard.Risk value) {
            risk = value;
        }

        /**
         * 返回单任务执行状态。
         *
         * @return 单任务执行状态
         */
        public Status getStatus() {
            return status;
        }

        /**
         * 设置单任务执行状态。
         *
         * @param value 单任务执行状态
         */
        public void setStatus(Status value) {
            status = value;
        }

        /**
         * 返回任务可绑定的候选能力。
         *
         * @return 任务可绑定的候选能力
         */
        public List<CandidateCard> getCandidates() {
            return candidates;
        }

        /**
         * 设置任务可绑定的候选能力。
         *
         * @param value 任务可绑定的候选能力
         */
        public void setCandidates(List<CandidateCard> value) {
            candidates = value;
        }

        /**
         * 返回最终选定的执行能力。
         *
         * @return 最终选定的执行能力
         */
        public CandidateCard getBinding() {
            return binding;
        }

        /**
         * 设置最终选定的执行能力。
         *
         * @param value 最终选定的执行能力
         */
        public void setBinding(CandidateCard value) {
            binding = value;
        }

        /**
         * 返回本次执行的原始结果。
         *
         * @return 本次执行的原始结果
         */
        public String getResult() {
            return result;
        }

        /**
         * 设置本次执行的原始结果。
         *
         * @param value 本次执行的原始结果
         */
        public void setResult(String value) {
            result = value;
        }

        /**
         * 返回任务依赖的前置任务键。
         *
         * @return 任务依赖的前置任务键
         */
        public List<String> getDependsOn() {
            return dependsOn;
        }

        /**
         * 设置任务依赖的前置任务键。
         *
         * @param value 任务依赖的前置任务键
         */
        public void setDependsOn(List<String> value) {
            dependsOn = value;
        }

        /**
         * 返回任务执行条件。
         *
         * @return 任务执行条件
         */
        public Map<String, Object> getWhen() {
            return when;
        }

        /**
         * 设置任务执行条件。
         *
         * @param value 任务执行条件
         */
        public void setWhen(Map<String, Object> value) {
            when = value;
        }

        /**
         * 返回执行条件判定结果。
         *
         * @return 执行条件判定结果
         */
        public String getConditionOutcome() {
            return conditionOutcome;
        }

        /**
         * 设置执行条件判定结果。
         *
         * @param value 执行条件判定结果
         */
        public void setConditionOutcome(String value) {
            conditionOutcome = value;
        }

        /**
         * 返回执行条件判定说明。
         *
         * @return 执行条件判定说明
         */
        public String getConditionReason() {
            return conditionReason;
        }

        /**
         * 设置执行条件判定说明。
         *
         * @param value 执行条件判定说明
         */
        public void setConditionReason(String value) {
            conditionReason = value;
        }
    }
}
