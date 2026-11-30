/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.lead.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ConversationController 越权防护红绿锁（IDOR/BOLA，2026-10-08）。
 *
 * <p>缺陷面：本类 5 端点曾零属主校验——任一登录用户传他人会话 id 即可读/改/删他人完整会话（含 messages），
 * list 的 userId 是任意查询参数可列举他人。实证：u4 token 读了 u_demo0001 的 demo_tenant_017。
 *
 * <p>本测锁修复后语义：get/update/delete(他人 id)→404；本人→放行；list 忽略非 admin 的查询 userId 强制本人；
 * create 强制属主=JWT 用户 + 撞他人既有 id→404；admin 旁路。mock ConversationService 解耦 view 内部。
 * JWT 主体经 request attribute "userPrincipal"（{@link com.openjiuwen.lead.security.AuthContext} 契约键）注入。
 */
class ConversationControllerSecurityTest {
    private static final String VICTIM_CONV = "demo_tenant_017";
    private static final String VICTIM_USER = "u_demo0001";
    private static final String ATTACKER_USER = "u4";
    private static final String PRINCIPAL_ATTR = "userPrincipal";

    private static MockHttpServletRequest reqOf(String userId, String roleId) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(PRINCIPAL_ATTR, new UserPrincipal(userId, userId, roleId));
        return req;
    }

    /**
     * 守卫与 controller 共享同一 mock service：ownerOf 供守卫、get/list/create/update 供 controller。 
     *
     * @return 返回处理结果。
     */
    private static ConversationService mockService() {
        ConversationService svc = mock(ConversationService.class);
        when(svc.ownerOf(VICTIM_CONV)).thenReturn(Optional.of(VICTIM_USER));
        when(svc.get(VICTIM_CONV)).thenReturn(Optional.of(Map.of("id", VICTIM_CONV, "title", "受害者的会话")));
        return svc;
    }

    private static ConversationController controllerOn(ConversationService svc) {
        return new ConversationController(svc, new SessionOwnershipGuard(svc));
    }

    @Test
    void getOthersConversation_throws404() {
        ConversationController c = controllerOn(mockService());
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> c.get(VICTIM_CONV, reqOf(ATTACKER_USER, "user")),
                "越权读他人会话（含 messages）必须被拒");
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
    }

    @Test
    void getOwnConversation_allowed() {
        ConversationController c = controllerOn(mockService());
        Map<String, Object> out = assertDoesNotThrow(() -> c.get(VICTIM_CONV, reqOf(VICTIM_USER, "user")));
        assertEquals(VICTIM_CONV, out.get("id"), "本人读自己会话照常返回");
    }

    @Test
    void updateOthersConversation_throws404() {
        ConversationController c = controllerOn(mockService());
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> c.update(VICTIM_CONV, Map.of("title", "被篡改"), reqOf(ATTACKER_USER, "user")));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
    }

    @Test
    void deleteOthersConversation_throws404() {
        ConversationController c = controllerOn(mockService());
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> c.delete(VICTIM_CONV, reqOf(ATTACKER_USER, "user")));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
    }

    @Test
    void adminGetOthersConversation_bypassAllowed() {
        ConversationController c = controllerOn(mockService());
        assertDoesNotThrow(() -> c.get(VICTIM_CONV, reqOf("admin1", "admin")),
                "admin 合法跨用户（对话测试/后台）");
    }

    @Test
    void list_ignoresNonAdminQueryUserId_forcesSelf() {
        ConversationService svc = mockService();
        when(svc.list(ATTACKER_USER, null)).thenReturn(List.of());
        ConversationController c = controllerOn(svc);
        // 攻击者传受害者 userId 作为查询参数，企图列举受害者会话
        c.list(VICTIM_USER, null, null, reqOf(ATTACKER_USER, "user"));
        verify(svc).list(ATTACKER_USER, null);  // 实际以攻击者本人 id 查询，受害者参数被忽略
    }

    @Test
    void create_forcesOwnerAsJwtUser() {
        ConversationService svc = mockService();
        ConversationController c = controllerOn(svc);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", VICTIM_USER);  // 伪造属主
        body.put("title", "新会话");
        c.create(body, reqOf(ATTACKER_USER, "user"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(svc).create(cap.capture());
        assertEquals(ATTACKER_USER, cap.getValue().get("userId"),
                "非 admin create 属主强制=JWT 用户，不信 body.userId（防伪造）");
    }

    @Test
    void create_collidesWithOthersExistingId_throws404() {
        ConversationController c = controllerOn(mockService());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", VICTIM_CONV);  // 以他人既有会话 id 创建=覆盖攻击
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> c.create(body, reqOf(ATTACKER_USER, "user")),
                "以他人既有会话 id 创建（JPA merge 会覆盖）必须被拒");
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
    }
}
