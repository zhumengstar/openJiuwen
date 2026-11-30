/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.library;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Creates independent Agent A instances with the library's original business capabilities.
 *
 * @since 0.1.2
 */
public final class AgentAFactory implements AgentFactory {
    private static final Logger LOG = LoggerFactory.getLogger(AgentAFactory.class);

    private final String apiKey;
    private final String apiBase;
    private final String model;
    private final Path workspaceRoot;

    public AgentAFactory(String apiKey, String apiBase, String model, Path workspaceRoot) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("demo.agent-a.api-key must be configured");
        }
        this.apiKey = apiKey;
        this.apiBase = apiBase;
        this.model = model;
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
    }

    @Override
    public DeepAgent create() {
        String instanceId = "agent-a-" + UUID.randomUUID();
        Path workspacePath = workspaceRoot.resolve(instanceId);
        ToolCard priceCard = ToolCard.builder().id(instanceId + "-lookup-price").name("lookup_price")
                .description("查询商品的原始价格。演示商品 SKU 为 DEMO-001。")
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("sku", Map.of("type", "string")), "required", List.of("sku")))
                .build();
        LocalFunction priceTool = new LocalFunction(priceCard, inputs -> {
            if (!"DEMO-001".equals(inputs.get("sku"))) {
                throw new IllegalArgumentException("Unknown SKU");
            }
            LOG.info("DEMO event=base-tool instance={} sku=DEMO-001 price=120", instanceId);
            return Map.of("sku", "DEMO-001", "list_price", 120);
        });
        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt("You are Agent A, a product assistant. Use tools for facts and calculations. "
                        + "When skills are available, read the relevant SKILL.md using the file-reading tool "
                        + "and follow its workflow before answering. Never invent a tool result or a rule code.")
                .model(Map.of("model", model, "temperature", 0.0))
                .backend(Map.of("provider", "OpenAI", "api_key", apiKey, "api_base", apiBase,
                        "verify_ssl", true, "timeout", 120))
                .workspacePath(workspacePath.toString()).maxIterations(12).enableTaskLoop(true)
                .tools(List.of(priceTool)).rails(List.of(new BasePriceAuditRail(instanceId))).build();
        var card = AgentCard.builder().id(instanceId).name("AgentA").description("Product assistant").build();
        var workspace = Workspace.builder().rootPath(workspacePath.toString()).language("zh-CN").build();
        DeepAgent agent = new DeepAgent(card, config, workspace);
        LOG.info("DEMO event=instance-created instance={}", instanceId);
        return agent;
    }

    @Override
    public void destroy(Object agent) {
        Objects.requireNonNull(agent, "agent");
        if (!(agent instanceof DeepAgent deepAgent)) {
            throw new ClassCastException("Agent A factory can only destroy DeepAgent instances");
        }
        deepAgent.destroy();
        LOG.info("DEMO event=instance-destroyed instance={}", deepAgent.getCard().getId());
    }
}
