/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.repository.ModelConfigRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ModelAdminStore.updateModel(Integer, Map) 部分更新语义测试
 * （对齐 Python admin_model.py ModelUpdateIn + db.py update_model：
 * 键缺省=不改；token 三态；role 上任降级；name UNIQUE → DataIntegrityViolationException）。
 */
@ExtendWith(MockitoExtension.class)
class ModelAdminStorePatchTest {
    @Mock
    private ModelConfigRepository repo;

    private ModelAdminStore store;

    private ModelConfig existing;

    @BeforeEach
    void setUp() {
        store = new ModelAdminStore(repo);
        existing = new ModelConfig();
        existing.setId(1);
        existing.setName("旧名称");
        existing.setBaseUrl("https://gw.example/v1");
        existing.setModel("glm-x");
        existing.setToken("old-token");
        existing.setRole("standby");
        existing.setThinkingBudget(1024);
        existing.setMaxTokens(8192);
        existing.setEnabled(true);
    }

    @Test
    void missingIdReturnsNullWithoutSave() {
        when(repo.findById(9)).thenReturn(Optional.empty());
        assertThat(store.updateModel(9, Map.of("name", "x"))).isEmpty();
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void emptyPatchChangesNothingAndSkipsFlush() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        assertThat(store.updateModel(1, Map.of())).hasValue(existing);
        assertThat(store.updateModel(1, null)).hasValue(existing);
        verify(repo, never()).saveAndFlush(any());
        assertThat(existing.getName()).isEqualTo("旧名称");
    }

    @Test
    void absentKeysAreUntouched() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        ModelConfig updated = store.updateModel(1, Map.of("enabled", false)).orElseThrow();
        assertThat(updated.getEnabled()).isFalse();

