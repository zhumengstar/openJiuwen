/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * DaSharedPgRepository 单测：H2 PostgreSQL 兼容模式承载等价 schema，
 * 覆盖 session_memory/settings/agent_skills 读面与会话存在性校验。
 *
 * @since 0.1.1
 */
public class DaSharedPgRepositoryTest {
    private DriverManagerDataSource dataSource;

    private DaSharedPgRepository repository;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        // NON_KEYWORDS：H2 把 KEY/VALUE 当保留字，PostgreSQL 不保留（DA 建表即裸 key/value 列）
        dataSource.setUrl("jdbc:h2:mem:dapg;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE"
                + ";NON_KEYWORDS=KEY,VALUE");
        JdbcTemplate ddl = new JdbcTemplate(dataSource);
        ddl.execute("DROP ALL OBJECTS");
        ddl.execute("CREATE TABLE sessions (id TEXT PRIMARY KEY)");
        ddl.execute("CREATE TABLE session_memory (id TEXT PRIMARY KEY, session_id TEXT UNIQUE, content TEXT)");
        ddl.execute("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT)");
        ddl.execute("CREATE TABLE plugins (name TEXT PRIMARY KEY, enabled BOOLEAN)");
        ddl.execute("CREATE TABLE agent_skills (id TEXT PRIMARY KEY, name TEXT UNIQUE, description TEXT,"
                + " prompt TEXT, tools TEXT ARRAY, model_role TEXT, is_active BOOLEAN,"
                + " package_dir TEXT, package_file_count INTEGER, created_at TIMESTAMP)");
        // H2 2.x 原生支持 set_config/current_setting（PG 兼容函数），inTenant 路径可直接执行
        ddl.update("INSERT INTO sessions (id) VALUES ('sess-1')");
        ddl.update("INSERT INTO session_memory (id, session_id, content) VALUES ('m1', 'sess-1', '偏好中文回复')");
        ddl.update("INSERT INTO settings (key, value) VALUES ('agent_settings',"
                + " '{\"contextWindow\":200000,\"compactionBuffer\":13000,\"hierarchicalCompression\":true}')");
        ddl.update("INSERT INTO settings (key, value) VALUES ('providers',"
                + " '{\"providers\":[{\"id\":\"p1\",\"name\":\"GLM\",\"type\":\"openai-compatible\","
                + "\"endpoint\":\"http://x\",\"apiKey\":\"k\",\"model\":\"glm\"}]}')");
        ddl.update("INSERT INTO agent_skills (id, name, description, prompt, tools, model_role, is_active,"
                + " package_dir, package_file_count, created_at) VALUES ('sk1', '调研', '调研技能', '你是调研员',"
                + " ARRAY['kb_search'], 'main', true, 'skills/sk1', 12, CURRENT_TIMESTAMP)");
        ddl.update("INSERT INTO agent_skills (id, name, description, prompt, tools, model_role, is_active,"
                + " created_at) VALUES ('sk2', '停用', '停用技能', '提示', ARRAY['*'], 'main', false,"
                + " CURRENT_TIMESTAMP)");
        repository = new DaSharedPgRepository(dataSource, 5_000);
    }

    @Test
    void loadSessionMemory_hitAndMiss() {
        // Given / When / Then
        assertThat(repository.loadSessionMemory("sess-1")).contains("偏好中文回复");
        assertThat(repository.loadSessionMemory("sess-absent")).isEmpty();
    }

    @Test
    void sessionExists_checksSessionsTable() {
        // Given / When / Then
        assertThat(repository.sessionExists("sess-1")).isTrue();
        assertThat(repository.sessionExists("sess-absent")).isFalse();
    }

    @Test
    void listProviders_projectsProviderRows() {
        // Given / When
        List<DaProviderConfig> providers = repository.listProviders();
        // Then
        assertThat(providers).hasSize(1);
        assertThat(providers.get(0).id()).isEqualTo("p1");
        assertThat(providers.get(0).type()).isEqualTo("openai-compatible");
        assertThat(providers.get(0).model()).isEqualTo("glm");
    }

    @Test
    void agentSkills_listAndDetail() {
        // Given / When
        List<DaAgentSkill> skills = repository.listAgentSkills();
        // Then
        assertThat(skills).hasSize(2);
        assertThat(skills.stream().filter(DaAgentSkill::isActive).count()).isEqualTo(1L);
        // When / Then：详情命中与未命中
        Optional<DaAgentSkill> detail = repository.getAgentSkill("sk1");
        assertThat(detail).isPresent();
        assertThat(detail.get().name()).isEqualTo("调研");
        assertThat(detail.get().tools()).containsExactly("kb_search");
        // 包字段（040/043 迁移）：命中投值、缺省投 null
        assertThat(detail.get().packageDir()).isEqualTo("skills/sk1");
        assertThat(detail.get().packageFileCount()).isEqualTo(12);
        assertThat(skills.get(1).packageDir()).isNull();
        assertThat(skills.get(1).packageFileCount()).isNull();
        assertThat(repository.getAgentSkill("absent")).isEmpty();
    }

    @Test
    void inTenant_wrapsReadsWithTenantGuc() {
        // Given / When：租户上下文内读（H2 原生 set_config 承载 SET LOCAL，路径真实执行）
        List<DaAgentSkill> skills = repository.inTenant("tenant-a", DaSharedPgRepository::listAgentSkills);
        // Then
        assertThat(skills).hasSize(2);
        // When / Then：空白租户按 default-user 口径（不报错、读取正常）
        Boolean exists = repository.inTenant(null, repo -> repo.sessionExists("sess-1"));
        assertThat(exists).isTrue();
    }

    @Test
    void inTenant_reservedWildcardTenant_rejected() {
        // Given / When / Then：保留值 * 必须显式拒绝，防止自报通配租户绕过 FORCE RLS
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> repository.inTenant("*", DaSharedPgRepository::listAgentSkills))
                .isInstanceOf(DaCompatValidationException.class).hasMessageContaining("reserved");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> repository.inTenant(" * ", DaSharedPgRepository::listAgentSkills))
                .isInstanceOf(DaCompatValidationException.class);
    }

    @Test
    void listDisabledPluginNames_falseAndNullRows_returned() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO plugins (name, enabled) VALUES ('enabled-plugin', true)");
        jdbc.update("INSERT INTO plugins (name, enabled) VALUES ('disabled-plugin', false)");
        jdbc.update("INSERT INTO plugins (name, enabled) VALUES ('unset-plugin', NULL)");

        Set<String> disabledNames = repository.listDisabledPluginNames();

        assertThat(disabledNames).containsExactlyInAnyOrder("disabled-plugin", "unset-plugin");
    }

    @Test
    void ping_reachable() {
        // Given / When / Then
        assertThat(repository.ping()).isTrue();
    }
}
