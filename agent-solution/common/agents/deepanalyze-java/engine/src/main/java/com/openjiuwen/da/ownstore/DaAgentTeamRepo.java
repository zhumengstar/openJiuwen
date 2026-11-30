/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * agent_teams/agent_team_members 仓储（FEAT-069 §3.7/§4.4）——团队执行
 * 通道的只读装配面（写方为 DA 团队管理界面，agent 账号只读）。
 *
 * @since 0.1.4
 */
public class DaAgentTeamRepo {
    private static final RowMapper<TeamRow> TEAM_ROW_MAPPER = (rs, rowNum) -> new TeamRow(
            rs.getString("id"), rs.getString("name"), rs.getString("description"),
            rs.getString("mode"), rs.getBoolean("is_active"),
            rs.getBoolean("cross_review"), rs.getBoolean("enable_skills"),
            rs.getString("model_config"));

    private static final RowMapper<MemberRow> MEMBER_ROW_MAPPER = (rs, rowNum) -> new MemberRow(
            rs.getString("id"), rs.getString("team_id"), rs.getString("role"),
            rs.getString("system_prompt"), rs.getString("task"), rs.getString("perspective"),
            rs.getString("depends_on"), rs.getString("condition_config"),
            rs.getString("tools"), rs.getInt("sort_order"));

    private final JdbcTemplate jdbc;

    /**
     * 构造仓储。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaAgentTeamRepo(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * 团队与成员聚合。
     *
     * @param team 团队定义
     * @param members 成员（sort_order 序）
     */
    public record TeamWithMembers(TeamRow team, List<MemberRow> members) {
    }

    /**
     * 团队成员行。
     *
     * @param id 成员 id
     * @param teamId 所属团队
     * @param role 角色
     * @param systemPrompt 系统提示（可空）
     * @param task 任务
     * @param perspective 视角（可空）
     * @param dependsOnJson 依赖 JSON（'[]' 缺省）
     * @param conditionConfigJson 条件配置 JSON（可空）
     * @param toolsJson 工具 JSON（'[]' 缺省）
     * @param sortOrder 排序序
     */
    public record MemberRow(String id, String teamId, String role, String systemPrompt,
            String task, String perspective, String dependsOnJson,
            String conditionConfigJson, String toolsJson, int sortOrder) {
    }

    /**
     * 团队定义行。
     *
     * @param id 团队 id
     * @param name 名称（UNIQUE）
     * @param description 描述
     * @param mode 模式（pipeline/graph/council/parallel——TS 004 CHECK 词表）
     * @param active 生效位
     * @param crossReview 交叉评审
     * @param enableSkills 启用技能
     * @param modelConfigJson 模型配置 JSON（可空）
     */
    public record TeamRow(String id, String name, String description, String mode,
            boolean active, boolean crossReview, boolean enableSkills,
            String modelConfigJson) {
    }

    /**
     * 团队定义＋成员（sort_order 序；执行装配的现读面——每次发起时现读
     * 现编译，DA 管理界面变更对后续任务生效）。
     *
     * @param teamId 团队 id
     * @return 团队与成员（团队不存在为空）
     */
    public Optional<TeamWithMembers> findWithMembers(final String teamId) {
        List<TeamRow> teams = jdbc.query(
                "SELECT id, name, description, mode, is_active, cross_review, enable_skills, "
                        + "model_config FROM agent_teams WHERE id = ?",
                TEAM_ROW_MAPPER, teamId);
        if (teams.isEmpty()) {
            return Optional.empty();
        }
        List<MemberRow> members = jdbc.query(
                "SELECT id, team_id, role, system_prompt, task, perspective, depends_on, "
                        + "condition_config, tools, sort_order FROM agent_team_members "
                        + "WHERE team_id = ? ORDER BY sort_order",
                MEMBER_ROW_MAPPER, teamId);
        return Optional.of(new TeamWithMembers(teams.get(0), members));
    }
}
