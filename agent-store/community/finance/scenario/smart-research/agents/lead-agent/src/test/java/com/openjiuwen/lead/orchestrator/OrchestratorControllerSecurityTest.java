/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.lead.conversation.SmallTalkHistoryBuffer;
import com.openjiuwen.lead.mcp.McpHealthMonitor;
import com.openjiuwen.lead.mcp.McpServiceRegistry;
import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.lead.security.UserPrincipal;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OrchestratorController 越权防护红绿锁（IDOR/BOLA，PR-2/3，2026-10-08）。
 *
 * <p>缺陷面：本类消费 sessionId 的 10 端点（chat、chat/stream、upload、ivr/prep、resume、
 * report/{id}/stream、queue-message、report-outline、export、export-pdf）曾零属主校验——
 * 任一登录用户 body/path 传他人会话 id 即可续写他人会话（实证：u4 经 chat/stream revise 了
 * u_demo0001 的 demo_tenant_017）、读他人报告流、导出他人完整报告、往他人写作队列注消息。
 *
 * <p>本测锁修复后语义：他人 sessionId → 404（不泄露存在性）；本人放行；admin 旁路；
 * sessionId 空（新会话）放行——空放行分支已由 SessionOwnershipGuardTest 覆盖，此处不重复。
 * 构造范式对齐 ConversationControllerSecurityTest：mock 协作者 + 真守卫（注入 mock ConversationService，
 * ownerOf 供属主判定），JWT 主体经 request attribute "userPrincipal"（AuthContext 契约键）注入。
 */
class OrchestratorControllerSecurityTest {
    private static final String VICTIM_CONV = "demo_tenant_017";
    private static final String VICTIM_USER = "u_demo0001";
    private static final String ATTACKER_USER = "u4";
    private static final String ATTACKER_OWN_CONV = "demo_tenant_001";
    private static final String PRINCIPAL_ATTR = "userPrincipal";

