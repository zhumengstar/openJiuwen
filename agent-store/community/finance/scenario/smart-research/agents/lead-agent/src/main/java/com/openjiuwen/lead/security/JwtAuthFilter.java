/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JWT 鉴权 Filter — 分层保护所有接口。
 *
 * <p>分层规则：
 * <ul>
 *   <li>PUBLIC：登录接口 /api/user/login、岗位列表 /api/user/roles、平台统计 /api/user/platform-stats、
 *   SPA 路由/静态资源（无 /api /admin /registry 前缀的 GET，或 OPTIONS preflight）</li>
 *   <li>/api/user/*（其余）、/api/chat*、/api/upload、/api/conversations/*：登录即可（有效 JWT）</li>
 *   <li>/api/skills/**、/api/tools/**：admin 角色（管理类 API 挂 /api 下，防业务用户越权；但 download 见下两例外）</li>
 *   <li>/api/llm/chat：内部通道（X-Service-Token 或 IP白名单 或 per-agent凭证），子 Agent 内网调用，靠 LlmProxyController agentId 注册校验兜底</li>
 *   <li>GET /api/skills/{name}/download：内部通道 ‖ per-agent凭证 ‖ (JWT+admin)（子 Agent 内网下载 skill 包 + 管理员浏览器预览；业务用户不可下）</li>
 *   <li>GET /api/tools/{name}/download：登录即可（任何有效 JWT，工具给人下载、全岗位可见）</li>
 *   <li>/admin/**：admin 角色</li>
 *   <li>/registry/**
 * ：内部 token(X-Service-Token) 或 IP白名单 或 per-agent凭证(X-Agent-Id+X-Agent-Secret) 或
 *   (JWT+admin)（子 Agent 走内部通道，管理后台浏览器走 admin 通道）</li>
 * </ul>
 * 
 * <p>401/403 响应体 {@code {"message":"..."}}，与 GlobalExceptionHandler 形状一致。
 * CORS 头由 CorsFilter（HIGHEST_PRECEDENCE，本 filter 之前）负责，保证 401 响应浏览器可读。
 *
 * @since v1.0.0
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BEARER = "Bearer ";

    private final JwtUtil jwtUtil;
    private final com.openjiuwen.lead.orchestrator.RegistryService registry;

    @Value("${registry.service-token:}")
    private String serviceToken;

    @Value("${registry.ip-whitelist:127.0.0.1,0:0:0:0:0:0:0:1,localhost}")
    private String ipWhitelistCsv;

    private List<String> ipWhitelist;

    public JwtAuthFilter(JwtUtil jwtUtil, com.openjiuwen.lead.orchestrator.RegistryService registry) {
        this.jwtUtil = jwtUtil;
        this.registry = registry;
    }

    @Override
    protected void initFilterBean() throws ServletException {
        super.initFilterBean();
        ipWhitelist = Arrays.stream(ipWhitelistCsv.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        // 放行 CORS preflight
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            chain.doFilter(req, resp);
            return;
        }

        String uri = req.getRequestURI();
        String method = req.getMethod();

        // 1. PUBLIC 白名单 + SPA 路由/静态资源（无 /api /admin /registry 前缀）→ 公开
        if (isPublic(method, uri) || !isProtected(uri)) {
            chain.doFilter(req, resp);
            return;
        }

        if (dispatchProtected(req, resp, chain, uri, method)) {
            return;
        }

        // 兜底（理论不会到这，前面前缀已覆盖）
        chain.doFilter(req, resp);
    }

    /**
     * 分派受保护路径到对应鉴权策略。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @param uri URI。
     * @param method HTTP 方法。
     * @return true 表示已由对应策略处理（已放行或已写错误响应）。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private boolean dispatchProtected(HttpServletRequest req, HttpServletResponse resp, FilterChain chain,
            String uri, String method) throws ServletException, IOException {
        if (uri.startsWith("/registry/")) {
            handleRegistry(req, resp, chain);
        } else if (isLlmProxy(method, uri)) {
            handleLlmProxy(req, resp, chain);
        } else if (isSkillDownload(method, uri)) {
            handleSkillDownload(req, resp, chain);
        } else if (isToolDownload(method, uri)) {
            handleToolDownload(req, resp, chain);
        } else if (isUploadDownload(method, uri)) {
            handleUploadDownload(req, resp, chain);
        } else if (uri.startsWith("/admin/")) {
            handleAdmin(req, resp, chain);
        } else if (uri.startsWith("/api/")) {
            handleApi(req, resp, chain);
        } else {
            return false;
        }
        return true;
    }

    /**
     * PUBLIC 白名单：登录接口、岗位列表、平台统计、平台契约常量（登录页左栏展示，无需登录）。
     *
     * @param method HTTP 方法。
     * @param uri URI。
     * @return true 表示公开路径。
     */
    private static boolean isPublic(String method, String uri) {
        return ("POST".equalsIgnoreCase(method) && "/api/user/login".equals(uri))
                || ("GET".equalsIgnoreCase(method) && ("/api/user/roles".equals(uri)
                        || "/api/user/platform-stats".equals(uri)
                        || "/api/platform-caps".equals(uri)));
    }

    /**
     * 是否受保护路径（/api、/admin、/registry 前缀）。
     *
     * @param uri URI。
     * @return true 表示受保护。
     */
    private static boolean isProtected(String uri) {
        return uri.startsWith("/api/") || uri.startsWith("/admin/") || uri.startsWith("/registry/");
    }

    private static boolean isLlmProxy(String method, String uri) {
        return "POST".equalsIgnoreCase(method)
                && ("/api/llm/chat".equals(uri) || "/api/llm/chat/stream".equals(uri));
    }

    private static boolean isSkillDownload(String method, String uri) {
        return "GET".equalsIgnoreCase(method) && uri.startsWith("/api/skills/") && uri.endsWith("/download");
    }

    private static boolean isToolDownload(String method, String uri) {
        return "GET".equalsIgnoreCase(method) && uri.startsWith("/api/tools/") && uri.endsWith("/download");
    }

    private static boolean isUploadDownload(String method, String uri) {
        return "GET".equalsIgnoreCase(method) && uri.startsWith("/api/uploads/download");
    }

    /**
     * 2. /registry/*：内部 token 或 IP白名单 或 per-agent凭证 或 (JWT+admin)。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleRegistry(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        if (checkInternalToken(req) || checkIpWhitelist(req)
                || checkAgentCredential(req)
                || (parseAndSetPrincipal(req) && isAdmin(req))) {
            chain.doFilter(req, resp);
            return;
        }
        // 有 token 但非 admin → 403；无任何凭证 → 401
        writeError(resp, hasBearer(req) ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
                hasBearer(req) ? "需要管理员权限访问 registry" : "未认证（registry 需内部 token 或管理员登录）");
    }

    /**
     * 2.5. /api/llm/chat(同步) 与 /api/llm/chat/stream(流式)：子 Agent 内网调用通道（不带 JWT），
     * 走内部 token / IP 白名单；靠 LlmProxyController 自身 agentId 注册校验兜底（未注册/离线→401）。
     * 登录改造曾误把 /api/llm/** 划为 admin-only，导致子智能体调代理被 401，此处纠正。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleLlmProxy(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        if (checkInternalToken(req) || checkIpWhitelist(req) || checkAgentCredential(req)) {
            chain.doFilter(req, resp);
            return;
        }
        writeError(resp, HttpStatus.UNAUTHORIZED, "LLM 代理需内网调用（内部 token 或白名单 IP）");
    }

    /**
     * 2.6. GET /api/skills/{name}/download：子 Agent 内网下载 skill 包（启动拉取/C17 热加载）。
     * 与 /api/llm/chat 同款回归纠正：/api/skills/** 被 admin-only 误伤，子智能体无 JWT 下载 401。
     * 放行：内部 token / IP白名单（子 Agent）/ JWT+admin（管理员浏览器预览下载）。skill 是智能体能力包，业务用户不可下。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleSkillDownload(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        if (checkInternalToken(req) || checkIpWhitelist(req)
                || checkAgentCredential(req)
                || (parseAndSetPrincipal(req) && isAdmin(req))) {
            chain.doFilter(req, resp);
            return;
        }
        writeError(resp, hasBearer(req) ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
                hasBearer(req) ? "需要管理员权限下载 skill" : "未认证（skill 下载需内网调用或管理员登录）");
    }

    /**
     * 2.7. GET /api/tools/{name}/download：工具是给人下载的独立资源（全岗位可见、不绑 Agent），
     * 登录即可下载（任何有效 JWT）。admin-only 会挡业务用户→违反设计。upload/delete 等管理端点仍 admin。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleToolDownload(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        Optional<UserPrincipal> p = parseAndSetPrincipalOr401(req, resp);
        if (p.isEmpty()) {
            return;
        }
        chain.doFilter(req, resp);
    }

    /**
     * 2.8. GET /api/uploads/download：子智能体经 downloadUrl HTTP 拉上传文件（MinIO 代理下载）。
     * 放行：内部 token / IP白名单 / per-agent凭证（子 Agent 内网）/ 任意有效 JWT（业务用户/管理员也可下载自己上传的文件）。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleUploadDownload(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        if (checkInternalToken(req) || checkIpWhitelist(req) || checkAgentCredential(req)) {
            chain.doFilter(req, resp);
            return;
        }
        Optional<UserPrincipal> p = parseAndSetPrincipalOr401(req, resp);
        if (p.isEmpty()) {
            return;
        }
        chain.doFilter(req, resp);
    }

    /**
     * 3. /admin/*：JWT + admin 角色。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleAdmin(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        Optional<UserPrincipal> p = parseAndSetPrincipalOr401(req, resp);
        if (p.isEmpty()) {
            return;
        }
        if (!p.get().isAdmin()) {
            writeError(resp, HttpStatus.FORBIDDEN, "需要管理员权限");
            return;
        }
        chain.doFilter(req, resp);
    }

    /**
     * 4. /api/*：JWT 必需；管理类子路径追加 admin 角色校验。
     *
     * @param req 请求。
     * @param resp 响应。
     * @param chain 过滤链。
     * @throws ServletException 过滤链异常。
     * @throws IOException 写响应异常。
     */
    private void handleApi(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        Optional<UserPrincipal> p = parseAndSetPrincipalOr401(req, resp);
        if (p.isEmpty()) {
            return;
        }
        if (isAdminOnlyApi(req.getRequestURI()) && !p.get().isAdmin()) {
            writeError(resp, HttpStatus.FORBIDDEN, "需要管理员权限");
            return;
        }
        chain.doFilter(req, resp);
    }

    /**
     * /api 下挂的管理类 API：skills/tools（user 前端取数走 /api/user/* 不受影响）。/api/llm/chat 走内部通道，见 doFilterInternal。 
     *
     * @param uri URI。
     * @return 返回布尔结果。
     */
    private boolean isAdminOnlyApi(String uri) {
        return uri.startsWith("/api/skills") || uri.startsWith("/api/tools");
    }

    /**
     * 解析 Bearer token 成功 → 设 UserPrincipal 到 request 并返回；失败/缺失 → 写 401 并返回空 Optional。 
     *
     * @param req 请求。
     * @param resp 响应。
     * @return 返回处理结果。
     * @throws IOException 处理失败时抛出。
     */
    private Optional<UserPrincipal> parseAndSetPrincipalOr401(HttpServletRequest req,
            HttpServletResponse resp) throws IOException {
        String header = req.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)) {
            writeError(resp, HttpStatus.UNAUTHORIZED, "未登录或 token 缺失");
            return Optional.empty();
        }
        String token = header.substring(BEARER.length()).trim();
        try {
            Claims claims = jwtUtil.parse(token);
            UserPrincipal p = JwtUtil.toPrincipal(claims);
            AuthContext.set(req, p);
            return Optional.of(p);
        } catch (JwtException e) {
            log.debug("JWT parse failed: {}", e.getMessage());
            writeError(resp, HttpStatus.UNAUTHORIZED, "token 无效或已过期");
            return Optional.empty();
        }
    }

    /**
     * 解析 Bearer token 成功 → 设 principal 返回 true；失败/缺失返回 false（不写响应，由调用方决定）。 
     *
     * @param req 请求。
     * @return 返回处理结果。
     */
    private boolean parseAndSetPrincipal(HttpServletRequest req) {
        String header = req.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)) {
            return false;
        }
        try {
            Claims claims = jwtUtil.parse(header.substring(BEARER.length()).trim());
            AuthContext.set(req, JwtUtil.toPrincipal(claims));
            return true;
        } catch (JwtException e) {
            return false;
        }
    }

    private boolean isAdmin(HttpServletRequest req) {
        return AuthContext.current(req).map(UserPrincipal::isAdmin).orElse(false);
    }

    private boolean hasBearer(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        return h != null && h.startsWith(BEARER);
    }

    private boolean checkInternalToken(HttpServletRequest req) {
        String t = req.getHeader("X-Service-Token");
        return t != null && t.equals(serviceToken);
    }

    /**
     * per-agent 凭证：子智能体带 X-Agent-Id + X-Agent-Secret，查注册表校验。
     *  与 checkInternalToken/checkIpWhitelist 并存（OR），新子智能体走此通道，旧的走 IP 白名单兜底。 
     *
     * @param req 请求。
     * @return 返回校验智能体凭证的结果。
     */
    private boolean checkAgentCredential(HttpServletRequest req) {
        String agentId = req.getHeader("X-Agent-Id");
        String secret = req.getHeader("X-Agent-Secret");
        return registry.verifyCredential(agentId, secret);
    }

    private boolean checkIpWhitelist(HttpServletRequest req) {
        return ipWhitelist.contains(req.getRemoteAddr());
    }

    private void writeError(HttpServletResponse resp, HttpStatus status, String message) throws IOException {
        resp.setStatus(status.value());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.setCharacterEncoding("UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status.value());
        body.put("message", message);
        resp.getWriter().write(MAPPER.writeValueAsString(body));
    }
}
