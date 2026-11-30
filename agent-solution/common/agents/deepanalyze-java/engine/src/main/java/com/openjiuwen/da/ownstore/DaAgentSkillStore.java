/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import javax.sql.DataSource;

/**
 * agent_skills 仓储（FEAT-069 §3.5/§4.4）——双写方表的 agent 侧读写面：
 * 对账查询（全量 active/增量）、生效行解析（skill_run 口径）与 Hub 运行期
 * 安装直写。
 *
 * <p>生效面选择规则与 DA 执行期解析一致（tool-setup.ts:2206 实证）：
 * 同 name 多行时仅取 active 行，按 source 优先级 builtin &gt; hub &gt;
 * plugin &gt; manual，同 source 内 created_at 降序取首行。唯一键为
 * (name, source)（TS 020 迁移）。</p>
 *
 * @since 0.1.4
 */
public class DaAgentSkillStore {
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger(DaAgentSkillStore.class);

    /** source 优先级序（skill_run 口径；SQL CASE 的承载）。 */
    private static final String SOURCE_PRIORITY_CASE =
            "CASE source WHEN 'builtin' THEN 0 WHEN 'hub' THEN 1 WHEN 'plugin' THEN 2 ELSE 3 END";

    private static final RowMapper<SkillRow> SKILL_ROW_MAPPER = (rs, rowNum) -> new SkillRow(
            rs.getString("id"), rs.getString("name"), rs.getString("source"),
            rs.getString("description"), rs.getString("prompt"),
            textArray(rs, "tools"), rs.getString("model_role"),
            rs.getBoolean("is_active"), rs.getString("tenant_id"),
            rs.getString("package_dir"),
            getNullableInt(rs, "package_file_count").isPresent()
                    ? Integer.valueOf(getNullableInt(rs, "package_file_count").getAsInt()) : null,
            textArray(rs, "triggers"),
            rs.getTimestamp("updated_at").toInstant());

    private final JdbcTemplate jdbc;

