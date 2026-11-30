/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.lead.conversation.SmallTalkHistoryBuffer;
import com.openjiuwen.lead.mcp.McpHealthMonitor;
import com.openjiuwen.lead.mcp.McpServiceRegistry;
import com.openjiuwen.lead.security.SessionOwnershipGuard;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * report-outline 推导图支持面旗标（derivationSupported，2026-10-11 建，2026-10-14 推导图
 * 补齐自由写作+投价后扩族）红绿锁。
 *
 * <p>背景（10-14 起）：ExplainabilityController 的推导 spec 认四族技能——EDD 硬编码
 * （edd-chapter-*）、DD topo 派生（due-diligence-*）、IVR def dependsOn+静态表兜底
 * （ivr-chapter-*，结论章=ch1 倒金字塔）、FREE 会话级 L3 合成伪 skill（freeWriting def
 * 的 consulting-analysis，伪名 consulting-analysis-chN，末章为根）。四族旗标均 true
 * （前端默认视图=推导图）；其余技能族仍 false（落进去无匹配技能 → 推导图结构性为空，
 * 默认视图切「过程事件」，event_log THOUGHT_STAGE 真数据所有写作场景都有）。
 * consulting-analysis 只对 freeWriting def 放行——平台化适配同名 skill 不误入。
 *
 * <p>本测锁五件事：投价技能族=true、四族技能=true、FREE 门控（freeWriting=true 才放行
 * consulting-analysis，非自由写作 def 同名 skill 仍 false）、skills 缺省 fail-open=true
 * （存量 def 维持默认推导图零变化）、对象形态元素兼容（注册 meta 带 name 不误判）。
 * 构造范式对齐 OrchestratorControllerSecurityTest：mock 协作者 + 真守卫。
 */
