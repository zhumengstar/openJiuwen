/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.registry;

import com.openjiuwen.core.foundation.llm.Model;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.repository.ModelConfigRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 模型注册表：main（主对话，开 thinking）/ impression（初印象，低思考档）两个 Model 实例的
 * 热更新持有者（移植 Python backend/app/agent/runtime.py 的 AgentRuntime._load_models /
 * reload_model 回落链）。
 *
 * <p>加载优先级（对齐 Python _load_models）：
 * <ol>
 * <li>models 表 role=main 且 enabled 的首行（按 id 升序）→ 主模型；
 * role=impression 且 enabled 的首行 → 初印象模型；impression 行缺失 → 复用 main 实例
 * （Python 同语义：可用，但首字延迟随主模型 thinking 而定）；</li>
 * <li>表空或无 enabled 的 main 行 → 回落 WealthpilotProperties.Llm（env/.env，
 * Python 对应 Settings 的 llm_* 字段；impression 用 llm.impression-model）。</li>
 * </ol>
 * Python 回落链中间还有一层旧 app_config llm_* KV 覆盖（runtime.py get_all_config），
 * 属历史迁移路径；Java 版首启即由 StartupDataSeeder 把 env seed 进 models 表，
 * 该层按计划省略（Phase 2 任务口径：表空直接回落 properties）。</p>
 *
 * <p>快照为 volatile 不可变 record，读路径（main()/impression()）无锁；
 * reload() 在管理页改模型后由 runtime 调用（Phase 3 接线）。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class ModelRegistry {
    private final ModelConfigRepository modelConfigRepository;
    private final WealthpilotProperties properties;
    private final ModelFactory modelFactory;

    /**
     * 不可变快照：一次性发布两个 Model 实例，读路径无锁
     */
    private volatile Snapshot snapshot;

    record Snapshot(Model main, Model impression) {
    }

    public ModelRegistry(ModelConfigRepository modelConfigRepository,
                         WealthpilotProperties properties,
                         ModelFactory modelFactory) {
        this.modelConfigRepository = modelConfigRepository;
        this.properties = properties;
        this.modelFactory = modelFactory;
    }

    /**
     * 重建快照（models 表 → 回落 properties）；管理页写模型后调用。
     */
    public synchronized void reload() {
        List<ModelConfig> rows = modelConfigRepository.findByOrderByIdAsc();
        ModelConfig mainRow = firstEnabled(rows, "main");
        ModelConfig impressionRow = firstEnabled(rows, "impression");

        Model main;
        Model impression;
        if (mainRow != null) {
            main = buildFromRow(mainRow, true);
            if (impressionRow != null) {
                impression = buildFromRow(impressionRow, false);
            } else {
                // Python runtime.py _load_models：未配置初印象模型 → 复用主模型实例
                impression = main;
            }
            log.info("ModelRegistry reloaded from models table: main={} impression={}",
                    mainRow.getModel(), impressionRow != null ? impressionRow.getModel() : "(复用 main)");
        } else {
            // Python runtime.py _load_models 回落链：models 表无 enabled 主对话行 → Settings（env）
            WealthpilotProperties.Llm llm = properties.getLlm();
            main = modelFactory.build(llm.getBaseUrl(), llm.getToken(), llm.getModel(),
                    llm.getThinkingBudget(), llm.getMaxTokens(), true);
            impression = modelFactory.build(llm.getBaseUrl(), llm.getToken(), llm.getImpressionModel(),
                    llm.getThinkingBudget(), llm.getMaxTokens(), false);
            log.info("ModelRegistry fell back to wealthpilot.llm.*: main={} impression={}",
                    llm.getModel(), llm.getImpressionModel());
        }
        snapshot = new Snapshot(main, impression);
    }

    /**
     * 主对话模型（开 thinking）。首次访问惰性加载（seed 在 CommandLineRunner，晚于 bean 构造）。
     *
     * @return result
     */
    public Model main() {
        return current().main();
    }

    /**
     * 初印象模型（低思考档，首字 ~2s；未配置时复用 main）。
     *
     * @return result
     */
    public Model impression() {
        return current().impression();
    }

    private Snapshot current() {
        Snapshot s = snapshot;
        if (s == null) {
            synchronized (this) {
                s = snapshot;
                if (s == null) {
                    reload();
                    s = snapshot;
                }
            }
        }
        return s;
    }

    private Model buildFromRow(ModelConfig row, boolean thinking) {
        // Python runtime.py _row_settings：int(row["thinking_budget"] or 1024) / or 8192
        //（`or` 语义：null 与 0 都回落默认值）
        int budget = orDefault(row.getThinkingBudget(), 1024);
        int maxTokens = orDefault(row.getMaxTokens(), 8192);
        return modelFactory.build(row.getBaseUrl(), row.getToken(), row.getModel(),
                budget, maxTokens, thinking);
    }

    /**
     * Python `value or default` 语义：null / 0 / 负数都视为未配置
     *
     * @param value value
     * @param fallback fallback
     * @return result
     */
    private static int orDefault(Integer value, int fallback) {
        return (value == null || value <= 0) ? fallback : value;
    }

    /**
     * Python: next((r for r in rows if r["role"] == role and r["enabled"]), None)，rows 按 id 升序
     *
     * @param rows rows
     * @param role role
     * @return result
     */
    private static ModelConfig firstEnabled(List<ModelConfig> rows, String role) {
        return rows.stream()
                .filter(r -> role.equals(r.getRole()) && Boolean.TRUE.equals(r.getEnabled()))
                .findFirst()
                .orElse(null);
    }
}
