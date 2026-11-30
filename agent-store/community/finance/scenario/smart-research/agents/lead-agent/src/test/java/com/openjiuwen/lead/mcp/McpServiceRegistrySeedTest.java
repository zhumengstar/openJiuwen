/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 检索源预置单测（2026-09-27 交付预演定案）：lead 启动时把联网检索两源
 * （web-search-petal / web-search-smartnet）幂等预置进 mcp_service 表——
 * 替代交付说明书的手工 SQL 步骤。钉死三条不变量：
 * ①全新库两源都插、且 reloadFromDb 当轮即加载（无需重启）；②存量行不覆盖
 * （存量环境自定义形态、客户改配都保原样）；③DB 故障不阻塞启动（2026-10-08 mcp-services.yml
 * 兜底整体删除，DB 为唯一权威——注册中心空转，管理面改配/重启补载，钉"不抛异常"不变量）。
 */
class McpServiceRegistrySeedTest {
    /** 内存版 repo 行为：findById/findAll/save 走同一个 map（Mockito 桩）。 */
    private static class RepoBehavior {
        final Map<String, McpServiceEntity> rows = new LinkedHashMap<>();
        final DataAccessResourceFailureException boom;

        RepoBehavior(DataAccessResourceFailureException boom) {
            this.boom = boom;
        }

        Optional<McpServiceEntity> findById(String name) {
            if (boom != null) {
                throw boom;
            }
            return Optional.ofNullable(rows.get(name));
        }

        List<McpServiceEntity> findAll() {
            if (boom != null) {
                throw boom;
            }
            return new ArrayList<>(rows.values());
        }

        McpServiceEntity save(McpServiceEntity e) {
            rows.put(e.getName(), e);
            return e;
        }
    }

    private static McpServiceEntity row(String name, String url) {
        McpServiceEntity e = new McpServiceEntity();
        e.setName(name);
        e.setTransport("streamable-http");
        e.setUrl(url);
        e.setRoles("[]");
        e.setShared(true);
        e.setEnabled(true);
        e.setDescription("存量行");
        return e;
    }

    @Test
    @DisplayName("全新库：两源都预置，且当轮即从 DB 加载（无需重启）")
    void seedsBothSourcesIntoEmptyDbAndLoadsThemSameStartup() {
        RepoBehavior behavior = new RepoBehavior(null);
        McpServiceEntityRepository repo = mockRepo(behavior);
        McpServiceRegistry registry = new McpServiceRegistry(repo, null, "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__");

        registry.init();

        ArgumentCaptor<McpServiceEntity> captor = ArgumentCaptor.forClass(McpServiceEntity.class);
        verify(repo, times(2)).save(captor.capture());
        List<McpServiceEntity> saved = captor.getAllValues();

        McpServiceEntity petal = saved.stream()
            .filter(e -> "web-search-petal".equals(e.getName())).findFirst().orElseThrow();
        assertEquals("http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/petal", petal.getUrl());
        assertEquals("streamable-http", petal.getTransport());
        assertTrue(petal.isEnabled() && petal.isShared(), "启用+共享");
        assertEquals("[]", petal.getRoles(), "全角色可用");

        McpServiceEntity smartnet = saved.stream()
            .filter(e -> "web-search-smartnet".equals(e.getName())).findFirst().orElseThrow();
        assertEquals("http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/smartnet", smartnet.getUrl());

        // 当轮加载：注册中心内存层可见（旧手工 SQL 流程需要重启 lead 才生效，种子化后不必）
        assertEquals("http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/petal", registry.get("web-search-petal").getEndpoint(
                ));
        assertEquals("http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/smartnet", registry.get(
                "web-search-smartnet").getEndpoint());
        assertFalse(registry.has("traceability"), "DB 已有数据不再回落 yml");
    }

    @Test
    @DisplayName("配置驱动：MCP_SEARCH_BASE_URL 非空时种子 URL 用配置值（形态 B 用宿主地址）")
    void usesConfiguredBaseUrl() {
        RepoBehavior behavior = new RepoBehavior(null);
        McpServiceEntityRepository repo = mockRepo(behavior);
        McpServiceRegistry registry = new McpServiceRegistry(repo, null, "http://127.0.0.1:__YOUR_PORT__");

        registry.init();

        ArgumentCaptor<McpServiceEntity> captor = ArgumentCaptor.forClass(McpServiceEntity.class);
        verify(repo, times(2)).save(captor.capture());
        List<McpServiceEntity> saved = captor.getAllValues();
        assertEquals("http://127.0.0.1:__YOUR_PORT__/mcp/petal", saved.stream()
            .filter(e -> "web-search-petal".equals(e.getName())).findFirst().orElseThrow().getUrl());
        assertEquals("http://127.0.0.1:__YOUR_PORT__/mcp/smartnet", saved.stream()
            .filter(e -> "web-search-smartnet".equals(e.getName())).findFirst().orElseThrow().getUrl());
    }

