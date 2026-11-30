/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.example.secondary.library.AgentAFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

/**
 * Verifies original library capabilities and customer rail, tool and skill additions.
 *
 * @since 0.1.2
 */
class CustomerExtensionsTest {
    @TempDir
    Path workspace;

    @Test
    void customerAddsRealSkillReaderWithoutChangingLibraryCapabilities() throws Exception {
        var factory = new AgentAFactory("unused-unit-test-key", "https://example.invalid", "unused-model", workspace);
        var agent = factory.create();
        String id = agent.getCard().getId();
        try {
            agent.ensureInitialized();
            new CustomerExtensions().customerCapabilities().customize("agent-a", agent);
            assertThat(agent.getAgent().getAgentCallbackManager().hasHooks(AgentCallbackEvent.BEFORE_MODEL_CALL))
                    .isTrue();
            var price = assertInstanceOf(Tool.class, Runner.resourceMgr().getTool(id + "-lookup-price"));
            assertThat(price.invoke(Map.of("sku", "DEMO-001"), Map.of()))
                    .isEqualTo(Map.of("sku", "DEMO-001", "list_price", 120));
            var reader = assertInstanceOf(Tool.class, Runner.resourceMgr().getTool(id + ".skill_tool"));
            assertThat(reader.invoke(Map.of("skill_name", "customer-quote"), Map.of()).toString())
                    .contains("LIBEXT-SKILL-7C").contains("20%");
            var discount = assertInstanceOf(Tool.class, Runner.resourceMgr().getTool(id + "-customer-discount"));
            assertThat(discount.invoke(Map.of("list_price", 120, "discount_percent", 20,
                    "rule_code", "LIBEXT-SKILL-7C"), Map.of()))
                    .isEqualTo(Map.of("list_price", 120.0, "discount_percent", 20.0,
                            "final_price", 96.0, "rule_code", "LIBEXT-SKILL-7C"));
            assertThat(discount.invoke(Map.of("list_price", 0.01, "discount_percent", 10,
                    "rule_code", "LIBEXT-SKILL-7C"), Map.of()))
                    .isEqualTo(Map.of("list_price", 0.01, "discount_percent", 10.0,
                            "final_price", 0.009, "rule_code", "LIBEXT-SKILL-7C"));
        } finally {
            factory.destroy(agent);
        }
        assertThat(Runner.resourceMgr().getTool(id + ".skill_tool")).isNull();
        assertThat(Runner.resourceMgr().getTool(id + "-lookup-price")).isNull();
        assertThat(Runner.resourceMgr().getTool(id + "-customer-discount")).isNull();
    }
}
