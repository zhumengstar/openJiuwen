/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.repository.McpServerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MCP 服务配置管理存储（自 StorageService 上帝类按聚合平移；行为对齐 Python backend/app/store/db.py
 * 的 list_mcp_servers/get_mcp_server/add_mcp_server/update_mcp_server/delete_mcp_server）。
 *
 * <p>新增 {@link #updateServer(Integer, Map)} 部分更新（对齐 Python admin_mcp.py McpUpdateIn
 * 经 FastAPI exclude_unset 的语义）：键缺省=不改；api_token 三态（缺省/null=不改、""=清除、有值=更新）；
 * name UNIQUE 冲突由 saveAndFlush 当场抛 {@link org.springframework.dao.DataIntegrityViolationException}
 * （GlobalExceptionHandler 已映射 409 "名称已存在"）。</p>
 *
 * @since 0.1.0
 */
@Service
@RequiredArgsConstructor
public class McpServerAdminStore {
    private final McpServerRepository mcpServerRepository;

    /**
     * listMcpServers.
     *
     * @return result
     */
    @Transactional(readOnly = true)
    public List<McpServer> listMcpServers() {
        return mcpServerRepository.findByOrderByIdAsc();
    }

    /**
     * getMcpServer.
     *
     * @param id id
     * @return result
     */
    @Transactional(readOnly = true)
    public McpServer getMcpServer(Integer id) {
        return mcpServerRepository.findById(id).orElse(null);
    }

    /**
     * addMcpServer.
     *
     * @param name name
     * @param url url
     * @param enabled enabled
     * @param apiToken apiToken
     * @return result
     */
    @Transactional
    public McpServer addMcpServer(String name, String url, boolean enabled, String apiToken) {
        McpServer server = new McpServer();
        server.setName(name);
        server.setUrl(url);
        server.setEnabled(enabled);
        server.setApiToken(apiToken == null ? "" : apiToken);
        return mcpServerRepository.saveAndFlush(server);
    }

    /**
     * 全字段显式更新（原 StorageService.updateMcpServer 平移，供旧控制器过渡期使用；Phase 5b 起契约走 Map 部分更新）
     *
     * @param id id
     * @param name name
     * @param url url
     * @param enabled enabled
     * @param apiToken apiToken
     * @return result
     */
    @Transactional
    public Optional<McpServer> updateMcpServer(Integer id, String name, String url, Boolean enabled, String apiToken) {
        return mcpServerRepository.findById(id).map(server -> {
            if (name != null) {
                server.setName(name);
            }
            if (url != null) {
                server.setUrl(url);
            }
            if (enabled != null) {
                server.setEnabled(enabled);
            }
            if (apiToken != null) {
                server.setApiToken(apiToken);
            }
            return mcpServerRepository.saveAndFlush(server);
        });
    }

    /**
     * Partial update (Python admin_mcp.update_mcp Map form).
     * Supported keys: name / url / enabled / api_token; unknown keys ignored.
     * Missing or null value means unchanged; api_token "" clears, non-empty updates.
     *
     * @param id server id
     * @param patch field map
     * @return updated row, or empty if id missing
     * @throws IllegalArgumentException when a value type is invalid
     * @throws org.springframework.dao.DataIntegrityViolationException on UNIQUE name conflict
     */
    @Transactional
    public Optional<McpServer> updateServer(Integer id, Map<String, Object> patch) {
        return mcpServerRepository.findById(id).map(server -> {
            if (patch == null || patch.isEmpty()) {
                return server;
            }
            ModelAdminStore.asString(patch, "name").ifPresent(server::setName);
            ModelAdminStore.asString(patch, "url").ifPresent(server::setUrl);
            ModelAdminStore.asBoolean(patch, "enabled").ifPresent(server::setEnabled);
            ModelAdminStore.asString(patch, "api_token").ifPresent(server::setApiToken);

            // saveAndFlush：UNIQUE(name) 冲突当场翻译为 DataIntegrityViolationException（advice → 409）
            return mcpServerRepository.saveAndFlush(server);
        });
    }

    /**
     * Delete MCP server by id.
     *
     * @param id server id
     * @return true if deleted
     */
    @Transactional
    public boolean deleteMcpServer(Integer id) {
        if (!mcpServerRepository.existsById(id)) {
            return false;
        }
        mcpServerRepository.deleteById(id);
        return true;
    }
}