    @Test
    @DisplayName("基址归一：尾斜杠不留，防拼出 //mcp/xxx；空值跳过种子化（不落默认址）")
    void normalizesBaseUrl() {
        RepoBehavior behavior = new RepoBehavior(null);
        McpServiceEntityRepository repo = mockRepo(behavior);
        McpServiceRegistry registry = new McpServiceRegistry(repo, null, "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/");

        registry.init();

        ArgumentCaptor<McpServiceEntity> captor = ArgumentCaptor.forClass(McpServiceEntity.class);
        verify(repo, times(2)).save(captor.capture());
        List<McpServiceEntity> saved = captor.getAllValues();
        assertEquals("http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/petal", saved.stream()
            .filter(e -> "web-search-petal".equals(e.getName())).findFirst().orElseThrow().getUrl());

        // 空值：不落默认址，跳过种子化（env 未配 MCP_SEARCH_BASE_URL 的场景）
        RepoBehavior empty = new RepoBehavior(null);
        McpServiceEntityRepository repo2 = mockRepo(empty);
        McpServiceRegistry registry2 = new McpServiceRegistry(repo2, null, "  ");
        registry2.init();
        verify(repo2, never()).save(any());
        assertFalse(registry2.has("web-search-petal"));
        assertFalse(registry2.has("web-search-smartnet"));
    }

    @Test
    @DisplayName("存量行不覆盖：存量自定义形态保原样，只补缺的那条")
    void keepsExistingRowAndSeedsOnlyMissingOne() {
        RepoBehavior behavior = new RepoBehavior(null);
        behavior.rows.put("web-search-petal", row("web-search-petal",
                "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/petal"));
        McpServiceEntityRepository repo = mockRepo(behavior);
        McpServiceRegistry registry = new McpServiceRegistry(repo, null, "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__");

        registry.init();

        ArgumentCaptor<McpServiceEntity> captor = ArgumentCaptor.forClass(McpServiceEntity.class);
        verify(repo, times(1)).save(captor.capture());
        assertEquals("web-search-smartnet", captor.getValue().getName(), "只补缺失的 smartnet");

        // 存量行原样生效（存量自定义 URL 不被 seed 默认值覆盖）
        assertEquals("http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/mcp/petal", registry.get("web-search-petal").getEndpoint(
                ));
    }

    @Test
    @DisplayName("DB 故障不阻塞启动：mcp-services.yml 兜底已删（10-08），注册中心空转但不抛")
    void dbFailureDoesNotBlockStartup() {
        // 仓储故障以 Spring DataAccessException 表达（生产 catch 面，G.ERR.02 禁止裸 catch Exception）
        RepoBehavior behavior = new RepoBehavior(new DataAccessResourceFailureException("db down"));
        McpServiceEntityRepository repo = mockRepo(behavior);
        McpServiceRegistry registry = new McpServiceRegistry(repo, null, "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__");

        registry.init(); // 不得抛出

        // mcp-services.yml 兜底整体删除（2026-10-08）：DB mcp_service 表为唯一权威，
        // 读库失败=注册中心空转（管理面改配/重启后 reloadFromDb 补载），启动路径不炸。
        assertFalse(registry.has("traceability"));
        assertFalse(registry.has("memory"));
        assertFalse(registry.has("web-search-petal"));
        assertEquals(0, registry.listAll().size());
        verify(repo, never()).save(any());
    }

    private static McpServiceEntityRepository mockRepo(RepoBehavior behavior) {
        McpServiceEntityRepository repo = mock(McpServiceEntityRepository.class);
        when(repo.findById(any())).thenAnswer(inv -> behavior.findById(inv.getArgument(0)));
        when(repo.findAll()).thenAnswer(inv -> behavior.findAll());
        when(repo.save(any(McpServiceEntity.class))).thenAnswer(inv -> behavior.save(inv.getArgument(0)));
        return repo;
    }
}