    private static MockHttpServletRequest reqOf(String userId, String roleId) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(PRINCIPAL_ATTR, new UserPrincipal(userId, userId, roleId));
        return req;
    }

    /**
     * mock ConversationService：受害者会话归 VICTIM_USER，攻击者自己的会话归 ATTACKER_USER。 
     *
     * @return 返回处理结果。
     */
    private static ConversationService mockConvService() {
        ConversationService svc = mock(ConversationService.class);
        when(svc.ownerOf(VICTIM_CONV)).thenReturn(Optional.of(VICTIM_USER));
        when(svc.ownerOf(ATTACKER_OWN_CONV)).thenReturn(Optional.of(ATTACKER_USER));
        return svc;
    }

    /**
     * 18 参构造全 mock 协作者；守卫用真实现（与 controller 共享 mock ConversationService）。 
     *
     * @param convSvc 会话服务。
     * @param sm 参数 sm。
     * @return 返回处理结果。
     */
    private static OrchestratorController controllerOn(ConversationService convSvc, SessionManager sm) {
        return new OrchestratorController(
                mock(IntentRouterAgent.class),
                sm,
                mock(FallbackHandler.class),
                mock(RegistryService.class),
                mock(McpServiceRegistry.class),
                mock(McpHealthMonitor.class),
                mock(com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry.class),
                convSvc,
                mock(SmallTalkHistoryBuffer.class),
                mock(MinioClient.class),
                mock(com.openjiuwen.lead.llm.LlmClient.class),
                mock(com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService.class),
                mock(InternalKbClient.Factory.class),
                mock(com.openjiuwen.lead.user.UserKnowledgeBaseRepository.class),
                mock(ReportExportService.class),
                mock(com.openjiuwen.lead.admin.outline.OutlineService.class),
                mock(com.openjiuwen.lead.admin.eta.EtaService.class),
                new SessionOwnershipGuard(convSvc));
    }

    private static OrchestratorController controller() {
        return controllerOn(mockConvService(), mock(SessionManager.class));
    }

    private static OrchestratorController.ChatRequest chatReq(String sessionId) {
        OrchestratorController.ChatRequest r = new OrchestratorController.ChatRequest();
        r.setSessionId(sessionId);
        r.setMessage("继续写");
        return r;
    }

    private static void assert404(ResponseStatusException ex) {
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode(), "越权必须 404（不泄露存在性，house 约定）");
    }

    // ==================== 拒绝路径：他人 sessionId → 404 ====================

    @Test
    void chat_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().chat(chatReq(VICTIM_CONV), reqOf(ATTACKER_USER, "user")),
                "body 传他人 sessionId 续写必须被拒");
        assert404(ex);
    }

    @Test
    void chatStream_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().chatStream(chatReq(VICTIM_CONV), reqOf(ATTACKER_USER, "user")),
                "SSE 主链路传他人 sessionId（实证攻击向量）必须被拒，且在创建 emitter 前抛");
        assert404(ex);
    }

    @Test
    void resume_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().resume(VICTIM_CONV, new OrchestratorController.ResumeRequest(),
                        reqOf(ATTACKER_USER, "user")),
                "HITL 恢复他人中断必须被拒");
        assert404(ex);
    }

    @Test
    void reportStream_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().resubscribeStream(VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "重订阅他人报告流必须被拒，且在创建 emitter 前抛");
        assert404(ex);
    }

    @Test
    void queueMessage_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().queueMessage(VICTIM_CONV, Map.of("message", "注入指令"),
                        reqOf(ATTACKER_USER, "user")),
                "往他人写作队列注消息+落库必须被拒");
        assert404(ex);
    }

    @Test
    void export_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().exportReport(VICTIM_CONV, "pdf", reqOf(ATTACKER_USER, "user")),
                "导出他人完整报告必须被拒");
        assert404(ex);
    }

    @Test
    void exportPdf_othersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().exportReportPdf(VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "兼容别名端点同样必须被拒（委托 exportReport 守卫）");
        assert404(ex);
    }

    @Test
    void reportOutline_withOthersSessionId_throws404() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().reportOutline("agent_x", VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "自由写作会话大纲带他人 sessionId 必须被拒");
        assert404(ex);
    }

    @Test
    void upload_othersSessionId_throws404() {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
                "x".getBytes(StandardCharsets.UTF_8));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().upload(file, VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "往他人会话上下文塞文档引用必须被拒");
        assert404(ex);
    }

    @Test
    void ivrPrep_othersSessionId_throws404() {
        Map<String, Object> body = new HashMap<>();
        body.put("sessionId", VICTIM_CONV);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller().ivrPrep(body, reqOf(ATTACKER_USER, "user")),
                "改写他人 session-context 的写作准备配置必须被拒");
        assert404(ex);
    }

    // ==================== 放行路径：本人 / admin ====================

    @Test
    void resume_ownConversation_allowed() {
        SessionManager sm = mock(SessionManager.class);
        when(sm.sessionExists(ATTACKER_OWN_CONV)).thenReturn(false); // 走到会话存在性检查=已过守卫
        OrchestratorController c = controllerOn(mockConvService(), sm);
        OrchestratorController.ChatResponse out = assertDoesNotThrow(
                () -> c.resume(ATTACKER_OWN_CONV, new OrchestratorController.ResumeRequest(),
                        reqOf(ATTACKER_USER, "user")));
        assertNotNull(out, "本人会话过守卫后照常走业务分支（此处 SessionManager 无此会话→正常业务响应）");
    }

    @Test
    void admin_resume_othersConversation_bypassAllowed() {
        SessionManager sm = mock(SessionManager.class);
        when(sm.sessionExists(VICTIM_CONV)).thenReturn(false);
        OrchestratorController c = controllerOn(mockConvService(), sm);
        assertDoesNotThrow(
                () -> c.resume(VICTIM_CONV, new OrchestratorController.ResumeRequest(),
                        reqOf("admin1", "admin")),
                "admin 合法跨用户（对话测试/后台）");
    }
}
