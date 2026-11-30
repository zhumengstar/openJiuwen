/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.repository.McpServerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * McpServerAdminStore.updateServer(Integer, Map) 部分更新语义测试
 * （对齐 Python admin_mcp.py McpUpdateIn + db.py update_mcp_server：
 * 键缺省=不改；api_token 三态；name UNIQUE → DataIntegrityViolationException）。
 */
@ExtendWith(MockitoExtension.class)
class McpServerAdminStorePatchTest {
    @Mock
    private McpServerRepository repo;

    private McpServerAdminStore store;

    private McpServer existing;

    @BeforeEach
    void setUp() {
        store = new McpServerAdminStore(repo);
        existing = new McpServer();
        existing.setId(1);
        existing.setName("客户服务");
        existing.setUrl("http://localhost:3101/mcp");
        existing.setEnabled(true);
        existing.setApiToken("old-token");
    }

    @Test
    void missingIdReturnsNullWithoutSave() {
        when(repo.findById(9)).thenReturn(Optional.empty());
        assertThat(store.updateServer(9, Map.of("name", "x"))).isEmpty();
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void emptyPatchChangesNothingAndSkipsFlush() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        assertThat(store.updateServer(1, Map.of())).hasValue(existing);
        assertThat(store.updateServer(1, null)).hasValue(existing);
        verify(repo, never()).saveAndFlush(any());
        assertThat(existing.getName()).isEqualTo("客户服务");
    }

    @Test
    void absentKeysAreUntouched() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        McpServer updated = store.updateServer(1, Map.of("enabled", false)).orElseThrow();
        assertThat(updated.getEnabled()).isFalse();
        assertThat(updated.getName()).isEqualTo("客户服务");
        assertThat(updated.getUrl()).isEqualTo("http://localhost:3101/mcp");
        assertThat(updated.getApiToken()).isEqualTo("old-token");
    }

    @Test
    void apiTokenTriState() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);

        // ① 缺省 = 不改
        store.updateServer(1, Map.of("name", "n2"));
        assertThat(existing.getApiToken()).isEqualTo("old-token");

        // ② "" = 清除
        store.updateServer(1, Map.of("api_token", ""));
        assertThat(existing.getApiToken()).isEmpty();

        // ③ 有值 = 更新
        store.updateServer(1, Map.of("api_token", "new-token"));
        assertThat(existing.getApiToken()).isEqualTo("new-token");

        // 键存在但值为 null → 视同缺省不改
        Map<String, Object> nullToken = new HashMap<>();
        nullToken.put("api_token", null);
        store.updateServer(1, nullToken);
        assertThat(existing.getApiToken()).isEqualTo("new-token");
    }

    @Test
    void nameUniqueConflictSurfacesAsDataIntegrityViolation() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenThrow(new DataIntegrityViolationException("UNIQUE constraint failed"));
        assertThatThrownBy(() -> store.updateServer(1, Map.of("name", "重复名")))
                .isInstanceOf(DataIntegrityViolationException.class); // advice 统一映射 409 "名称已存在"
    }

    @Test
    void urlPatchApplied() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        assertThat(store.updateServer(1, Map.of("url", "http://localhost:3999/mcp")).orElseThrow().getUrl())
                .isEqualTo("http://localhost:3999/mcp");
    }

    @Test
    void unknownKeysIgnoredAndWrongTypesRejected() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        Map<String, Object> patch = new HashMap<>();
        patch.put("api_token_set", true); // 派生只读键不在白名单（Python McpUpdateIn 无此字段）
        patch.put("url", "http://u");
        store.updateServer(1, patch);
        assertThat(existing.getUrl()).isEqualTo("http://u");

        // Python 由 pydantic 422 拒绝；store 抛 IllegalArgumentException，Phase 5b 控制器转 400
        assertThatThrownBy(() -> store.updateServer(1, Map.of("enabled", "no")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enabled");
        assertThatThrownBy(() -> store.updateServer(1, Map.of("url", 42)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void addMcpServerDefaultsNullTokenToEmpty() {
        when(repo.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        McpServer created = store.addMcpServer("s", "http://u", true, null);
        assertThat(created.getApiToken()).isEmpty(); // Python add_mcp_server api_token="" 默认同款
    }
}
