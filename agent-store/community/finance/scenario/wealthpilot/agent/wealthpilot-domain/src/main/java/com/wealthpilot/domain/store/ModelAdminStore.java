/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.repository.ModelConfigRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 模型配置管理存储（自 StorageService 上帝类按聚合平移；行为对齐 Python backend/app/store/db.py
 * 的 list_models/get_model/add_model/update_model/delete_model）。
 *
 * <p>新增 {@link #updateModel(Integer, Map)} 部分更新（对齐 Python admin_model.py ModelUpdateIn
 * 经 FastAPI exclude_unset 的语义）：键缺省=不改；token 三态（缺省/null=不改、""=清除、有值=更新）；
 * name UNIQUE 冲突由 saveAndFlush 当场抛 {@link org.springframework.dao.DataIntegrityViolationException}
 * （GlobalExceptionHandler 已映射 409 "名称已存在"）。</p>
 *
 * @since 0.1.0
 */
@Service
@RequiredArgsConstructor
public class ModelAdminStore {
    private final ModelConfigRepository modelConfigRepository;

    /**
     * listModels.
     *
     * @return result
     */

    @Transactional(readOnly = true)
    public List<ModelConfig> listModels() {
        return modelConfigRepository.findByOrderByIdAsc();
    }

    /**
     * getModel.
     *
     * @param id id
     * @return result
     */

    @Transactional(readOnly = true)
    public ModelConfig getModel(Integer id) {
        return modelConfigRepository.findById(id).orElse(null);
    }

    /**
     * Python db.py add_model：新 main/impression 上任前，同 role 全量行（不论 enabled）批量降级 standby
     */
    @Transactional
    public ModelConfig addModel(String name, String baseUrl, String model, String token,
                                String role, Integer thinkingBudget, Integer maxTokens, boolean enabled) {
        if ("main".equals(role) || "impression".equals(role)) {
            demoteSameRole(role, null);
        }
        ModelConfig config = new ModelConfig();
        config.setName(name);
        config.setBaseUrl(baseUrl);
        config.setModel(model);
        config.setToken(token == null ? "" : token);
        config.setRole(role == null ? "standby" : role);
        config.setThinkingBudget(thinkingBudget == null ? 1024 : thinkingBudget);
        config.setMaxTokens(maxTokens == null ? 8192 : maxTokens);
        config.setEnabled(enabled);
        return modelConfigRepository.saveAndFlush(config);
    }

    /**
     * 全字段显式更新（原 StorageService.updateModel 平移，供旧控制器过渡期使用；Phase 5b 起契约走 Map 部分更新）
     */
    @Transactional
    public Optional<ModelConfig> updateModel(Integer id, String name, String baseUrl, String model, String token,
                                             String role, Integer thinkingBudget, Integer maxTokens, Boolean enabled) {
        return modelConfigRepository.findById(id).map(config -> {
            if (role != null && ("main".equals(role) || "impression".equals(role))) {
                demoteSameRole(role, id);
                config.setRole(role);
            }
            if (name != null) {
                config.setName(name);
            }
            if (baseUrl != null) {
                config.setBaseUrl(baseUrl);
            }
            if (model != null) {
                config.setModel(model);
            }
            if (token != null) {
                config.setToken(token);
            }
            if (thinkingBudget != null) {
                config.setThinkingBudget(thinkingBudget);
            }
            if (maxTokens != null) {
                config.setMaxTokens(maxTokens);
            }
            if (enabled != null) {
                config.setEnabled(enabled);
            }
            return modelConfigRepository.saveAndFlush(config);
        });
    }

    /**
     * 部分更新（Python admin_model.py update_model + db.py update_model 的 Map 形态移植）。
     * 支持的键（snake_case，与请求体契约一致）：name / base_url / model / token / role /
     * thinking_budget / max_tokens / enabled；未知键忽略（对齐 pydantic 默认 extra=ignore）。
     * 键缺省或值为 null = 不改（对齐 Python「payload.x is not None 才 UPDATE」）；
     * token ""=清除、有值=更新；role 改为 main/impression 时同 role 全量行（不论 enabled）批量降级 standby
     * （Python db.py update_model 同款 UPDATE ... WHERE role=? AND id<>?）。
     *
     * @param id id
     * @param patch patch
     * @return 更新后的行；id 不存在返回 {@link Optional#empty()}（调用方转 404）
     * @throws IllegalArgumentException 值类型不合法（Python 由 pydantic 422 拒绝，这里交调用方转 400）
     * @throws org.springframework.dao.DataIntegrityViolationException name UNIQUE 冲突（advice 转 409）
     */
    @Transactional
    public Optional<ModelConfig> updateModel(Integer id, Map<String, Object> patch) {
        return modelConfigRepository.findById(id).map(config -> {
            if (patch == null || patch.isEmpty()) {
                return config;
            }
            Optional<String> role = asString(patch, "role");

            // role 改为 main/impression：先批量降级同 role 现任行（Python db.py UPDATE ... WHERE role=? AND id<>?）
            role.filter(r -> "main".equals(r) || "impression".equals(r))
                    .ifPresent(r -> demoteSameRole(r, id));
            role.ifPresent(config::setRole);
            asString(patch, "name").ifPresent(config::setName);
            asString(patch, "base_url").ifPresent(config::setBaseUrl);
            asString(patch, "model").ifPresent(config::setModel);
            /**
             * deleteModel.
             *
             * @param patch patch
             */
            asString(patch, "token").ifPresent(config::setToken);
            asInt(patch, "thinking_budget").ifPresent(v -> config.setThinkingBudget(v));
            asInt(patch, "max_tokens").ifPresent(v -> config.setMaxTokens(v));
            asBoolean(patch, "enabled").ifPresent(config::setEnabled);

            // saveAndFlush：UNIQUE(name) 冲突必须在事务方法内当场翻译成 DataIntegrityViolationException
            // （延迟到提交时抛出会绕过调用点的异常语义）
            return modelConfigRepository.saveAndFlush(config);
        });
    }

    /**
     * deleteModel.
     *
     * @param id id
     * @return result
     */
    @Transactional
    public boolean deleteModel(Integer id) {
        if (!modelConfigRepository.existsById(id)) {
            return false;
        }
        modelConfigRepository.deleteById(id);
        return true;
    }

    /**
     * Python db.py 同款批量降级：{@code UPDATE models SET role='standby', updated_at=? WHERE role=?}
     * （update 场景加 {@code AND id<>?}），<b>无 enabled 过滤</b>——disabled 的现任行也必须降级，
     * 否则「停用 A → 新建同 role B → 重新启用 A」会出现两条 enabled 同 role 行：
     * ModelRegistry.firstEnabled 选中旧行、管理页出现两个同 role 徽章，且单行派生查询命中 2 行抛
     * IncorrectResultSizeDataAccessException → 管理写操作持续 500。updatedAt 由 @PreUpdate 刷新。
     *
     * @param excludeId 排除的行 id（update 场景 = 目标行自身）；add 场景传 null
     * @param role role
     */
    private void demoteSameRole(String role, Integer excludeId) {
        for (ModelConfig incumbent : modelConfigRepository.findByRole(role)) {
            if (excludeId != null && excludeId.equals(incumbent.getId())) {
                continue;
            }
            incumbent.setRole("standby");
            modelConfigRepository.save(incumbent);
        }
    }

    // ---------- Map patch 取值助手（缺键/null → Optional.empty() = 不改；类型不合法 → IllegalArgumentException） ----------

    static Optional<String> asString(Map<String, Object> patch, String key) {
        Object v = patch.get(key);
        if (v == null) {
            return Optional.empty();
        }
        if (v instanceof String s) {
            return Optional.of(s);
        }
        throw new IllegalArgumentException("字段类型不合法：" + key);
    }

    static Optional<Boolean> asBoolean(Map<String, Object> patch, String key) {
        Object v = patch.get(key);
        if (v == null) {
            return Optional.empty();
        }
        if (v instanceof Boolean b) {
            return Optional.of(b);
        }
        throw new IllegalArgumentException("字段类型不合法：" + key);
    }

    /**
     * 对齐 pydantic lax 模式：数字与纯数字字符串均可转 int（OptionalInt：原始 int 装箱更少）
     */
    static OptionalInt asInt(Map<String, Object> patch, String key) {
        Object v = patch.get(key);
        if (v == null) {
            return OptionalInt.empty();
        }
        if (v instanceof Number n) {
            return OptionalInt.of(n.intValue());
        }
        if (v instanceof String s) {
            try {
                return OptionalInt.of(Integer.parseInt(s.trim()));
            } catch (NumberFormatException ignored) {
                // fall through 统一抛类型不合法
            }
        }
        throw new IllegalArgumentException("字段类型不合法：" + key);
    }
}
