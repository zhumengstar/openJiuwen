/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.lead.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 对话会话 Controller — 用户侧前端 5 个接口（对应原型 shared.js 的 thread CRUD）。
 * 
 * <p>路径前缀 {@code /api/conversations}（用户侧 API，与 /api/chat 同属用户入口，
 * 非 /admin 管理后台）。
 * 
 * <ul>
 *   <li>GET    /api/conversations?userId=&agentType=  — 列表（不含 messages）</li>
 *   <li>POST   /api/conversations                      — 创建（可选首条消息）</li>
 *   <li>GET    /api/conversations/{id}                 — 单个（含 messages 历史）</li>
 *   <li>PUT    /api/conversations/{id}                 — 更新（title/pinned/agentType/deleted）</li>
 *   <li>DELETE /api/conversations/{id}                 — 软删除（5s 撤销由前端 PUT {deleted:false}）</li>
 * </ul>
 * 
 * <p>请求体用 {@code Map<String,Object>}（对齐 RoleController.updateResources 的现有范式），
 * 响应体字段名 snake_case 对齐原型 thread（见 ConversationService.view）。
 * 
 * <p><b>越权防护（IDOR/BOLA，2026-10-08）</b>：本类端点曾零属主校验——任一登录用户传他人会话 id
 * 即可读/改/删他人完整会话（含 messages）。现每个消费 {id} 的端点首行经 {@link SessionOwnershipGuard}
 * 比对 JWT 主体与会话属主，不匹配抛 404；list 的 userId 不再信查询参数（改从 JWT 取，防列举他人）；
 * create 强制属主=JWT 用户 + 防撞库覆盖他人 id。admin 旁路保留（对话测试/后台）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {
    private final ConversationService service;
    private final SessionOwnershipGuard guard;

    public ConversationController(ConversationService service, SessionOwnershipGuard guard) {
        this.service = service;
        this.guard = guard;
    }

    /**
     * 列表。属主从 JWT 取（非 admin 忽略查询参数 userId，防列举他人会话）；admin 可传 userId 跨用户查看。 
     *
     * @param userId 用户ID。
     * @param role 岗位。
     * @param agentType 智能体类型。
     * @param req 请求。
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String userId,
                                          @RequestParam(required = false) String role,
                                          @RequestParam(required = false) String agentType,
                                          HttpServletRequest req) {
        String me = guard.requireUserId(req);
        String scope = (guard.isAdmin(req) && userId != null && !userId.isBlank()) ? userId : me;
        return service.list(scope, agentType);
    }

    /**
     * 创建。body: {id?, userId, role, agentType, agentName, title, firstMessage}。属主强制=JWT 用户（admin 可代建）。 
     *
     * @param body 请求体。
     * @param req 请求。
     * @return 返回创建的结果。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        UserPrincipal p = guard.requirePrincipal(req);
        // 防撞库覆盖：带既有 id 时先校验属主（不能以他人会话 id 创建/覆盖他人会话）
        Object cid = body.get("id");
        if (cid != null && !String.valueOf(cid).isBlank()) {
            guard.requireOwner(p, String.valueOf(cid));
        }
        Map<String, Object> b = new LinkedHashMap<>(body);
        if (!p.isAdmin()) {
            b.put("userId", p.userId());  // 非 admin 强制属主，不信 body.userId（防伪造）
        }
        return service.create(b);
    }

    /**
     * 单个（含消息历史）。首行校验属主——非属主 404（不泄露存在性）。 
     *
     * @param id ID。
     * @param req 请求。
     * @return 返回获取的结果。
     */
    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id, HttpServletRequest req) {
        guard.requireOwner(req, id);
        Optional<Map<String, Object>> c = service.get(id);
        if (c.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在: " + id);
        }
        return c.get();
    }

    /**
     * 更新（部分更新，仅改 body 包含的字段）。body: {title, pinned, agentType, agentName, deleted}。首行校验属主。 
     *
     * @param id ID。
     * @param body 请求体。
     * @param req 请求。
     * @return 返回更新的结果。
     */
    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body,
                                      HttpServletRequest req) {
        guard.requireOwner(req, id);
        Optional<Map<String, Object>> c = service.update(id, body);
        if (c.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在: " + id);
        }
        return c.get();
    }

    /**
     * 软删除。前端 5s 内可 PUT {deleted:false} 撤销。首行校验属主。 
     *
     * @param id ID。
     * @param req 请求。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id, HttpServletRequest req) {
        guard.requireOwner(req, id);
        service.softDelete(id);
        return Map.of("ok", true, "id", id);
    }
}
