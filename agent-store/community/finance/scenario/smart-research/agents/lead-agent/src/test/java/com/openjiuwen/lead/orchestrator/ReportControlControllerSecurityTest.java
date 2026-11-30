/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.lead.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ReportControlController 越权防护红绿锁（IDOR/BOLA，PR-3/3，2026-10-08）。
 *
 * <p>缺陷面：控制面 9 端点（pause/resume/cancel/skip-block/modify-plan/inject-material/
 * expand-search/status/eta）曾零属主校验——任一登录用户 path 传他人会话 id 即可暂停/终止他人报告、
 * 往他人报告注材料污染正文、读他人报告进度与 ETA。原 {@code require(sessionId)} 只验编排器实例存在性，
 * 不验属主。
 *
 * <p>断言策略（差分消息，防「双 404 假绿」）：守卫 404 reason=「会话不存在: 」，
 * 编排器缺失 404 reason=「该会话无编排器实例」——两者同为 404，仅凭状态码无法证明守卫生效。
 * 拒绝路径断言 reason 含「会话不存在」（守卫先抛）；放行路径（本人/admin）断言穿过守卫、
 * 落在编排器实例检查（reason 含「无编排器实例」，测试环境 registry 为空属预期）。
 * 构造范式抄 ConversationControllerSecurityTest：mock 协作者 + 真守卫。
 */
class ReportControlControllerSecurityTest {
    private static final String VICTIM_CONV = "demo_tenant_017";
    private static final String VICTIM_USER = "u_demo0001";
    private static final String ATTACKER_USER = "u4";
    private static final String ATTACKER_OWN_CONV = "demo_tenant_001";
    private static final String PRINCIPAL_ATTR = "userPrincipal";
    private static final String GUARD_MSG = "会话不存在";
    private static final String REGISTRY_MSG = "无编排器实例";

    private static MockHttpServletRequest reqOf(String userId, String roleId) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(PRINCIPAL_ATTR, new UserPrincipal(userId, userId, roleId));
        return req;
    }

    private static ReportControlController controller() {
        ConversationService svc = mock(ConversationService.class);
        when(svc.ownerOf(VICTIM_CONV)).thenReturn(Optional.of(VICTIM_USER));
        when(svc.ownerOf(ATTACKER_OWN_CONV)).thenReturn(Optional.of(ATTACKER_USER));
        return new ReportControlController(
                mock(com.openjiuwen.lead.admin.eta.EtaService.class),
                new SessionOwnershipGuard(svc));
    }

    /**
     * 差分断言：404 且 reason=守卫消息（证明守卫先于编排器检查抛出）。 
     *
     * @param ex 异常。
     */
    private static void assertGuard404(ResponseStatusException ex) {
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        assertTrue(ex.getReason() != null && ex.getReason().contains(GUARD_MSG),
                "404 必须来自属主守卫（reason 含「会话不存在」），实际: " + ex.getReason());
    }

    // ==================== 拒绝路径：他人 sessionId → 守卫 404 ====================

    @Test
    void pause_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().pause(VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "暂停他人报告必须被拒"));
    }

    @Test
    void resume_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().resume(VICTIM_CONV, reqOf(ATTACKER_USER, "user"))));
    }

    @Test
    void cancel_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().cancel(VICTIM_CONV, Map.of("reason", "恶意终止"),
                        reqOf(ATTACKER_USER, "user")),
                "终止他人报告=最重破坏面，必须被拒"));
    }

    @Test
    void skipBlock_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().skipBlock(VICTIM_CONV, Map.of("nodeId", "ch1", "blockId", "b1"),
                        reqOf(ATTACKER_USER, "user"))));
    }

    @Test
    void modifyPlan_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().modifyPlan(VICTIM_CONV, Map.of("nodeId", "ch1"),
                        reqOf(ATTACKER_USER, "user"))));
    }

    @Test
    void injectMaterial_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().injectMaterial(VICTIM_CONV,
                        Map.of("nodeId", "ch1", "sectionId", "s1", "content", "污染内容", "confirmedBy", "u4"),
                        reqOf(ATTACKER_USER, "user")),
                "往他人报告注材料=污染正文，必须被拒"));
    }

    @Test
    void expandSearch_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().expandSearch(VICTIM_CONV,
                        Map.of("chapter", 3, "topics", java.util.List.of("追加主题")),
                        reqOf(ATTACKER_USER, "user"))));
    }

    @Test
    void status_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().status(VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "他人报告进度也是情报，必须被拒"));
    }

    @Test
    void eta_othersConversation_throwsGuard404() {
        assertGuard404(assertThrows(ResponseStatusException.class,
                () -> controller().eta(VICTIM_CONV, reqOf(ATTACKER_USER, "user"))));
    }

    // ==================== 放行路径：本人 / admin 穿过守卫 ====================

    @Test
    void pause_ownConversation_passesGuard() {
        ReportControlController c = controller();
        // 本人过守卫后落在编排器实例检查（registry 空→404「无编排器实例」，非守卫 404）
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> c.pause(ATTACKER_OWN_CONV, reqOf(ATTACKER_USER, "user")));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        assertTrue(ex.getReason() != null && ex.getReason().contains(REGISTRY_MSG),
                "本人会话必须穿过守卫、落在编排器检查，实际: " + ex.getReason());
    }

    @Test
    void cancel_admin_othersConversation_bypassesGuard() {
        ReportControlController c = controller();
        assertDoesNotThrow(() -> {
            try {
                c.cancel(VICTIM_CONV, null, reqOf("admin1", "admin"));
            } catch (ResponseStatusException ex) {
                assertTrue(ex.getReason() != null && ex.getReason().contains(REGISTRY_MSG),
                        "admin 旁路后应落在编排器检查（非守卫 404），实际: " + ex.getReason());
            }
        }, "admin 合法跨用户（对话测试/后台）不得被守卫拦截");
    }
}