    /**
     * 构造仓储。
     *
     * @param dataSource agent 账号读写数据源
     */
    public DaAgentSkillStore(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * agent_skills 行（对账与物化的载体）。
     *
     * @param id 行 id
     * @param name 技能名
     * @param source 来源（builtin/hub/plugin/manual）
     * @param description 描述
     * @param prompt 提示词
     * @param tools 工具清单
     * @param modelRole 模型角色
     * @param active 生效位
     * @param tenantId 租户
     * @param packageDir 包目录（可空）
     * @param packageFileCount 包文件数（可空）
     * @param triggers 触发词（可空数组）
     * @param updatedAt 更新时刻
     */
    public record SkillRow(String id, String name, String source, String description,
            String prompt, String[] tools, String modelRole, boolean active,
            String tenantId, String packageDir, Integer packageFileCount,
            String[] triggers, Instant updatedAt) {
    }

    /**
     * 全量 active 行（对账作业启动全量面）。
     *
     * @return 按 name 序的 active 行
     */
    public List<SkillRow> findAllActive() {
        return jdbc.query("SELECT id, name, source, description, prompt, tools, model_role, "
                + "is_active, tenant_id, package_dir, package_file_count, triggers, updated_at "
                + "FROM agent_skills WHERE is_active = true ORDER BY name", SKILL_ROW_MAPPER);
    }

    /**
     * 全量行名（含停用行），供随包资产保留数据库生命周期语义。
     *
     * @return 数据库已有技能名集合
     */
    public java.util.Set<String> findAllNames() {
        return new java.util.LinkedHashSet<>(jdbc.query(
                "SELECT DISTINCT name FROM agent_skills ORDER BY name",
                (rs, rowNum) -> rs.getString("name")));
    }

    /**
     * 指定时刻后更新过的行名集合（对账增量面——**含停用行**：高优行
     * deactivate 时其名必须进集合，逐名重解析生效行才能追上切换；变更
     * 名集只决定「重看哪些名」，物化内容仍由 findEffectiveByName 的生效
     * 口径决定）。
     *
     * @param mark 增量水位（调用方应含安全重叠窗——重处理幂等无害）
     * @return 变更名集合（去重）
     */
    public java.util.Set<String> findNamesUpdatedSince(final java.time.Instant mark) {
        return new java.util.LinkedHashSet<>(jdbc.query(
                "SELECT DISTINCT name FROM agent_skills WHERE updated_at >= ?",
                (rs, rowNum) -> rs.getString("name"),
                java.sql.Timestamp.from(mark)));
    }

    /**
     * 生效行解析（skill_run 口径：active → source 优先级 → created_at 降序
     * 首行）。
     *
     * @param name 技能名
     * @return 生效行（无匹配为空）
     */
    public Optional<SkillRow> findEffectiveByName(final String name) {
        return jdbc.query("SELECT id, name, source, description, prompt, tools, model_role, "
                        + "is_active, tenant_id, package_dir, package_file_count, triggers, "
                        + "updated_at FROM agent_skills WHERE name = ? AND is_active = true "
                        + "ORDER BY " + SOURCE_PRIORITY_CASE + ", created_at DESC LIMIT 1",
                SKILL_ROW_MAPPER, name).stream().findFirst();
    }

    /**
     * Hub 运行期安装直写（source='hub'；(name, source) 冲突后写覆盖）。
     *
     * @param name 技能名
     * @param description 描述
     * @param prompt 提示词
     * @param tenantId 租户落键
     */
    public void upsertOnHubInstall(final String name, final String description,
            final String prompt, final String tenantId) {
        jdbc.update("INSERT INTO agent_skills (id, name, source, description, prompt, "
                        + "tenant_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, 'hub', ?, ?, ?, true, now(), now()) "
                        + "ON CONFLICT (name, source) DO UPDATE SET description = "
                        + "COALESCE(NULLIF(EXCLUDED.description, ''), agent_skills.description), "
                        + "prompt = COALESCE(NULLIF(EXCLUDED.prompt, ''), agent_skills.prompt), "
                        + "is_active = true, updated_at = now()",
                UUID.randomUUID().toString(), name, description, prompt, tenantId);
    }

    /**
     * 技能调用遥测 upsert（skill_usage 按列分写——仅 use_count+1 与
     * last_used_at；生命周期列归 agentevolving 不触碰）。skill_id 经
     * 生效行口径解析（FK 需 agent_skills 行在场）；解析不到时静默跳过
     * （DEBUG——不虚构遥测行）。
     *
     * @param name 技能名
     */
    public void bumpUsageIfResolved(final String name) {
        findEffectiveByName(name).ifPresentOrElse(row -> jdbc.update(
                "INSERT INTO skill_usage (skill_id, use_count, last_used_at) "
                        + "VALUES (?, 1, now()) ON CONFLICT (skill_id) DO UPDATE SET "
                        + "use_count = skill_usage.use_count + 1, last_used_at = now()",
                row.id()), () -> LOGGER.debug("skill_usage skipped -- no effective row: {}", name));
    }

    /**
     * 删除 (name,'hub') 行（本地 skill_delete 联动——防对账复活）。
     *
     * @param name 技能名
     */
    public void deleteHubRow(final String name) {
        jdbc.update("DELETE FROM agent_skills WHERE name = ? AND source = 'hub'", name);
    }

    private static String[] textArray(final ResultSet rs, final String column) throws SQLException {
        Array array = rs.getArray(column);
        if (array == null) {
            return new String[0];
        }
        try {
            Object raw = array.getArray();
            if (raw instanceof String[] values) {
                return values;
            }
            return new String[0];
        } finally {
            array.free();
        }
    }

    private static OptionalInt getNullableInt(final ResultSet rs, final String column)
            throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? OptionalInt.empty() : OptionalInt.of(value);
    }
}