class OrchestratorControllerOutlineDerivationTest {
    private static MockHttpServletRequest reqOf() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("userPrincipal", new com.openjiuwen.lead.security.UserPrincipal("u1", "u1", "user"));
        return req;
    }

    private static AgentDefinitionEntity entityOf(String definitionJson) {
        AgentDefinitionEntity e = new AgentDefinitionEntity();
        e.setAgentId("report_test");
        e.setAgentName("测试智能体");
        e.setDefinitionJson(definitionJson);
        return e;
    }

    private static OrchestratorController controllerOn(AgentDefinitionEntity entity) {
        AgentBuilderService abs = mock(AgentBuilderService.class);
        when(abs.getByAgentId("report_test")).thenReturn(entity);
        ConversationService convSvc = mock(ConversationService.class);
        return new OrchestratorController(
                mock(IntentRouterAgent.class),
                mock(SessionManager.class),
                mock(FallbackHandler.class),
                mock(RegistryService.class),
                mock(McpServiceRegistry.class),
                mock(McpHealthMonitor.class),
                mock(com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry.class),
                convSvc,
                mock(SmallTalkHistoryBuffer.class),
                mock(MinioClient.class),
                mock(com.openjiuwen.lead.llm.LlmClient.class),
                abs,
                mock(InternalKbClient.Factory.class),
                mock(com.openjiuwen.lead.user.UserKnowledgeBaseRepository.class),
                mock(ReportExportService.class),
                mock(com.openjiuwen.lead.admin.outline.OutlineService.class),
                mock(com.openjiuwen.lead.admin.eta.EtaService.class),
                new SessionOwnershipGuard(convSvc));
    }

    @Test
    void ivrSkillFamily_derivationSupported_true() {
        // 编排页 def 实形态：skills = 字符串数组（AgentDefinition.skills = List<String>）。
        // 10-14 推导图补齐投价：ivr-chapter-* 进 spec（def dependsOn+静态表兜底）→ 旗标 true
        String json = "{\"agentId\":\"report_test\",\"freeWriting\":false,"
            + "\"skills\":[\"ivr-chapter-industry\",\"ivr-chapter-company\",\"ivr-chapter-fundraising\","
            + "\"ivr-chapter-risk\",\"ivr-chapter-earnings\",\"ivr-chapter-valuation\",\"ivr-chapter-conclusion\"],"
            + "\"capabilities\":{\"thought_chain\":true,\"quality_gate\":true,\"rating\":true}}";
        var body = controllerOn(entityOf(json)).reportOutline("report_test", null, reqOf());
        assertEquals(true, body.get("derivationSupported"),
            "ivr-chapter-* 已被推导 spec 覆盖（def dependsOn+静态表）→ 旗标 true（默认视图=推导图）");
        assertEquals(true, body.get("thoughtChain"), "页签显隐照旧跟随 thought_chain 勾选，不受旗标影响");
    }

    @Test
    void ddAndEddAndIvrSkillFamily_derivationSupported_true() {
        for (String skill : new String[]{"due-diligence-ch1", "edd-chapter-1-business",
                "ivr-chapter-conclusion"}) {
            String json = "{\"skills\":[\"" + skill + "\"],"
                + "\"capabilities\":{\"thought_chain\":true}}";
            var body = controllerOn(entityOf(json)).reportOutline("report_test", null, reqOf());
            assertEquals(true, body.get("derivationSupported"),
                skill + " 被推导 spec 覆盖 → 旗标 true（维持默认推导图）");
        }
    }

    @Test
    void freeWritingDef_consultingAnalysis_true() {
        // 10-14 推导图补齐自由写作：freeWriting def 的 consulting-analysis 走 L3 合成伪 skill
        // （consulting-analysis-chN，章结构在会话级冻结大纲）→ 旗标 true
        String json = "{\"freeWriting\":true,\"skills\":[\"consulting-analysis\"],"
            + "\"capabilities\":{\"thought_chain\":true}}";
        var body = controllerOn(entityOf(json)).reportOutline("report_test", null, reqOf());
        assertEquals(true, body.get("derivationSupported"),
            "freeWriting def 的 consulting-analysis 走 L3 合成 → 旗标 true");
    }

    @Test
    void nonFreeWritingDef_consultingAnalysis_false() {
        // 门控红绿锁：consulting-analysis 只对 freeWriting def 放行——平台化适配（非自由写作
        // 场景）同名 skill 不被误入（ExplainabilityController 的 FREE 分支双条件含 isFreeWriting，
        // 旗标与其同口径）
        String json = "{\"freeWriting\":false,\"skills\":[\"consulting-analysis\"],"
            + "\"capabilities\":{\"thought_chain\":true}}";
        var body = controllerOn(entityOf(json)).reportOutline("report_test", null, reqOf());
        assertEquals(false, body.get("derivationSupported"),
            "非 freeWriting def 的 consulting-analysis 无推导 spec 覆盖 → 旗标 false（默认视图切过程事件）");
    }

    @Test
    void skillsDefault_failOpen_true() {
        // 存量 def 无 skills 字段：无法判定 → fail-open 维持既有「默认推导图」零变化
        String json = "{\"capabilities\":{\"thought_chain\":true}}";
        var body = controllerOn(entityOf(json)).reportOutline("report_test", null, reqOf());
        assertEquals(true, body.get("derivationSupported"), "skills 缺省 fail-open=true");
    }

    @Test
    void objectShapedElementWithName_compatibleDetection() {
        // 注册 meta 形态：skills 元素是对象带 name（AutoRegistrarTest 实证形态），不误判
        String json = "{\"skills\":[{\"name\":\"ivr-chapter-industry\"},{\"name\":\"edd-chapter-1\"}],"
            + "\"capabilities\":{\"thought_chain\":true}}";
        var body = controllerOn(entityOf(json)).reportOutline("report_test", null, reqOf());
        assertEquals(true, body.get("derivationSupported"), "对象元素抽 name 后命中 edd-chapter- → true");
    }

    @Test
    void defMissing_derivationSupported_false() {
        // defFound=false（死 def id 孤儿会话）：旗标 false——此时页签链本就断（buildRuntimeManifest null），取值仅兜底一致
        ConversationService convSvc = mock(ConversationService.class);
        OrchestratorController c = new OrchestratorController(
                mock(IntentRouterAgent.class),
                mock(SessionManager.class),
                mock(FallbackHandler.class),
                mock(RegistryService.class),
                mock(McpServiceRegistry.class),
                mock(McpHealthMonitor.class),
                mock(com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry.class),
                convSvc,
                mock(SmallTalkHistoryBuffer.class),
                mock(MinioClient.class),
                mock(com.openjiuwen.lead.llm.LlmClient.class),
                mock(AgentBuilderService.class),
                mock(InternalKbClient.Factory.class),
                mock(com.openjiuwen.lead.user.UserKnowledgeBaseRepository.class),
                mock(ReportExportService.class),
                mock(com.openjiuwen.lead.admin.outline.OutlineService.class),
                mock(com.openjiuwen.lead.admin.eta.EtaService.class),
                new SessionOwnershipGuard(convSvc));
        var body = c.reportOutline("report_dead", null, reqOf());
        assertEquals(false, body.get("defFound"));
        assertEquals(false, body.get("derivationSupported"));
    }
}
