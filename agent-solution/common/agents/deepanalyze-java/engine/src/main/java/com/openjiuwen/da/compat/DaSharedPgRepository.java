/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import javax.sql.DataSource;

/**
 * 共享 PG 数据面 Repo（只读）：JDBC 直连 DA 侧共享 PostgreSQL。
 *
 * <p>表清单与 SQL 跟 DA 侧等价、各自维护（schema 变更以 DA 侧通报为契约）。
 * 生产读面＝session_memory（按 sessionId 读会话记忆）＋agent_skills
 * （技能列表/详情，/skills 端点）＋连通性探测；providers 行读与 sessions
 * 存在性校验的生产读方已随 FEAT-069 退役（providers→宿主配置面、会话＝
 * 载荷即信任），方法保留为测试消费面。铁律：本 Repo 不出现任何
 * INSERT/UPDATE/DELETE——写面（FEAT-069 迁移）归 ownstore 各 Repo＋记录
 * 写者，防双写。</p>
 *
 * @since 0.1.1
 */
public class DaSharedPgRepository {
    /** settings 表 providers 行键。 */
    public static final String KEY_PROVIDERS = "providers";

    /** DA 缺省租户（X-Da-Tenant-Id 缺失时口径，034-044 同步通知 §1.4）。 */
    public static final String DEFAULT_TENANT = "default-user";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaSharedPgRepository.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;

    private final TransactionTemplate tenantTx;

    /**
     * 构造 Repo。
     *
     * @param dataSource 共享 PG 数据源
     * @param queryTimeoutMs 单查询超时（毫秒）
     */
    public DaSharedPgRepository(DataSource dataSource, int queryTimeoutMs) {
        this.jdbc = new JdbcTemplate(dataSource);
        // <=0 与连接级 GUC 同语义＝不限时（GUC 仅 >0 时注入，见数据源装配）
        if (queryTimeoutMs > 0) {
            this.jdbc.setQueryTimeout((int) ((queryTimeoutMs + 999L) / 1000L));
        }
        this.tenantTx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.tenantTx.setReadOnly(true);
    }

