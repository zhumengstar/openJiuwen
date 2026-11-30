/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.team;

import com.openjiuwen.da.ownstore.DaAgentTeamRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;
import com.openjiuwen.da.record.DaExecutionRecordWriter;
import com.openjiuwen.da.workflow.DaWorkflowRunner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 团队执行服务（FEAT-069 §3.7/§4.7）——teamId → agent_teams 现读 →
 * 蓝图编译 → 既有 DaWorkflowRunner 同步执行；记录经 DaExecutionRecordWriter
 * 直驱（团队任务不经单 Agent 记录装饰链——分流点在装饰链建立之前）。
 *
 * <p>边界：一期仅 compat 路径；不存在 404 语义由调用方（executor 分流）
 * 承载。成员事件补推/取消语义等一期声明限制见 L2 §3.7。</p>
 *
 * @since 0.1.4
 */
public class DaTeamExecutionService {
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static final Logger LOGGER = LoggerFactory.getLogger(DaTeamExecutionService.class);

    private final DaAgentTeamRepo teamRepo;

    private final DaTeamBlueprintCompiler compiler;

    private final DaWorkflowRunner runner;

    private final DaExecutionRecordWriter recordWriter;

    private final DaWorkflowRepo workflowRepo;

    /**
     * 构造团队执行服务。
     *
     * @param teamRepo 团队仓储（只读）
     * @param compiler 蓝图编译器
     * @param runner 既有工作流执行器（签名不变，同步执行）
     * @param recordWriter 记录写者（免丢弃通道直驱）
     * @param workflowRepo workflows 仓储
     */
    public DaTeamExecutionService(final DaAgentTeamRepo teamRepo,
            final DaTeamBlueprintCompiler compiler, final DaWorkflowRunner runner,
            final DaExecutionRecordWriter recordWriter, final DaWorkflowRepo workflowRepo) {
        this.teamRepo = teamRepo;
        this.compiler = compiler;
        this.runner = runner;
        this.recordWriter = recordWriter;
        this.workflowRepo = workflowRepo;
    }

