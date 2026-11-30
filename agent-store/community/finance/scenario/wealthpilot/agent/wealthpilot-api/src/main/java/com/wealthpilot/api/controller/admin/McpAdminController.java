/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.dto.admin.AdminTestResponses;
import com.wealthpilot.api.dto.admin.McpServerRowDto;
import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.store.McpServerAdminStore;
import com.wealthpilot.mcp.transport.McpToolCaller;
import com.wealthpilot.mcp.transport.McpToolInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Exceptions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 服务配置管理 API（重写，逐端点对齐 Python backend/app/api/admin_mcp.py 与
 * frontend/src/api.ts 契约）。路径 /api/admin/mcp。
 *
 * <ul>
 * <li>GET "" → {"servers":[McpServerRowDto]}（api_token 永不明文，只回打码 + api_token_set）</li>
 * <li>POST "" 新建（Python McpServerIn：name/url 必填 strip 后非空 → 400；UNIQUE → advice 409）</li>
 * <li>PUT /{id} 部分更新（Map 模拟 exclude_unset；api_token 三态由 store.updateServer 实现）</li>
 * <li>DELETE /{id} → {"ok":true}</li>
 * <li>POST /{id}/test → McpToolCaller.listTools（api_token 非空加 Bearer 头，Python httpx
 * headers 注入同款）→ {"ok":true,"tools":[{name,description}]} /
 * {"ok":false,"tools":[],"error":"SimpleName: msg"}（能列出工具即连通）</li>
 * </ul>
 *
 * <p>每次写成功后 agentRuntime.reloadMcps()（Python await runtime.reload_mcps() 同款：
 * 重注册连接 + 清空 agent 缓存）。测试端点不触发 reload。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api/admin/mcp")
@RequiredArgsConstructor
@Slf4j
public class McpAdminController {
    private final McpServerAdminStore mcpServerAdminStore;
    private final McpToolCaller mcpToolCaller;
    private final AgentRuntime agentRuntime;

    /**
     * Python list_mcp：{"servers": [_to_dict(r) for r in rows]}
     */
    @GetMapping
    public Map<String, Object> list() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("servers", mcpServerAdminStore.listMcpServers().stream()
                .map(McpServerRowDto::from)
                .toList());
        return body;
    }

    /**
     * Python create_mcp：name/url 必填（strip 后非空）→ add_mcp_server → reload → _to_dict(row)
     *
     * @param payload payload
     * @return result
     */
    @PostMapping
    public McpServerRowDto create(@RequestBody Map<String, Object> payload) {
        String name = AdminPayloads.str(payload.get("name")).strip();
        String url = AdminPayloads.str(payload.get("url")).strip();
        if (name.isEmpty() || url.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name 和 url 必填");
        }
        McpServer row;
        try {
            // Python McpServerIn 默认值：enabled=True / api_token or ""
            row = mcpServerAdminStore.addMcpServer(
                    name, url,
                    AdminPayloads.boolOr(payload.get("enabled"), true, "enabled"),
                    AdminPayloads.str(payload.get("api_token")));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        // name UNIQUE 冲突：store.saveAndFlush 当场抛 DataIntegrityViolationException → advice 409
        agentRuntime.reloadMcps();
        return McpServerRowDto.from(row);
    }

    /**
     * Python update_mcp：先 404 校验，再 store.update_mcp_server(exclude_unset 语义)。
     * name/url 字符串 strip；api_token 三态（缺省不改、""=清除、有值=更新）由 store 实现。
     *
     * @param id id
     * @param payload payload
     * @return result
     */
    @PutMapping("/{id}")
    public McpServerRowDto update(@PathVariable Integer id, @RequestBody Map<String, Object> payload) {
        if (mcpServerAdminStore.getMcpServer(id) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MCP 服务不存在");
        }
        Map<String, Object> patch = new LinkedHashMap<>(payload);
        AdminPayloads.stripStringKeys(patch, "name", "url");
        McpServer row;
        try {
            row = mcpServerAdminStore.updateServer(id, patch).orElse(null);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        if (row == null) { // 并发删除竞态兜底（入口已 404 校验）
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MCP 服务不存在");
        }
        agentRuntime.reloadMcps();
        return McpServerRowDto.from(row);
    }

    /**
     * Python delete_mcp：delete_mcp_server false → 404；成功 → reload → {"ok":True}
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Integer id) {
        if (!mcpServerAdminStore.deleteMcpServer(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MCP 服务不存在");
        }
        agentRuntime.reloadMcps();
        return AdminTestResponses.ok();
    }

    /**
     * Python test_mcp：连接并列出工具（能列出即连通）。api_token 非空 → Authorization: Bearer 头。
     * 任何异常（连接失败/超时/协议错误）折叠为 {"ok":false,"tools":[],"error":"SimpleName: msg"}，
     * 对齐 Python except Exception → f"{type(e).__name__}: {e}"（Reactor 包装异常先 unwrap）。
     */
    @PostMapping("/{id}/test")
    public Map<String, Object> test(@PathVariable Integer id) {
        McpServer row = mcpServerAdminStore.getMcpServer(id);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MCP 服务不存在");
        }
        try {
            List<McpToolInfo> tools = mcpToolCaller.listTools(row.getUrl(), row.getApiToken()).block();
            return AdminTestResponses.mcpTestOk(tools);
        } catch (RuntimeException e) {
            Throwable cause = Exceptions.unwrap(e);
            String message = cause.getMessage() == null ? "" : cause.getMessage();

            // 只打错误串，严禁输出 api_token 明文
            log.warn("MCP server test failed: id={} error={}: {}", id, cause.getClass().getSimpleName(), message);
            return AdminTestResponses.mcpTestFail(cause.getClass().getSimpleName() + ": " + message);
        }
    }
}
