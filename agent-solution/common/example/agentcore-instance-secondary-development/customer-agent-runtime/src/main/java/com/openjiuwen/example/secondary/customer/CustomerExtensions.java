/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.customer;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.example.secondary.library.AgentAConfiguration;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Customer additions; the imported business library is unchanged.
 *
 * @since 0.1.2
 */
@Configuration(proxyBeanMethods = false)
public class CustomerExtensions {
    private static final Logger LOG = LoggerFactory.getLogger(CustomerExtensions.class);

    @Bean
    AgentInstanceCustomizer customerCapabilities() {
        return (agentId, actualAgent) -> {
            if (!AgentAConfiguration.BUSINESS_ID.equals(agentId)) {
                return;
            }
            if (!(actualAgent instanceof DeepAgent deepAgent)) {
                throw new IllegalArgumentException("Customer capabilities require DeepAgent");
            }
            String instanceId = deepAgent.getCard().getId();
            Path skillsRoot = materializeSkill(deepAgent);
            deepAgent.getAgent().registerRail(new CustomerAuditRail(deepAgent, skillsRoot));
            deepAgent.registerHarnessTool(discountTool(instanceId));
            LOG.info("DEMO event=customized business={} instance={}", agentId, instanceId);
        };
    }

    private static LocalFunction discountTool(String instanceId) {
        ToolCard card = ToolCard.builder().id(instanceId + "-customer-discount").name("apply_customer_discount")
                .description("根据已读取的客户报价 Skill 中的折扣比例和 rule_code，计算实际报价。")
                .inputParams(Map.of("type", "object", "properties", Map.of(
                        "list_price", Map.of("type", "number"),
                        "discount_percent", Map.of("type", "number"),
                        "rule_code", Map.of("type", "string")),
                        "required", List.of("list_price", "discount_percent", "rule_code")))
                .build();
        return new LocalFunction(card, inputs -> {
            if (!"LIBEXT-SKILL-7C".equals(inputs.get("rule_code"))) {
                throw new IllegalArgumentException("Read customer-quote/SKILL.md for the correct rule_code");
            }
            double price = numericInput(inputs.get("list_price"));
            double percent = numericInput(inputs.get("discount_percent"));
            if (!Double.isFinite(price) || price < 0 || !Double.isFinite(percent) || percent < 0 || percent > 100) {
                throw new IllegalArgumentException("Invalid price or discount");
            }
            BigDecimal percentBase = BigDecimal.valueOf(100);
            double result = BigDecimal.valueOf(price)
                    .multiply(percentBase.subtract(BigDecimal.valueOf(percent)))
                    .divide(percentBase).doubleValue();
            LOG.info("DEMO event=customer-tool instance={} list_price={} discount_percent={} "
                            + "final_price={} rule_code={}",
                    instanceId, price, percent, result, inputs.get("rule_code"));
            return Map.of("list_price", price, "discount_percent", percent,
                    "final_price", result, "rule_code", inputs.get("rule_code"));
        });
    }

    private static double numericInput(Object value) {
        Objects.requireNonNull(value, "numeric tool input");
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        throw new ClassCastException("Tool input must be a number");
    }

    private static Path materializeSkill(DeepAgent deepAgent) {
        Path directory = deepAgent.getWorkspace().root().resolve("skills/customer-quote");
        try {
            Files.createDirectories(directory);
            try (var input = new ClassPathResource("skills/customer-quote/SKILL.md").getInputStream()) {
                Files.copy(input, directory.resolve("SKILL.md"));
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot materialize customer skill", failure);
        }
        return directory.getParent();
    }
}