    /**
     * 在租户上下文内执行只读操作（DA 034-044 同步通知 §1：039/042 迁移后
     * sessions/agent_skills 等表启用 FORCE RLS，经 app.current_org GUC 隔离；
     * 事务内 SET LOCAL 收窄到请求租户，提交即还原，不污染池化连接；
     * tenantId 空白按 DA 口径取 default-user）。
     *
     * <p>保留值防御（PR !690 评审）：`*` 为系统通配符（RLS 策略的 fail-open 分支），
     * 请求级自报 `*` 即绕过租户隔离——显式拒绝，不降级为 default-user（拒绝比静默改写清晰）。</p>
     *
     * @param tenantId 租户 id（X-Da-Tenant-Id，可空；`*` 被拒绝）
     * @param work 读操作（接收本 Repo，调用其只读方法）
     * @param <T> 返回类型
     * @return 读操作结果
     */
    public <T> T inTenant(String tenantId, Function<DaSharedPgRepository, T> work) {
        if ("*".equals(tenantId == null ? "" : tenantId.trim())) {
            throw new DaCompatValidationException("tenant id '*' is reserved");
        }
        String tenant = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : tenantId;
        return tenantTx.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.current_org', ?, true)", String.class, tenant);
            return work.apply(this);
        });
    }

    /**
     * 读会话记忆（session_memory.content；无行返回空）。
     *
     * @param sessionId 会话 id
     * @return 记忆文本
     */
    public Optional<String> loadSessionMemory(String sessionId) {
        List<String> rows = jdbc.query("SELECT content FROM session_memory WHERE session_id = ?",
                (row, rowNum) -> row.getString("content"), sessionId);
        return rows.stream().findFirst();
    }

    /**
     * 会话存在性校验（DA /run 与 /run-stream 同源：不存在即 404 Session not found）。
     *
     * @param sessionId 会话 id
     * @return 存在返回 true
     */
    public boolean sessionExists(String sessionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sessions WHERE id = ?", Integer.class, sessionId);
        return count != null && count > 0;
    }

    /**
     * 读 settings KV 行并解析 JSON 值。
     *
     * @param key 行键
     * @return 解析后的 JSON 对象（无行或解析失败为空）
     */
    public Optional<Map<String, Object>> readSettingsValue(String key) {
        List<String> rows = jdbc.query("SELECT value FROM settings WHERE key = ?",
                (row, rowNum) -> row.getString("value"), key);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return parseObject(rows.get(0));
    }

    /**
     * 读停用插件名（enabled 为 false 或未设置均视为停用）。
     *
     * @return 停用插件名集合
     */
    public Set<String> listDisabledPluginNames() {
        return Set.copyOf(jdbc.query("SELECT name FROM plugins WHERE enabled IS NOT TRUE",
                (row, rowNum) -> row.getString("name")));
    }

    /**
     * 读 provider 列表（settings 表 providers 行的 providers 数组）。
     *
     * @return provider 配置列表
     */
    public List<DaProviderConfig> listProviders() {
        Optional<Map<String, Object>> settings = readSettingsValue(KEY_PROVIDERS);
        if (settings.isEmpty() || !(settings.get().get("providers") instanceof List<?> providers)) {
            return List.of();
        }
        List<DaProviderConfig> configs = new ArrayList<>();
        for (Object item : providers) {
            if (item instanceof Map<?, ?> map) {
                configs.add(new DaProviderConfig(textOf(map.get("id")), textOf(map.get("name")),
                        textOf(map.get("type")), textOf(map.get("endpoint")), textOf(map.get("apiKey")),
                        textOf(map.get("model"))));
            }
        }
        return configs;
    }

    /**
     * 读技能列表（agent_skills 全表，按创建时刻升序）。
     *
     * @return 技能列表
     */
    public List<DaAgentSkill> listAgentSkills() {
        return jdbc.query("SELECT id, name, description, prompt, tools, model_role, is_active,"
                + " package_dir, package_file_count FROM agent_skills ORDER BY created_at",
                (row, rowNum) -> new DaAgentSkill(row.getString("id"),
                row.getString("name"), row.getString("description"), row.getString("prompt"),
                readTextArray(row.getArray("tools")), row.getString("model_role"), row.getBoolean("is_active"),
                row.getString("package_dir"), row.getObject("package_file_count", Integer.class)));
    }

    /**
     * 读技能详情。
     *
     * @param id 技能 id
     * @return 技能（不存在为空）
     */
    public Optional<DaAgentSkill> getAgentSkill(String id) {
        List<DaAgentSkill> rows = jdbc.query(
                "SELECT id, name, description, prompt, tools, model_role, is_active,"
                        + " package_dir, package_file_count FROM agent_skills WHERE id = ?",
                (row, rowNum) -> new DaAgentSkill(row.getString("id"), row.getString("name"),
                        row.getString("description"), row.getString("prompt"), readTextArray(row.getArray("tools")),
                        row.getString("model_role"), row.getBoolean("is_active"), row.getString("package_dir"),
                        row.getObject("package_file_count", Integer.class)),
                id);
        return rows.stream().findFirst();
    }

    /**
     * 连通性探测（/ready 组件检查用）。
     *
     * @return 可连接返回 true
     */
    public boolean ping() {
        try {
            Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1;
        } catch (DataAccessException failure) {
            LOGGER.warn("shared PG ping failed: {}", failure.getMessage());
            return false;
        }
    }

    private static List<String> readTextArray(Array array) {
        if (array == null) {
            return List.of();
        }
        try {
            // JDBC Array.getArray 返回 Object（实际为数组）；经反射读取避免声明数组变量
            Object elements = array.getArray();
            int length = java.lang.reflect.Array.getLength(elements);
            List<String> texts = new ArrayList<>();
            for (int index = 0; index < length; index++) {
                texts.add(String.valueOf(java.lang.reflect.Array.get(elements, index)));
            }
            return texts;
        } catch (SQLException failure) {
            LOGGER.warn("agent_skills tools array read failed: {}", failure.getMessage());
            return List.of();
        }
    }

    private static Optional<Map<String, Object>> parseObject(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            Object parsed = MAPPER.readValue(json, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, value) -> copy.put(String.valueOf(key), value));
                return Optional.of(copy);
            }
            return Optional.empty();
        } catch (JsonProcessingException failure) {
            LOGGER.warn("settings value parse failed: {}", failure.getMessage());
            return Optional.empty();
        }
    }

    private static String textOf(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