        // 其余字段全部保持原值（FastAPI exclude_unset 语义）
        assertThat(updated.getName()).isEqualTo("旧名称");
        assertThat(updated.getBaseUrl()).isEqualTo("https://gw.example/v1");
        assertThat(updated.getToken()).isEqualTo("old-token");
        assertThat(updated.getRole()).isEqualTo("standby");
        assertThat(updated.getThinkingBudget()).isEqualTo(1024);
        assertThat(updated.getMaxTokens()).isEqualTo(8192);
    }

    @Test
    void tokenTriState() {
        // ① 缺省 = 不改
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        store.updateModel(1, Map.of("name", "n2"));
        assertThat(existing.getToken()).isEqualTo("old-token");

        // ② "" = 清除
        store.updateModel(1, Map.of("token", ""));
        assertThat(existing.getToken()).isEmpty();

        // ③ 有值 = 更新
        store.updateModel(1, Map.of("token", "new-token"));
        assertThat(existing.getToken()).isEqualTo("new-token");

        // 键存在但值为 null → 视同缺省不改（Python payload.token is None 同款）
        Map<String, Object> nullToken = new HashMap<>();
        nullToken.put("token", null);
        store.updateModel(1, nullToken);
        assertThat(existing.getToken()).isEqualTo("new-token");
    }

    @Test
    void nameUniqueConflictSurfacesAsDataIntegrityViolation() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenThrow(new DataIntegrityViolationException("UNIQUE constraint failed"));
        assertThatThrownBy(() -> store.updateModel(1, Map.of("name", "重复名")))
                .isInstanceOf(DataIntegrityViolationException.class); // advice 统一映射 409 "名称已存在"
    }

    @Test
    void roleMainDemotesOtherEnabledMain() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        ModelConfig other = new ModelConfig();
        other.setId(2);
        other.setRole("main");
        other.setEnabled(true);
        when(repo.findByRole("main")).thenReturn(List.of(other));

        ModelConfig updated = store.updateModel(1, Map.of("role", "main")).orElseThrow();
        assertThat(updated.getRole()).isEqualTo("main");
        assertThat(other.getRole()).isEqualTo("standby"); // Python db.py: UPDATE ... WHERE role=? AND id<>?
        verify(repo).save(other);
    }

    /**
     * 回归（发现 #1/#2）：降级必须覆盖同 role 全量行——含 disabled 行与多行脏数据
     * （Python db.py 裸 SQL UPDATE ... WHERE role=? 无 enabled 过滤、批量）。
     * 否则「停用 A → 新建 main B → 重新启用 A」产生两条 enabled main。
     */
    @Test
    void roleMainDemotesAllSameRoleRowsIncludingDisabled() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        ModelConfig disabledIncumbent = new ModelConfig();
        disabledIncumbent.setId(2);
        disabledIncumbent.setRole("main");
        disabledIncumbent.setEnabled(false); // 旧实现 findByRoleAndEnabledTrue 会漏掉这一行
        ModelConfig enabledIncumbent = new ModelConfig();
        enabledIncumbent.setId(3);
        enabledIncumbent.setRole("main");
        enabledIncumbent.setEnabled(true);
        when(repo.findByRole("main")).thenReturn(List.of(disabledIncumbent, enabledIncumbent));

        store.updateModel(1, Map.of("role", "main"));
        assertThat(disabledIncumbent.getRole()).isEqualTo("standby");
        assertThat(enabledIncumbent.getRole()).isEqualTo("standby");
        verify(repo).save(disabledIncumbent);
        verify(repo).save(enabledIncumbent);
    }

    @Test
    void roleMainDoesNotDemoteSelf() {
        existing.setRole("main");
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        when(repo.findByRole("main")).thenReturn(List.of(existing));

        store.updateModel(1, Map.of("role", "main"));
        assertThat(existing.getRole()).isEqualTo("main");
        verify(repo, never()).save(existing); // saveAndFlush 之外无降级写
    }

    @Test
    void roleStandbyIsAppliedWithoutDemotionLookup() {
        existing.setRole("main");
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);

        // Python db.py：role 非 None 即 UPDATE（含 standby）；降级仅限 main/impression
        assertThat(store.updateModel(1, Map.of("role", "standby")).orElseThrow().getRole()).isEqualTo("standby");
        verify(repo, never()).findByRole(any());
    }

    @Test
    void numericFieldsAcceptNumberAndNumericString() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        store.updateModel(1, Map.of("thinking_budget", "2048", "max_tokens", 4096));
        assertThat(existing.getThinkingBudget()).isEqualTo(2048);
        assertThat(existing.getMaxTokens()).isEqualTo(4096);
    }

    @Test
    void unknownKeysAreIgnored() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        Map<String, Object> patch = new HashMap<>();
        patch.put("foo", "bar");
        patch.put("created_at", "2020-01-01T00:00:00Z"); // 只读列不在 patch 白名单
        patch.put("name", "n3");
        store.updateModel(1, patch);
        assertThat(existing.getName()).isEqualTo("n3");
        assertThat(existing.getCreatedAt()).isNull();
    }

    @Test
    void wrongValueTypesThrowIllegalArgument() {
        when(repo.findById(1)).thenReturn(Optional.of(existing));

        // Python 由 pydantic 422 拒绝；store 抛 IllegalArgumentException，Phase 5b 控制器转 400
        assertThatThrownBy(() -> store.updateModel(1, Map.of("enabled", "yes")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enabled");
        assertThatThrownBy(() -> store.updateModel(1, Map.of("thinking_budget", "abc")))
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> numericName = Map.of("name", 123);
        assertThatThrownBy(() -> store.updateModel(1, numericName))
                .isInstanceOf(IllegalArgumentException.class);
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void addModelDemotesIncumbentMain() {
        // 平移的 addModel：新 main 上任前把现任 main 行降级 standby（Python add_model 同款，批量、无 enabled 过滤）
        ModelConfig incumbent = new ModelConfig();
        incumbent.setId(7);
        incumbent.setRole("main");
        incumbent.setEnabled(true);
        when(repo.findByRole("main")).thenReturn(List.of(incumbent));
        when(repo.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        ModelConfig created = store.addModel("新主模型", "https://gw", "glm", null,
                "main", null, null, true);
        assertThat(incumbent.getRole()).isEqualTo("standby");
        assertThat(created.getToken()).isEmpty(); // null → ""（Python add_model 同款）
        assertThat(created.getThinkingBudget()).isEqualTo(1024);
        assertThat(created.getMaxTokens()).isEqualTo(8192);
    }

    /**
     * 回归（发现 #1 状态链）：disabled 的现任 main 也必须被 addModel 降级——
     * 否则「建 main A → 停用 A → 建 main B → 重新启用 A」出现两条 enabled main，
     * firstEnabled 选中旧行 A，且后续同 role 写操作命中 2 行 → 500。
     */
    @Test
    void addModelDemotesDisabledIncumbentToo() {
        ModelConfig disabledIncumbent = new ModelConfig();
        disabledIncumbent.setId(7);
        disabledIncumbent.setRole("main");
        disabledIncumbent.setEnabled(false);
        when(repo.findByRole("main")).thenReturn(List.of(disabledIncumbent));
        when(repo.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        store.addModel("新主模型", "https://gw", "glm", null, "main", null, null, true);
        assertThat(disabledIncumbent.getRole()).isEqualTo("standby");
        verify(repo).save(disabledIncumbent);
    }

    /**
     * 回归（发现 #1/#2 涉及的旧重载 updateModel(id, …)）：同 role 全量降级且排除自身
     */
    @Test
    void legacyFullUpdateDemotesAllSameRoleRowsExcludingSelf() {
        existing.setRole("main");
        when(repo.findById(1)).thenReturn(Optional.of(existing));
        when(repo.saveAndFlush(existing)).thenReturn(existing);
        ModelConfig disabledOther = new ModelConfig();
        disabledOther.setId(2);
        disabledOther.setRole("main");
        disabledOther.setEnabled(false);
        when(repo.findByRole("main")).thenReturn(List.of(existing, disabledOther));

        store.updateModel(1, null, null, null, null, "main", null, null, null);
        assertThat(existing.getRole()).isEqualTo("main"); // 自身不降级（Python id<>? 同款）
        assertThat(disabledOther.getRole()).isEqualTo("standby");
        verify(repo, never()).save(existing);
        verify(repo).save(disabledOther);
    }
}
