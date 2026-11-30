/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.model;

import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 模型配置启动种子 — 库无默认 LLM 且环境变量已配 key 时，自动用 env 建一条默认配置。
 * 
 * <p>背景：lead-agent 的 LLM 网关分两路——意图识别（LlmClient，env fallback）与
 * 子 Agent 代理（/api/llm/chat，只认 DB 的 model_config）。本地 H2 内存库重启即清空，
 * 若不种子化，子 Agent 调用 LLM 会报"无可用模型配置"。此种子把 env 提升为 DB 默认记录，
 * 一次配置两边都通。
 * 
 * <p>幂等：仅当库中无 default active LLM 且 env api-key 非空时创建；已有配置（管理后台
 * 建的）不覆盖。apiKey AES 加密入库，与 /admin/models 一致。
 *
 * @since v1.0.0
 */
@Component
public class ModelConfigSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ModelConfigSeeder.class);

    private final ModelConfigRepository repo;
    private final AesUtil aes;

    @Value("${agent.llm.provider:openai}")
    private String provider;
    @Value("${agent.llm.api-key:${API_KEY:}}")
    private String apiKey;
    @Value("${agent.llm.api-base:}")
    private String apiBase;
    @Value("${agent.llm.model:demo-model-a}")
    private String model;

    public ModelConfigSeeder(ModelConfigRepository repo, AesUtil aes) {
        this.repo = repo;
        this.aes = aes;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<ModelConfigEntity> defaults = repo.findDefaultActiveLlm();
            if (!defaults.isEmpty()) {
                log.info("ModelConfigSeeder: DB already has default LLM config ({}), skip seeding",
                    defaults.get(0).getModel());
                return;
            }
            if (apiKey == null || apiKey.isBlank()) {
                log.info("ModelConfigSeeder: API_KEY not configured, skip seeding (sub-agents calling LLM require "
                        + "model config in admin console)");
                return;
            }
            ModelConfigEntity m = new ModelConfigEntity();
            m.setId("m_env_default");
            m.setName("Env Default LLM");
            m.setProvider(provider);
            m.setModel(model);
            m.setApiBase(apiBase);
            m.setApiKeyEncrypted(aes.encrypt(apiKey));
            m.setCategory("llm");
            m.setDefault(true);
            m.setStatus("active");
            repo.save(m);
            log.info("ModelConfigSeeder: seeded default LLM config from env vars: {} (apiBase={})", model, apiBase);
        } catch (DataAccessException e) {
            // 边界兜底：配置查询/落库失败，启动种子失败不阻断启动（AES 加密自身已降级不抛）
            log.warn("ModelConfigSeeder failed (does not block startup): {}", e.getMessage());
        }
    }
}
