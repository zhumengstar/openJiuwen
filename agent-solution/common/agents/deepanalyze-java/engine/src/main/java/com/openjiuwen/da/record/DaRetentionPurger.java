/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;

import javax.sql.DataSource;

/**
 * 保留期自洁器（FEAT-069 §3.8）——workflows 终态行（连同 logs）、reports
 * （连同 references 经 FK CASCADE）、session_memory 超保留期删除；
 * agent_todos 以「所属会话已无执行记录」为判据，仅在记录写机制在场
 * （record.enabled=true）时生效（写机制缺席时 workflows 恒无行，判据
 * 恒真会误删活动会话待办）。
 *
 * <p>调度节拍由装配面（fixedDelay）承载；每轮删除量记 INFO。</p>
 *
 * @since 0.1.4
 */
public class DaRetentionPurger {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaRetentionPurger.class);

    private final DaWorkflowRepo workflowRepo;

    private final DaReportRepo reportRepo;

    private final DaSessionMemoryRepo sessionMemoryRepo;

    private final DataSource dataSource;

    private final int retentionDays;

    private final boolean recordEnabled;

    /**
     * 构造自洁器。
     *
     * @param workflowRepo workflows 仓储
     * @param reportRepo reports 仓储
     * @param sessionMemoryRepo session_memory 仓储
     * @param dataSource 数据源
     * @param retentionDays 保留期天数（小于等于 0 关闭）
     * @param recordEnabled 记录写机制在场（agent_todos 自洁门控）
     */
    public DaRetentionPurger(final DaWorkflowRepo workflowRepo, final DaReportRepo reportRepo,
            final DaSessionMemoryRepo sessionMemoryRepo,
            final DataSource dataSource, final int retentionDays, final boolean recordEnabled) {
        this.workflowRepo = workflowRepo;
        this.reportRepo = reportRepo;
        this.sessionMemoryRepo = sessionMemoryRepo;
        this.dataSource = dataSource;
        this.retentionDays = retentionDays;
        this.recordEnabled = recordEnabled;
    }

    /**
     * 执行一轮自洁（幂等；retentionDays 小于等于 0 时不动作）。
     */
    public void purge() {
        if (retentionDays <= 0) {
            return;
        }
        Instant cutoff = Instant.now().minus(java.time.Duration.ofDays(retentionDays));
        int workflows = workflowRepo.deleteTerminalOlderThan(cutoff);
        int reports = reportRepo.deleteOlderThan(cutoff);
        int memories = sessionMemoryRepo.deleteOlderThan(cutoff);
        int todos = recordEnabled ? purgeOrphanTodos() : 0;
        LOGGER.info("retention purge: workflows={} reports={} sessionMemory={} agentTodos={}",
                workflows, reports, memories, todos);
    }

    private int purgeOrphanTodos() {
        // 以完整 sessionId 加固定 :todo 后缀匹配，不按冒号反解租户；RIGHT 比较
        // 避免 sessionId 中的 LIKE 通配符扩大匹配，且不允许前后出现额外字符
        org.springframework.jdbc.core.JdbcTemplate jdbc =
                new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        return jdbc.update("DELETE FROM agent_todos WHERE NOT EXISTS ("
                + "SELECT 1 FROM workflows WHERE agent_todos.k = workflows.session_id || ':todo' "
                + "OR (CHAR_LENGTH(agent_todos.k) >= CHAR_LENGTH(workflows.session_id) + 6 "
                + "AND RIGHT(agent_todos.k, CHAR_LENGTH(workflows.session_id) + 6) "
                + "= ':' || workflows.session_id || ':todo'))");
    }
}