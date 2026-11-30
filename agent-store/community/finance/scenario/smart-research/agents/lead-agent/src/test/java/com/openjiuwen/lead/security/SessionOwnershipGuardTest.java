/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.lead.conversation.ConversationEntity;
import com.openjiuwen.lead.conversation.ConversationRepository;
import com.openjiuwen.lead.conversation.ConversationService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话属主越权守卫单测（IDOR/BOLA 防护）——锁纯核心 {@link SessionOwnershipGuard#requireOwner(UserPrincipal, String)}
 * 六分支语义：属主匹配放行 / 不匹配 404（不泄露存在性）/ admin 旁路 / sessionId 空放行 /
 * 尚未落库（owner==null）放行 / 主体缺失 401。house 范式=mock repo + 真实 service + 纯单测（无 Spring context）。
 */
class SessionOwnershipGuardTest {
    private static final String VICTIM_CONV = "t_victim";
    private static final String VICTIM_USER = "u_demo0001";
    private static final String ATTACKER_USER = "u4";

    private static ConversationEntity conv(String id, String userId) {
        ConversationEntity e = new ConversationEntity();
        e.setId(id);
        e.setUserId(userId);
        return e;
    }

    /**
     * 构造守卫：ownerOf(convId) 返回 ownerOrNull（null=会话不存在/未落库）。 
     *
     * @param convId 会话ID。
     * @param ownerOrNull 归属或空。
     * @return 返回处理结果。
     */
    private static SessionOwnershipGuard guardWhereOwnerOf(String convId, String ownerOrNull) {
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findById(convId)).thenReturn(ownerOrNull == null
                ? Optional.empty()
                : Optional.of(conv(convId, ownerOrNull)));
        ConversationService svc = new ConversationService(repo, mock(ModelConfigRepository.class));
        return new SessionOwnershipGuard(svc);
    }

    private static UserPrincipal user(String userId) {
        return new UserPrincipal(userId, userId, "user");
    }

    private static UserPrincipal admin() {
        return new UserPrincipal("admin1", "admin", "admin");
    }

    @Test
    void ownerMatch_allowed() {
        SessionOwnershipGuard g = guardWhereOwnerOf(VICTIM_CONV, VICTIM_USER);
        assertDoesNotThrow(() -> g.requireOwner(user(VICTIM_USER), VICTIM_CONV),
                "本人访问自己会话应放行");
    }

    @Test
    void ownerMismatch_throws404WithoutLeakingExistence() {
        SessionOwnershipGuard g = guardWhereOwnerOf(VICTIM_CONV, VICTIM_USER);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> g.requireOwner(user(ATTACKER_USER), VICTIM_CONV),
                "越权访问他人会话必须被拒（实证漏洞面：u4 revise u_demo0001 的 demo_tenant_017）");
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode(),
                "属主不匹配=404（house 约定，非 403，不向非属主泄露资源存在性）");
    }

    @Test
    void adminBypass_canCrossUser() {
        SessionOwnershipGuard g = guardWhereOwnerOf(VICTIM_CONV, VICTIM_USER);
        assertDoesNotThrow(() -> g.requireOwner(admin(), VICTIM_CONV),
                "admin 合法跨用户（对话测试/后台）应旁路放行");
    }

    @Test
    void blankSessionId_allowed_newSessionHasNothingToProtect() {
        SessionOwnershipGuard g = guardWhereOwnerOf(VICTIM_CONV, VICTIM_USER);
        assertDoesNotThrow(() -> g.requireOwner(user(ATTACKER_USER), null), "null sessionId=新会话放行");
        assertDoesNotThrow(() -> g.requireOwner(user(ATTACKER_USER), "  "), "blank sessionId=新会话放行");
    }

    @Test
    void sessionNotYetPersisted_allowed_ownedByJwtUserOnCreate() {
        SessionOwnershipGuard g = guardWhereOwnerOf("t_brand_new", null);
        assertDoesNotThrow(() -> g.requireOwner(user(ATTACKER_USER), "t_brand_new"),
                "owner==null（全新未落库会话）放行——创建时归 JWT 用户名下，无既有内容可越权");
    }

    @Test
    void missingPrincipal_throws401() {
        SessionOwnershipGuard g = guardWhereOwnerOf(VICTIM_CONV, VICTIM_USER);
        UserPrincipal missingPrincipal = null;
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> g.requireOwner(missingPrincipal, VICTIM_CONV),
                "无 JWT 主体（防御，filter 已拦）应 401");
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());
    }
}
