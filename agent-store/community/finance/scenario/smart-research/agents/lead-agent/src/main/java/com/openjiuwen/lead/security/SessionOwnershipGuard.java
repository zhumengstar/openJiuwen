/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

import com.openjiuwen.lead.conversation.ConversationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * 会话属主越权守卫（IDOR / BOLA 防护，OWASP API Security #1）。
 * 
 * <p>背景：{@link JwtAuthFilter} 只做「认证」（有效 JWT 即可达 {@code /api/*}），不做「资源级授权」。
 * 凡带 sessionId/conversationId 的端点，资源属主从不与 JWT 主体比对——任一登录用户传他人会话 id
 * 即可读/改/删/续写他人会话（实证：u4 token revise 了 u_demo0001 的 demo_tenant_017）。本守卫补上这道门。
 * 
 * <p>落点=HTTP controller 边界，**不落 service 层**：内部流（章节落库 ChapterContentSaver、A2A 回调、
 * 编排链路、chapter-poll 持久化线程）合法跨上下文直调 service、无 JWT 主体，service 层加校验会打断它们。
 * 
 * <p>范式对齐 {@code UserKbController}（house 既有正确做法）：
 * <ul>
 *   <li>属主不匹配抛 <b>404「会话不存在」</b>（非 403）——不向非属主泄露资源存在性；</li>
 *   <li><b>admin 旁路</b>（{@code roleId=="admin"}）——管理员对话测试/后台合法跨用户；</li>
 *   <li>sessionId 为空或尚未落库（owner==null）→ 放行——全新会话创建时归 JWT 用户名下，无既有资源可越权。</li>
 * </ul>
 * 
 * <p>属主权威源=conversation 记录（{@link ConversationService#ownerOf}）。每个真实会话在 chat/stream
 * 早期 ensureConversation 即落库、id=sessionId，故 findById 足以覆盖 chat/report/control 全部端点。
 *
 * @since v1.0.0
 */
@Component
public class SessionOwnershipGuard {
    private final ConversationService conversations;

    public SessionOwnershipGuard(ConversationService conversations) {
        this.conversations = conversations;
    }

    /**
     * 纯核心（可直测）：校验主体 p 是否为 sessionId 属主（或 admin），否则抛 404。
     *
     * @param p         JWT 主体；null → 401（防御，filter 已拦未认证）
     * @param sessionId 会话/编排 sessionId（即 conversation id）；null/空 = 新会话放行
     */
    public void requireOwner(UserPrincipal p, String sessionId) {
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录");
        }
        if (p.isAdmin()) {
            return; // 管理员旁路
        }
        if (sessionId == null || sessionId.isBlank()) {
            return; // 新会话，无既有资源可保护
        }
        String owner = conversations.ownerOf(sessionId).orElse(null);
        if (owner == null) {
            return; // 尚未落库的全新会话（创建时归 JWT 用户名下）
        }
        if (!owner.equals(p.userId())) {
            // 404 而非 403：不泄露资源存在性（house 约定，对齐 UserKbController）
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在: " + sessionId);
        }
    }

    /**
     * HTTP 包装：从请求取 JWT 主体后校验属主。controller 端点首行调用（SSE 端点在创建 emitter 前）。 
     *
     * @param req 请求。
     * @param sessionId 会话ID。
     */
    public void requireOwner(HttpServletRequest req, String sessionId) {
        requireOwner(AuthContext.current(req).orElse(null), sessionId);
    }

    /**
     * 取当前认证主体，缺失抛 401（对齐 UserKbController.requireUserId 语义）。 
     *
     * @param req 请求。
     * @return 返回处理结果。
     */
    public UserPrincipal requirePrincipal(HttpServletRequest req) {
        UserPrincipal p = AuthContext.current(req).orElse(null);
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录");
        }
        return p;
    }

    /**
     * 取当前认证用户 id，缺失抛 401。 
     *
     * @param req 请求。
     * @return 返回处理结果。
     */
    public String requireUserId(HttpServletRequest req) {
        return requirePrincipal(req).userId();
    }

    /**
     * 当前主体是否 admin（缺失=false）。供 list/create 保留管理员跨用户弹性。 
     *
     * @param req 请求。
     * @return 返回布尔结果。
     */
    public boolean isAdmin(HttpServletRequest req) {
        return AuthContext.current(req).map(UserPrincipal::isAdmin).orElse(false);
    }
}
