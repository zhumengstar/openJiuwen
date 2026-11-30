/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.ownstore.DaAgentTeamRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;
import com.openjiuwen.da.record.DaExecutionRecordWriter;
import com.openjiuwen.da.record.DaRecordCounters;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DaTeamExecutionService 单测（L2 §7.4）：teamId 不存在/停用判定
 * （execute 抛 IllegalStateException；controller 面的 404 经 teamExists
 * 预检承载，503 gating 由 DaCompatControllerReadRemovalTest 承载）、
 * teamExists、roleLabelsOf、isTeamTask。<b>未测面如实声明</b>：直通
 * 执行/事件合成/记录落库（需 DaWorkflowRunner 的 memberFactory 桩——
 * WorkflowRunToolTest 先例，登记测试债务）；本类不虚报覆盖。
 *
 * @since 0.1.4
 */
public class DaTeamExecutionServiceTest {
    private static final DaAgentTeamRepo.TeamRow ACTIVE = new DaAgentTeamRepo.TeamRow(
            "team-1", "调研组", null, "graph", true, false, false, null);

    private static final List<DaAgentTeamRepo.MemberRow> MEMBERS = List.of(
            new DaAgentTeamRepo.MemberRow("m-1", "team-1", "检索员", null, "检索",
                    null, "[]", null, "[]", 0),
            new DaAgentTeamRepo.MemberRow("m-2", "team-1", null, null, "撰写",
                    null, "[]", null, "[]", 1));

    private CapturingWriter writer;

    /**
     * 关停桩 writer 后台线程。
     */
    @AfterEach
    void shutDownWriter() {
        if (writer != null) {
            writer.shutdown(500L);
        }
    }

    /**
     * 团队不存在/停用：execute 抛 IllegalStateException（controller 转 404）、
     * teamExists 为 false。
     */
    @Test
    void absentOrInactiveTeam_rejected() {
        StubTeamRepo repo = new StubTeamRepo(Map.of(
                "team-1", new DaAgentTeamRepo.TeamWithMembers(ACTIVE, MEMBERS),
                "team-off", new DaAgentTeamRepo.TeamWithMembers(
                        new DaAgentTeamRepo.TeamRow("team-off", "停用", null, "graph",
                                false, false, false, null), List.of())));
        DaTeamExecutionService service = newService(repo);
        assertThat(service.teamExists("team-1")).isTrue();
        assertThat(service.teamExists("team-off")).isFalse();
        assertThat(service.teamExists("absent")).isFalse();
        assertThatThrownBy(() -> service.execute("absent", "q", "s", "t", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("team not found");
        assertThatThrownBy(() -> service.execute("team-off", "q", "s", "t", null))
                .isInstanceOf(IllegalStateException.class);
    }

    /**
     * roleLabelsOf：role 优先、缺 role 回落 memberId（展示身份位）。
     */
    @Test
    void roleLabels_preferRoleFallbackMemberId() {
        DaTeamExecutionService service = newService(new StubTeamRepo(Map.of(
                "team-1", new DaAgentTeamRepo.TeamWithMembers(ACTIVE, MEMBERS))));
        Map<String, String> labels = service.roleLabelsOf("team-1");
        assertThat(labels).containsEntry("m-1", "检索员").containsEntry("m-2", "m-2");
        assertThat(service.roleLabelsOf("absent")).isEmpty();
    }

    /**
     * isTeamTask：携带非空 teamId 为团队任务。
     */
    @Test
    void isTeamTask_blankAware() {
        DaTeamExecutionService service = newService(new StubTeamRepo(Map.of()));
        assertThat(service.isTeamTask("team-1")).isTrue();
        assertThat(service.isTeamTask(null)).isFalse();
        assertThat(service.isTeamTask("  ")).isFalse();
    }

    private DaTeamExecutionService newService(final StubTeamRepo repo) {
        writer = new CapturingWriter();
        return new DaTeamExecutionService(repo, new DaTeamBlueprintCompiler(),
                null, writer, new NoopWorkflowRepo());
    }

    /**
     * 团队仓储桩（内存表）。
     */
    private static final class StubTeamRepo extends DaAgentTeamRepo {
        private final Map<String, DaAgentTeamRepo.TeamWithMembers> table;

        private StubTeamRepo(final Map<String, DaAgentTeamRepo.TeamWithMembers> table) {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
            this.table = table;
        }

        @Override
        public Optional<TeamWithMembers> findWithMembers(final String teamId) {
            return Optional.ofNullable(table.get(teamId));
        }
    }

    /**
     * 空转 workflows 仓储。
     */
    private static final class NoopWorkflowRepo extends DaWorkflowRepo {
        private NoopWorkflowRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }
    }

    /**
     * 采集桩 writer（免启真实消费循环）。
     */
    private static final class CapturingWriter extends DaExecutionRecordWriter {
        private final List<String> enqueues = new CopyOnWriteArrayList<>();

        private CapturingWriter() {
            super(new NoopLogRepo(), new DaRecordCounters(),
                    new DaExecutionRecordWriter.Limits(100, 10, 1, 50));
        }

        @Override
        public void enqueueNonDroppable(final NonDroppableOp op, final String tenantId,
                final String workflowId) {
            enqueues.add(tenantId + "/" + workflowId);
        }
    }

    /**
     * 空转日志仓储。
     */
    private static final class NoopLogRepo extends com.openjiuwen.da.ownstore.DaWorkflowLogRepo {
        private NoopLogRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }
    }
}
