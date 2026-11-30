/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.persistence;

import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.gateway.config.ModelConfigRepositoryImpl;
import com.openjiuwen.gateway.config.TokenUsageEntity;
import com.openjiuwen.gateway.config.TokenUsageRepository;
import com.openjiuwen.gateway.config.TokenUsageRepositoryImpl;
import com.openjiuwen.gateway.route.ModelRouteConfigEntity;
import com.openjiuwen.gateway.route.ModelRouteConfigRepository;
import com.openjiuwen.gateway.route.ModelRouteConfigRepositoryImpl;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepositoryImpl;
import com.openjiuwen.lead.admin.agentbuilder.AgentTemplateEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentTemplateRepository;
import com.openjiuwen.lead.admin.agentbuilder.AgentTemplateRepositoryImpl;
import com.openjiuwen.lead.admin.config.SystemSettingEntity;
import com.openjiuwen.lead.admin.config.SystemSettingRepository;
import com.openjiuwen.lead.admin.config.SystemSettingRepositoryImpl;
import com.openjiuwen.lead.admin.eta.ChapterDurationEntity;
import com.openjiuwen.lead.admin.eta.ChapterDurationRepository;
import com.openjiuwen.lead.admin.eta.ChapterDurationRepositoryImpl;
import com.openjiuwen.lead.admin.eta.ReportWritingStatsEntity;
import com.openjiuwen.lead.admin.eta.ReportWritingStatsRepository;
import com.openjiuwen.lead.admin.eta.ReportWritingStatsRepositoryImpl;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRepository;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRepositoryImpl;
import com.openjiuwen.lead.admin.outline.OutlineInstanceEntity;
import com.openjiuwen.lead.admin.outline.OutlineInstanceRepository;
import com.openjiuwen.lead.admin.outline.OutlineInstanceRepositoryImpl;
import com.openjiuwen.lead.admin.role.RoleEntity;
import com.openjiuwen.lead.admin.role.RoleRepository;
import com.openjiuwen.lead.admin.role.RoleRepositoryImpl;
import com.openjiuwen.lead.admin.user.UserEntity;
import com.openjiuwen.lead.admin.user.UserRepository;
import com.openjiuwen.lead.admin.user.UserRepositoryImpl;
import com.openjiuwen.lead.conversation.ConversationEntity;
import com.openjiuwen.lead.conversation.ConversationRepository;
import com.openjiuwen.lead.conversation.ConversationRepositoryImpl;
import com.openjiuwen.lead.registry.entity.AgentPk;
import com.openjiuwen.lead.registry.entity.AgentRegistrationEntity;
import com.openjiuwen.lead.registry.repository.AgentRegistrationRepository;
import com.openjiuwen.lead.registry.repository.AgentRegistrationRepositoryImpl;
import com.openjiuwen.lead.user.UserKnowledgeBaseEntity;
import com.openjiuwen.lead.user.UserKnowledgeBaseRepository;
import com.openjiuwen.lead.user.UserKnowledgeBaseRepositoryImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JdbcTemplate 持久层冒烟测试 —— 钉死《data-jpa 改造专项方案》第三节列的
 * <b>8 类必须手工替代的 JPA 能力</b>里最容易「漏了不报错」的那几项。
 *
 * <p>用 H2（{@code MODE=MySQL}）跑<b>应用真实的 schema.sql</b>（不是另写一份 DDL），
 * 所以这份测试同时验证了「DDL 固化」的产物本身：H2 与 MySQL 共用同一份建表脚本，
 * 脚本一旦引入 MySQL 专有写法，这里就会红。
 *
 * <p>覆盖：
 * <ul>
 *   <li>UPSERT：{@code save} 对已存在主键走 UPDATE（不重复插入、不丢更新）</li>
 *   <li>时间戳：{@code created_at} 由 DDL 默认值兜底且 UPDATE 不动；{@code updated_at} UPDATE 时刷新</li>
 *   <li>自增主键：INSERT 后回填 id（否则调用方拿到 null）</li>
 *   <li>复合主键：{@code agents} 的 (agent_id, endpoint) 读写与按 agentId 批量删</li>
 *   <li>派生查询：{@code StartingWith} 通配符转义、{@code True} 布尔列、{@code findFirst...OrderBy...Desc}</li>
 *   <li>投影 RowMapper：聚合 + 别名取值（不用 BeanPropertyRowMapper）</li>
 *   <li>JPQL 方言转写：{@code FUNCTION('DATE',..)} → {@code DATE(..)}、相关子查询取会话标题</li>
 *   <li>{@code default} 方法（isFrozen）保留可用</li>
 * </ul>
 */