    /**
     * 执行产出 JSON 化（record 无自定义 toString——CAST AS jsonb 需合法 JSON）。
     *
     * @param outcome 执行产出
     * @return JSON 文本
     */
    public static String outcomeJson(final com.openjiuwen.da.workflow.DaWorkflowRunOutcome outcome) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("workflowId", outcome.workflowId() == null ? "" : outcome.workflowId());
        payload.put("durationMs", outcome.durationMs());
        if (outcome.result() != null) {
            payload.put("finalOutput", outcome.result().finalOutputText().orElse(""));
            java.util.List<Map<String, Object>> steps = new java.util.ArrayList<>();
            for (com.openjiuwen.agents.orchestration.StepOutcome step
                    : outcome.result().stepOutcomes()) {
                steps.add(Map.of("member", step.memberId() == null ? "" : step.memberId(),
                        "stepId", step.stepId() == null ? "" : step.stepId(),
                        "skipped", step.skipped(),
                        "output", step.outputText().orElse("")));
            }
            payload.put("steps", steps);
        }
        try {
            return MAPPER.writeValueAsString(
                    com.openjiuwen.da.record.DaChunkEventMapper.sanitizeTree(payload));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return "{}";
        }
    }

    private void enqueue(final DaExecutionRecordWriter.NonDroppableOp op,
            final String tenantId, final String workflowRowId) {
        if (recordWriter != null) {
            recordWriter.enqueueNonDroppable(op, tenantId, workflowRowId);
        }
    }

    private static java.util.Map<String, String> roleLabels(
            java.util.List<DaAgentTeamRepo.MemberRow> members) {
        java.util.Map<String, String> labels = new java.util.LinkedHashMap<>();
        for (DaAgentTeamRepo.MemberRow member : members) {
            labels.put(member.id(), member.role() == null ? member.id() : member.role());
        }
        return labels;
    }

    /**
     * 成员级事件行补记（role 入 DaWorkflowLogRow.role 列——TS 013 的展示
     * 身份位；agent_id 保持 memberId）。
     *
     * @param workflowRowId workflow 行 id
     * @param tenantId 租户 id
     * @param roleLabels memberId→role 映射
     * @param outcome 执行产出
     */
    private void recordMemberLogs(final String workflowRowId, final String tenantId,
            java.util.Map<String, String> roleLabels,
            com.openjiuwen.da.workflow.DaWorkflowRunOutcome outcome) {
        if (outcome == null || outcome.result() == null) {
            return;
        }
        int turn = 0;
        for (com.openjiuwen.agents.orchestration.StepOutcome step : outcome.result().stepOutcomes()) {
            String content;
            try {
                content = MAPPER.writeValueAsString(
                        com.openjiuwen.da.record.DaChunkEventMapper.sanitizeTree(Map.of(
                        "member", step.memberId() == null ? "" : step.memberId(),
                        "skipped", step.skipped(),
                        "output", step.outputText().orElse(""))));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                content = "{}";
            }
            final Integer turnIdx = Integer.valueOf(turn++);
            String memberId = step.memberId() == null ? "member" : step.memberId();
            String role = roleLabels.getOrDefault(memberId, null);
            if (recordWriter != null) {
                recordWriter.enqueueLog(new com.openjiuwen.da.ownstore.DaWorkflowLogRow(
                        java.util.UUID.randomUUID().toString(), workflowRowId,
                        memberId, role, turnIdx,
                        "member_outcome", null,
                        com.openjiuwen.da.record.DaChunkEventMapper.sanitize(content).orElse(null),
                        null, null, null, null), tenantId);
            }
        }
    }

    /**
     * 成员级产出摘要（roleLabel 供 memberId→role 映射——展示面用人类可读
     * 身份；缺席回落 memberId）。
     *
     * @param outcome 执行产出
     * @param roleLabels memberId→role 映射
     * @return 每成员一行摘要
     */
    public java.util.List<String> memberSummaries(
            com.openjiuwen.da.workflow.DaWorkflowRunOutcome outcome,
            java.util.Map<String, String> roleLabels) {
        java.util.List<String> summaries = new java.util.ArrayList<>();
        if (outcome != null && outcome.result() != null) {
            for (com.openjiuwen.agents.orchestration.StepOutcome step
                    : outcome.result().stepOutcomes()) {
                String id = step.memberId() == null ? "member" : step.memberId();
                String label = roleLabels.getOrDefault(id, id);
                summaries.add(label + (step.skipped() ? " (skipped): " : ": ")
                        + step.outputText().orElse(""));
            }
        }
        if (summaries.isEmpty()) {
            summaries.add("team task completed");
        }
        return summaries;
    }

    /**
     * 团队成员 id→role 映射（executor SSE 合成消费面）。
     *
     * @param teamId 团队标识
     * @return 映射（团队不存在为空）
     */
    public java.util.Map<String, String> roleLabelsOf(final String teamId) {
        return teamRepo.findWithMembers(teamId)
                .map(found -> roleLabels(found.members()))
                .orElse(java.util.Map.of());
    }

    /**
     * 团队存在性（controller 404 判定用——轻量只读查询）。
     *
     * @param teamId 团队标识
     * @return 存在且 active 为 true
     */
    public boolean teamExists(final String teamId) {
        return teamRepo.findWithMembers(teamId)
                .filter(found -> found.team().active()).isPresent();
    }

    /**
     * 团队任务判定。
     *
     * @param teamId 载荷团队标识（可空）
     * @return 携带 teamId 为团队任务
     */
    public boolean isTeamTask(final String teamId) {
        return teamId != null && !teamId.isBlank();
    }

    /**
     * 执行团队任务：现读定义→编译→同步执行→终态记录。
     *
     * @param teamId 团队标识
     * @param input 任务输入
     * @param sessionId 会话 id
     * @param tenantId 租户落键
     * @param a2aTaskId A2A taskId（可空）
     * @return 执行产出（团队不存在时抛 IllegalStateException——调用方转 404）
     */
    public com.openjiuwen.da.workflow.DaWorkflowRunOutcome execute(final String teamId,
            final String input, final String sessionId, final String tenantId,
            final String a2aTaskId) {
        Optional<DaAgentTeamRepo.TeamWithMembers> found = teamRepo.findWithMembers(teamId);
        if (found.isEmpty() || !found.get().team().active()) {
            throw new IllegalStateException("team not found: " + teamId);
        }
        DaAgentTeamRepo.TeamWithMembers teamWithMembers = found.get();
        String blueprintYaml = compiler.compileToYaml(teamWithMembers);
        String workflowRowId = UUID.randomUUID().toString();
        enqueue(() -> workflowRepo.insertStarted(
                new com.openjiuwen.da.ownstore.DaWorkflowStart(workflowRowId,
                        sessionId, a2aTaskId, teamWithMembers.team().name(),
                        teamWithMembers.team().mode(), input, teamWithMembers.members().size())),
                tenantId, workflowRowId);
        long startedAt = System.currentTimeMillis();
        // 执行体经 FutureTask 桥（RuntimeException/Error 统一封装
        // ExecutionException——捕获面不落基类），终态收敛后按原分型再抛
        java.util.concurrent.FutureTask<com.openjiuwen.da.workflow.DaWorkflowRunOutcome> round =
                new java.util.concurrent.FutureTask<>(() -> {
                    com.openjiuwen.da.workflow.DaWorkflowRunOutcome outcome =
                            runner.run(blueprintYaml, input);
                    java.util.Map<String, String> roleLabels = roleLabels(teamWithMembers.members());
                    recordMemberLogs(workflowRowId, tenantId, roleLabels, outcome);
                    enqueue(() -> workflowRepo.updateTerminal(workflowRowId,
                            "completed", outcomeJson(outcome), null), tenantId, workflowRowId);
                    return outcome;
                });
        round.run();
        try {
            return round.get();
        } catch (java.util.concurrent.ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Error err) {
                // Error 也收敛终态（不依赖重启僵尸收割错标）——计数后重抛
                enqueue(() -> workflowRepo.updateTerminal(workflowRowId,
                        "failed", null, "error: " + err.getClass().getSimpleName()),
                        tenantId, workflowRowId);
                throw err;
            }
            enqueue(() -> workflowRepo.updateTerminal(workflowRowId,
                    "failed", null, com.openjiuwen.da.record.DaChunkEventMapper.sanitize(
                            cause.getMessage()).orElse(null)),
                    tenantId, workflowRowId);
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("team task crashed", cause);
        } catch (InterruptedException ex) {
            throw new IllegalStateException("team task interrupted", ex);
        } finally {
            LOGGER.info("team task executed: team={} durationMs={}", teamId,
                    System.currentTimeMillis() - startedAt);
        }
    }
}