class JdbcPersistenceSmokeTest {
    private static JdbcTemplate jdbc;

    private SystemSettingRepository settings;
    private ChapterDurationRepository durations;
    private AgentRegistrationRepository agents;
    private AgentDefinitionRepository definitions;
    private AgentTemplateRepository templates;
    private RoleRepository roles;
    private UserRepository users;
    private KnowledgeBaseRepository kbs;
    private UserKnowledgeBaseRepository userKbs;
    private ConversationRepository conversations;
    private ReportWritingStatsRepository writingStats;
    private OutlineInstanceRepository outlines;
    private TokenUsageRepository tokenUsage;
    private ModelConfigRepository modelConfigs;
    private ModelRouteConfigRepository routeConfigs;

    @BeforeAll
    static void initSchema() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:persistence_smoke;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        ds.setDriverClassName("org.h2.Driver");
        // 跑应用真实的那份 DDL（src/main/resources/schema.sql），不另写一份
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
    }

    @BeforeEach
    void resetRows() {
        for (String t : new String[]{
                "model_config", "model_route_config", "token_usage", "agents", "agent_definitions",
                "agent_templates", "chapter_duration", "report_writing_stats", "system_setting",
                "outline_instance", "role", "sys_user", "knowledge_base", "user_knowledge_base",
                "conversation"}) {
            jdbc.update("DELETE FROM " + t);
        }
        settings = new SystemSettingRepositoryImpl(jdbc);
        durations = new ChapterDurationRepositoryImpl(jdbc);
        agents = new AgentRegistrationRepositoryImpl(jdbc);
        definitions = new AgentDefinitionRepositoryImpl(jdbc);
        templates = new AgentTemplateRepositoryImpl(jdbc);
        roles = new RoleRepositoryImpl(jdbc);
        users = new UserRepositoryImpl(jdbc);
        kbs = new KnowledgeBaseRepositoryImpl(jdbc);
        userKbs = new UserKnowledgeBaseRepositoryImpl(jdbc);
        conversations = new ConversationRepositoryImpl(jdbc);
        writingStats = new ReportWritingStatsRepositoryImpl(jdbc);
        outlines = new OutlineInstanceRepositoryImpl(jdbc);
        tokenUsage = new TokenUsageRepositoryImpl(jdbc);
        modelConfigs = new ModelConfigRepositoryImpl(jdbc);
        routeConfigs = new ModelRouteConfigRepositoryImpl(jdbc);
    }

    // ---------------------------------------------------------------- ④ UPSERT 语义

    @Test
    @DisplayName("save 对已存在主键走 UPDATE：不重复插入、新值不丢")
    void save_upsertsInsteadOfDuplicating() {
        SystemSettingEntity first = new SystemSettingEntity();
        first.setId("userKbDefaultConnectionId");
        first.setValue("conn-1");
        settings.save(first);
        assertEquals(1, settings.count(), "首次 save 应插入一行");

        SystemSettingEntity second = new SystemSettingEntity();
        second.setId("userKbDefaultConnectionId");
        second.setValue("conn-2");
        settings.save(second);

        assertEquals(1, settings.count(), "同主键再次 save 不得新增行（一律 INSERT 会撞唯一键）");
        assertEquals("conn-2", settings.findById("userKbDefaultConnectionId").orElseThrow().getValue(),
                "同主键再次 save 必须把新值写进去（一律 UPDATE 之外的反面：漏了会静默丢新记录）");
    }

    @Test
    @DisplayName("save 值完全相同也不得误判为「不存在」")
    void save_identicalValues_isStillUpdate() {
        SystemSettingEntity e = new SystemSettingEntity();
        e.setId("k");
        e.setValue("v");
        settings.save(e);
        settings.save(e);
        assertEquals(1, settings.count());
    }

    // ---------------------------------------------------------------- ① 时间戳

    @Test
    @DisplayName("created_at 由 DDL 默认值兜底；UPDATE 刷新 updated_at 且不动 created_at")
    void timestamps_areFilledAndRefreshed() {
        SystemSettingEntity e = new SystemSettingEntity();
        e.setId("k");
        e.setValue("v");
        assertNull(e.getCreatedAt(), "前置：实体未设时间戳");
        settings.save(e);

        LocalDateTime createdAt = settings.findById("k").orElseThrow().getCreatedAt();
        LocalDateTime updatedAt = settings.findById("k").orElseThrow().getUpdatedAt();
        assertNotNull(createdAt, "@CreationTimestamp 失效后必须由 DDL 的 DEFAULT CURRENT_TIMESTAMP 兜底");
        assertNotNull(updatedAt, "@UpdateTimestamp 失效后必须由 DDL 的 DEFAULT CURRENT_TIMESTAMP 兜底");

        SystemSettingEntity loaded = settings.findById("k").orElseThrow();
        loaded.setValue("v2");
        settings.save(loaded);

        SystemSettingEntity after = settings.findById("k").orElseThrow();
        assertEquals(createdAt, after.getCreatedAt(), "created_at 等价 updatable=false，UPDATE 不得改写");
        assertNotNull(after.getUpdatedAt());
        assertFalse(after.getUpdatedAt().isBefore(updatedAt), "updated_at 不得回退");
    }

    // ---------------------------------------------------------------- ③ 自增主键回填

    @Test
    @DisplayName("自增主键 INSERT 后回填 id（不回填则调用方拿到 null）")
    void generatedId_isBackfilled() {
        ChapterDurationEntity d = new ChapterDurationEntity();
        d.setAgentId("a1");
        d.setSkill("s1");
        d.setChapterNum(3);
        d.setDurationMs(1234L);
        assertNull(d.getId(), "前置：id 未赋值");
        durations.save(d);

        assertNotNull(d.getId(), "自增主键必须回填到实体，否则调用方拿到 null");
        assertEquals(1234L, durations.findById(d.getId()).orElseThrow().getDurationMs());
    }

    // ---------------------------------------------------------------- ② 复合主键

    @Test
    @DisplayName("agents 复合主键 (agent_id, endpoint) 的读写与按 agentId 批量删")
    void compositeKey_readWriteDeleteByAgentId() {
        agents.save(agent("a1", "http://e1"));
        agents.save(agent("a1", "http://e2"));
        agents.save(agent("a2", "http://e1"));
        assertEquals(3, agents.count());

        assertEquals("a1", agents.findById(new AgentPk("a1", "http://e2")).orElseThrow().getAgentId());
        assertEquals(2, agents.findByAgentId("a1").size(), "同 agentId 多副本");
        assertEquals(2, agents.findByStatus("online").size(), "a1 的两个副本在线，a2 的副本离线");

        agents.deleteByAgentId("a1");
        assertEquals(1, agents.count(), "按 agentId 批量删应删掉该 agent 的全部副本");
    }

    // ---------------------------------------------------------------- ⑤ 派生查询

    @Test
    @DisplayName("StartingWith 前缀查询：带 status 过滤排除 draft、不带则取全状态最新、通配符被转义")
    void startingWith_matchesPrefixAndEscapesWildcards() {
        definitions.save(definition("free-report-v1", "published", "old", LocalDateTime.now().minusDays(3)));
        definitions.save(definition("free-report-v1_20261001", "published", "new", LocalDateTime.now().minusDays(1)));
        definitions.save(definition("free-report-v1", "draft", "draft-newest", LocalDateTime.now()));
        definitions.save(definition("free-report-v2", "published", "other", LocalDateTime.now().minusDays(2)));

        // 带 status 过滤：draft 不算（与运行时 published 口径一致），取 published 里 updated_at 最新的
        assertEquals("new",
                definitions.findFirstByAgentIdStartingWithAndStatusOrderByUpdatedAtDesc("free-report-v1", "published")
                        .orElseThrow().getDefinitionJson(),
                "带 status 过滤必须排除 draft");

        // 不带 status：全状态里最新 ⇒ draft 也在候选内（这正是 findFirst...OrderBy...Desc 的语义）
        assertEquals("draft-newest",
                definitions.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc("free-report-v1")
                        .orElseThrow().getDefinitionJson(),
                "不带 status 时 draft 也算候选，取全状态最新的");

        // 前缀精确性：free-report-v2 不被 "free-report-v1" 命中
        assertEquals("new",
                definitions.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc("free-report-v1_")
                        .orElseThrow().getDefinitionJson());

        // 通配符转义：前缀里的 % 不得当通配符用
        // （不转义则 LIKE 'free%report%' 会命中 free-report-v1/v2，这里必须为空）
        assertTrue(definitions.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc("free%report")
                .isEmpty(), "前缀含 % 时必须按字面匹配，不能退化成通配");
    }

    @Test
    @DisplayName("布尔列派生查询（is_system = true）在 TINYINT 列上取值正确")
    void booleanDerivedQuery_readsTinyIntAsBoolean() {
        RoleEntity sys = new RoleEntity();
        sys.setId("r-sys");
        sys.setName("系统岗位");
        sys.setIsSystem(true);
        roles.save(sys);

        RoleEntity custom = new RoleEntity();
        custom.setId("r-custom");
        custom.setName("自建岗位");
        custom.setIsSystem(false);
        roles.save(custom);

        List<RoleEntity> systemOnly = roles.findByIsSystemTrue();
        assertEquals(1, systemOnly.size());
        assertEquals("r-sys", systemOnly.get(0).getId());
        assertTrue(systemOnly.get(0).getIsSystem());
        assertFalse(roles.findById("r-custom").orElseThrow().getIsSystem());
    }

    // ---------------------------------------------------------------- ⑦ 投影 RowMapper

    @Test
    @DisplayName("聚合投影按别名取值（不用 BeanPropertyRowMapper）")
    void projectionRowMappers_readByAlias() {
        tokenUsage.save(token("m-a", "success", 10));
        tokenUsage.save(token("m-a", "failed", 5));
        tokenUsage.save(token("m-b", "success", 7));

        List<TokenUsageRepository.ModelAgg> byModel = tokenUsage.aggregateByModel(LocalDateTime.now().minusDays(1));
        assertEquals(2, byModel.size());
        assertEquals("m-a", byModel.get(0).getModel(), "ORDER BY tokens DESC ⇒ m-a(15) 在前");
        assertEquals(15L, byModel.get(0).getTokens());

        List<TokenUsageRepository.ModelHealthAgg> health =
                tokenUsage.aggregateHealthByModel(LocalDateTime.now().minusDays(1));
        TokenUsageRepository.ModelHealthAgg a = health.stream()
                .filter(h -> "m-a".equals(h.getModel())).findFirst().orElseThrow();
        assertEquals(2L, a.getTotalCalls());
        assertEquals(1L, a.getSuccessCalls());
        assertEquals(1L, a.getFailedCalls());

        assertEquals(22L, tokenUsage.sumTotal(LocalDateTime.now().minusDays(1)));
    }

    @Test
    @DisplayName("FUNCTION('DATE',..) → DATE(..)：按日聚合可用")
    void dateFunction_aggregatesByDay() {
        tokenUsage.save(token("m", "success", 4));
        tokenUsage.save(token("m", "success", 6));
        List<TokenUsageRepository.DateAgg> byDate = tokenUsage.aggregateByDate(LocalDateTime.now().minusDays(1));
        assertEquals(1, byDate.size());
        assertEquals(10L, byDate.get(0).getTokens());
        assertNotNull(byDate.get(0).getDate());
    }

    // ---------------------------------------------------------------- ⑥ JPQL 方言 + 投影

    @Test
    @DisplayName("listSessions 的相关子查询取会话标题/报告主题（两级都投影，由调用方合并）")
    void correlatedSubquery_projectsConversationTitles() {
        ConversationEntity c = new ConversationEntity();
        c.setId("sess-1");
        c.setUserId("u1");
        c.setTitle("写下示例科技公司的尽调报告");
        c.setReportSubject("示例科技公司尽职调查报告");
        conversations.save(c);

        writingStats.save(stats("sess-1", 1, 100));
        writingStats.save(stats("sess-1", 2, 50));

        List<ReportWritingStatsRepository.SessionAgg> sessions =
                writingStats.listSessions(LocalDateTime.now().minusDays(1));
        assertEquals(1, sessions.size());
        ReportWritingStatsRepository.SessionAgg s = sessions.get(0);
        assertEquals("sess-1", s.getSessionId());
        assertEquals(150L, s.getTotalTokens(), "同会话两章应 SUM 聚合");
        assertEquals("写下示例科技公司的尽调报告", s.getTitle());
        assertEquals("示例科技公司尽职调查报告", s.getReportSubject());
        assertNotNull(s.getUpdatedAt());

        // 章节级聚合
        ReportWritingStatsRepository.ReportAgg agg = writingStats.aggregateBySession("sess-1");
        assertEquals(150L, agg.getTotalTokens());
        assertEquals(2L, agg.getModelCalls());

        List<ReportWritingStatsRepository.ChapterAgg> chapters = writingStats.chaptersBySession("sess-1");
        assertEquals(2, chapters.size());
        assertEquals(1, chapters.get(0).getChapterNum(), "ORDER BY chapter_num");
    }

    @Test
    @DisplayName("LIMIT 参数化查询；skill 为 null 时短路为空（复现原 JPQL 的 :skill IS NOT NULL 语义）")
    void recentDurations_limitAndNullShortCircuit() {
        for (int i = 0; i < 5; i++) {
            ChapterDurationEntity d = new ChapterDurationEntity();
            d.setAgentId("a1");
            d.setSkill("s1");
            d.setChapterNum(i);
            d.setDurationMs(100L + i);
            durations.save(d);
        }
        assertEquals(3, durations.findRecentDurationsBySkill("s1", 3).size(), "LIMIT 参数化");
        assertEquals(5, durations.findRecentDurationsByAgent("a1", 10).size());
        assertTrue(durations.findRecentDurationsBySkill(null, 3).isEmpty(),
                "skill 为 null 时原 JPQL 恒不匹配 ⇒ 必须返回空而不是全表");
    }

    // ---------------------------------------------------------------- ⑧ default 方法

    @Test
    @DisplayName("接口 default 方法（isFrozen）保留可用")
    void defaultMethods_stillWork() {
        assertFalse(outlines.isFrozen("sess-x"));

        OutlineInstanceEntity o = new OutlineInstanceEntity();
        o.setId("o1");
        o.setSessionId("sess-x");
        o.setAgentId("a1");
        o.setStatus("frozen");
        outlines.save(o);

        assertTrue(outlines.isFrozen("sess-x"));
        assertEquals("o1", outlines.findBySessionIdAndStatus("sess-x", "frozen").orElseThrow().getId());
        assertEquals("o1", outlines.findFirstBySessionIdOrderByUpdatedAtDesc("sess-x").orElseThrow().getId());
    }

    // ---------------------------------------------------------------- 查询唯一性语义

    @Test
    @DisplayName("返回 Optional 的派生查询在多行时抛异常（与原 Spring Data 语义一致，不静默取第一条）")
    void optionalDerivedQuery_throwsOnMultipleRows() {
        definitions.save(definition("dup", "published", "a", LocalDateTime.now()));
        definitions.save(definition("dup", "draft", "b", LocalDateTime.now()));
        assertThrows(org.springframework.dao.IncorrectResultSizeDataAccessException.class,
                () -> definitions.findByAgentId("dup"));
    }

    // ---------------------------------------------------------------- 布尔列绑定（gateway）

    @Test
    @DisplayName("model_config 的布尔条件与 LIKE 角色匹配（绑定参数，H2/MySQL 双端一致）")
    void modelConfig_booleanAndLikeQueries() {
        modelConfigs.save(model("m1", "active", true, "llm", "[\"credit_analyst\"]"));
        modelConfigs.save(model("m2", "active", false, "llm", "[\"research_analyst\"]"));
        modelConfigs.save(model("m3", "inactive", true, "llm", null));

        assertEquals(1, modelConfigs.findByStatusAndIsDefaultTrueAndCategory("active", "llm").size());
        assertEquals(2, modelConfigs.findByStatus("active").size());
        assertEquals(1, modelConfigs.findActiveByRoleContaining("credit_analyst").size());
        assertEquals(1, modelConfigs.findDefaultActiveLlm().size(), "default 方法委托查询");
        assertEquals(2, modelConfigs.findByStatusAndCategory("active", "llm").size());
    }

    @Test
    @DisplayName("只有 updated_at 没有 created_at 的表（model_route_config）INSERT 不撞 NOT NULL")
    void routeConfig_insertWithoutCreatedAt() {
        routeConfigs.save(new ModelRouteConfigEntity("writer", "m1"));
        ModelRouteConfigEntity loaded = routeConfigs.findById("writer").orElseThrow();
        assertEquals("m1", loaded.getModelConfigId());
        assertNotNull(loaded.getUpdatedAt(), "updated_at 必须有 DEFAULT CURRENT_TIMESTAMP 兜底");

        // 再 save 走 UPDATE 分支：updated_at 由 DAO 刷新并回填实体
        loaded.setModelConfigId("m2");
        routeConfigs.save(loaded);
        assertEquals("m2", routeConfigs.findById("writer").orElseThrow().getModelConfigId());
        assertNotNull(loaded.getUpdatedAt(), "UPDATE 后实体上的 updated_at 应被回填");
        assertEquals(1, routeConfigs.count());
    }

    @Test
    @DisplayName("按智能体聚合（agent 维度）——曾因公共片段误带 FROM 而 /admin/token-stats 500，此用例锁死")
    void agentLevelAggregations_executeCleanly() {
        tokenUsage.save(token("m-a", "success", 10));
        tokenUsage.save(token("m-a", "failed", 5));
        tokenUsage.save(token("m-b", "success", 7));

        List<TokenUsageRepository.AgentAgg> byAgent =
                tokenUsage.aggregateByAgent(LocalDateTime.now().minusDays(1));
        assertEquals(1, byAgent.size(), "三行都是同一个 agentId ⇒ 一个分组");
        assertEquals("agent-x", byAgent.get(0).getAgentId());
        assertEquals(22L, byAgent.get(0).getTokens());

        List<TokenUsageRepository.AgentHealthAgg> health =
                tokenUsage.aggregateHealthByAgent(LocalDateTime.now().minusDays(1));
        assertEquals(1, health.size());
        TokenUsageRepository.AgentHealthAgg h = health.get(0);
        assertEquals("agent-x", h.getAgentId());
        assertEquals(3L, h.getTotalCalls());
        assertEquals(2L, h.getSuccessCalls());
        assertEquals(1L, h.getFailedCalls());
        assertEquals(22L, h.getTokens());
    }

    @Test
    @DisplayName("会话聚合族（countByAgentType / ForUserSince / Since / ReportConversations / findReportConversations）全跑一遍")
    void conversationAggregations_executeCleanly() {
        conversations.save(conversation("c1", "u1", "ivr", "报告一"));
        conversations.save(conversation("c2", "u1", "ivr", "报告二"));
        conversations.save(conversation("c3", "u2", "credit", "报告三"));
        conversations.save(conversation("c4", "u1", null, "闲聊"));   // agentType 空 ⇒ 不算报告会话

        List<ConversationRepository.AgentCallAgg> all = conversations.countByAgentType();
        assertEquals(2, all.size(), "ivr / credit 两组（闲聊不计）");
        assertEquals("ivr", all.get(0).getAgentType(), "ORDER BY COUNT(*) DESC ⇒ ivr(2) 在前");
        assertEquals(2L, all.get(0).getCnt());

        List<ConversationRepository.AgentCallAgg> mine =
                conversations.countByAgentTypeForUserSince("u1", LocalDateTime.now().minusDays(1));
        assertEquals(1, mine.size(), "u1 只有 ivr 一类");
        assertEquals(2L, mine.get(0).getCnt());

        assertEquals(2, conversations.countByAgentTypeSince(LocalDateTime.now().minusDays(1)).size());
        assertEquals(2, conversations.countReportConversationsByAgent(LocalDateTime.now().minusDays(1)).size());
        assertEquals(3, conversations.findReportConversations(LocalDateTime.now().minusDays(1)).size(),
                "agentType 非空且有 messages 的三条");
    }

    @Test
    @DisplayName("章节级聚合 aggregateBySessionChapter")
    void chapterLevelAggregation() {
        writingStats.save(stats("s1", 1, 100));
        writingStats.save(stats("s1", 1, 50));
        writingStats.save(stats("s1", 2, 30));

        ReportWritingStatsRepository.ReportAgg ch1 = writingStats.aggregateBySessionChapter("s1", 1);
        assertEquals(150L, ch1.getTotalTokens(), "只聚合第 1 章");
        assertEquals(2L, ch1.getModelCalls());

        assertEquals(180L, writingStats.aggregateBySession("s1").getTotalTokens());
    }

    @Test
    @DisplayName("剩余派生查询全覆盖——每条手写 SQL 至少被执行一次")
    void remainingDerivedQueries_allExecute() {
        // 教训（2026-10-24）：没被执行过的 SQL 就是没验过的 SQL。
        // aggregateHealthByAgent / aggregateBySessionChapter 两个 500 都是「方法没被测试调用」漏出来的。
        assertDefinitionQueryCoverage();
        assertTemplateAndUserQueryCoverage();
        assertKnowledgeBaseQueryCoverage();
        assertConversationQueryCoverage();
        assertModelAndRouteQueryCoverage();
    }

    /**
     * 智能体定义派生查询覆盖（按状态/报告类型/首条发布版本）。
     */
    private void assertDefinitionQueryCoverage() {
        AgentDefinitionEntity d1 = definition("ag-a", "published", "{\"k\":1}", LocalDateTime.now().minusDays(2));
        d1.setReportType("ivr");
        definitions.save(d1);
        AgentDefinitionEntity d2 = definition("ag-a", "draft", "{\"k\":2}", LocalDateTime.now());
        d2.setReportType("bond");
        definitions.save(d2);
        assertEquals(1, definitions.findByStatus("published").size());
        assertEquals(1, definitions.findByReportType("bond").size());
        assertEquals("{\"k\":1}",
                definitions.findFirstByAgentIdAndStatusOrderByUpdatedAtDesc("ag-a", "published")
                        .orElseThrow().getDefinitionJson());
    }

    /**
     * 模板与用户派生查询覆盖。
     */
    private void assertTemplateAndUserQueryCoverage() {
        AgentTemplateEntity tpl = new AgentTemplateEntity();
        tpl.setId("tpl-1");
        tpl.setAgentId("ag-a");
        tpl.setDefinitionJson("{}");
        templates.save(tpl);
        assertEquals("tpl-1", templates.findByAgentId("ag-a").orElseThrow().getId());

        UserEntity u = new UserEntity();
        u.setId("u-1");
        u.setUsername("someone");
        users.save(u);
        assertEquals("u-1", users.findByUsername("someone").getId());
        assertNull(users.findByUsername("nobody"), "查不到时返回 null（同原派生查询签名）");
    }

    /**
     * 知识库与用户知识库派生查询覆盖。
     */
    private void assertKnowledgeBaseQueryCoverage() {
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId("kb-1");
        kb.setName("库一");
        kbs.save(kb);
        assertEquals(1, kbs.findByStatus("active").size());

        UserKnowledgeBaseEntity ukb = new UserKnowledgeBaseEntity();
        ukb.setId("ukb-1");
        ukb.setUserId("u-1");
        ukb.setName("我的库");
        userKbs.save(ukb);
        assertEquals(1, userKbs.findByUserIdAndStatus("u-1", "active").size());
        assertEquals("ukb-1", userKbs.findByNameAndStatus("我的库", "active").getId());
    }

    /**
     * 会话派生查询覆盖（按用户+创建时间/更新时间、全量按创建时间）。
     */
    private void assertConversationQueryCoverage() {
        conversations.save(conversation("cv-1", "u-1", "ivr", "t1"));
        conversations.save(conversation("cv-2", "u-1", "credit", "t2"));
        conversations.save(conversation("cv-3", "u-2", "ivr", "t3"));
        assertEquals(2, conversations.findByUserIdAndDeletedFalseOrderByCreatedAtDesc("u-1").size());
        assertEquals(2, conversations.findByUserIdAndDeletedFalseOrderByUpdatedAtDesc("u-1").size());
        assertEquals(3, conversations.findByDeletedFalseOrderByCreatedAtDesc().size());
    }

    /**
     * 模型配置与路由配置派生查询覆盖。
     */
    private void assertModelAndRouteQueryCoverage() {
        ModelConfigEntity mine = model("mc-mine", "active", false, "llm", null);
        mine.setUserId("u-1");
        modelConfigs.save(mine);
        ModelConfigEntity shared = model("mc-shared", "active", false, "llm", null);
        shared.setUserSelectable(true);
        modelConfigs.save(shared);
        assertEquals(1, modelConfigs.findByUserId("u-1").size());
        assertEquals(1, modelConfigs.findByUserSelectableTrueAndStatus("active").size());

        routeConfigs.save(new ModelRouteConfigEntity("writer", "mc-shared"));
        assertEquals(1, routeConfigs.findByRouteKey("writer").size());
    }

    // ---------------------------------------------------------------- 装配

    private static AgentRegistrationEntity agent(String agentId, String endpoint) {
        AgentRegistrationEntity e = new AgentRegistrationEntity();
        e.setAgentId(agentId);
        e.setEndpoint(endpoint);
        e.setDisplayName(agentId);
        e.setVersion("1.0");
        e.setStatus("a2".equals(agentId) ? "offline" : "online");
        return e;
    }

    private static AgentDefinitionEntity definition(String agentId, String status, String json, LocalDateTime at) {
        AgentDefinitionEntity e = new AgentDefinitionEntity();
        e.setId(UUID.randomUUID().toString());
        e.setAgentId(agentId);
        e.setStatus(status);
        e.setDefinitionJson(json);
        e.setCreatedAt(at);
        e.setUpdatedAt(at);
        return e;
    }

    private static TokenUsageEntity token(String model, String status, int tokens) {
        TokenUsageEntity e = new TokenUsageEntity();
        e.setAgentId("agent-x");
        e.setModel(model);
        e.setStatus(status);
        e.setPromptTokens(tokens);
        e.setTotalTokens(tokens);
        return e;
    }

    private static ConversationEntity conversation(String id, String userId, String agentType, String title) {
        ConversationEntity c = new ConversationEntity();
        c.setId(id);
        c.setUserId(userId);
        c.setAgentType(agentType);
        c.setTitle(title);
        if (agentType != null) {
            c.setMessages("[]");    // 报告会话才有 messages（findReportConversations 要求非 NULL）
        }
        return c;
    }

    private static ReportWritingStatsEntity stats(String sessionId, int chapterNum, long tokens) {
        ReportWritingStatsEntity e = new ReportWritingStatsEntity();
        e.setSessionId(sessionId);
        e.setChapterNum(chapterNum);
        e.setChapterName("ch" + chapterNum);
        e.setModel("m1");
        e.setTotalTokens(tokens);
        e.setPromptTokens(tokens);
        e.setModelCalls(1);
        return e;
    }

    private static ModelConfigEntity model(String id, String status, boolean isDefault,
                                           String category, String roles) {
        ModelConfigEntity e = new ModelConfigEntity();
        e.setId(id);
        e.setName(id);
        e.setProvider("openai");
        e.setModel(id);
        e.setApiBase("http://127.0.0.1/v1");
        e.setStatus(status);
        e.setDefault(isDefault);
        e.setCategory(category);
        e.setRoles(roles);
        return e;
    }
}
