/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.handoff;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.controller.handoff.HandoffClassification;
import com.openjiuwen.service.adapters.versatile.controller.handoff.HandoffTargetResolver;
import com.openjiuwen.service.adapters.versatile.controller.handoff.IntentHandoff;
import com.openjiuwen.service.adapters.versatile.controller.handoff.IntentHandoffClassifier;
import com.openjiuwen.service.adapters.versatile.controller.handoff.ResolvedTarget;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.ControllerHandoffHandlerAutoConfiguration;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.ControllerHandoffProperties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;
import java.util.Map;

/**
 * 配置外置驱动验收（设计文档 §7.4 第 5 分组）：识别路径/识别值/映射关系均为部署配置，
 * 不硬编码控制器报文——切换配置后行为随之变化；{@code handoff.enabled=true} 但必需识别
 * 配置未配全（或仅 event-type）时启动失败（case 1）；{@code resolution-priority} 调整后
 * 三选一解析统计随之收敛。
 *
 * @since 2026-08-25
 */
class ControllerHandoffConfigTest {
    /**
     * 字段映射与识别值 14000 的完整配置（classify + fields 全设）。
     *
     * @param fieldValue
     *            识别字段的命中值（如 {@code 14000}）
     * @return 完整 handoff 配置
     */
    private ControllerHandoffProperties props(String fieldValue) {
        ControllerHandoffProperties p = new ControllerHandoffProperties();
        ControllerHandoffProperties.Classify c = new ControllerHandoffProperties.Classify();
        c.setFieldPath("/data/code");
        c.setFieldValue(List.of(fieldValue));
        p.setClassify(c);
        ControllerHandoffProperties.Fields f = p.getFields();
        f.setHandoffType("/data/handoff_type");
        f.setIntentId("/data/intent_id");
        f.setBusinessDomain("/data/domain");
        f.setTargetAgentId("/data/target_agent/id");
        return p;
    }

    @Test
    void classificationIsDrivenByConfigNotHardcoded() {
        String line = "{\"data\":{\"code\":14000,\"intent_id\":\"intent_flight\","
                + "\"domain\":\"flight\",\"target_agent\":{\"id\":\"agent_card_flight\"}}}";

        // 识别值命中 14000 → HANDOFF
        HandoffClassification hit = new IntentHandoffClassifier(props("14000")).classify(line);
        assertThat(hit.outcome()).as("识别值 14000 命中时应判为 HANDOFF")
                .isEqualTo(HandoffClassification.Outcome.HANDOFF);

        // 换识别值 99999 → 同样报文不再命中（不硬编码任何报文结构/取值）
        HandoffClassification miss = new IntentHandoffClassifier(props("99999")).classify(line);
        assertThat(miss.outcome()).as("识别值 99999 与报文 14000 不符时应判为 NOT_HANDOFF")
                .isEqualTo(HandoffClassification.Outcome.NOT_HANDOFF);
    }

    @Test
    void resolutionPriorityConvergesToConfiguredSources() {
        ControllerHandoffProperties p = props("14000");
        p.getTarget().setIntentMapping(Map.of("intent_flight", "agent_card_flight"));
        p.getTarget().setDomainMapping(Map.of("flight", "agent_card_domain_flight"));
        p.getTarget().setAllowedAgents(List.of(
                "agent_card_direct", "agent_card_flight", "agent_card_domain_flight"));

        // 同一转调行同时携带 direct / intent / domain 三个候选
        IntentHandoff handoff = new IntentHandoff("L1_TO_L2", "intent_flight", "flight",
                "agent_card_direct", null, "{}");

        // 默认 priority [direct, intent, domain] → direct 优先
        HandoffTargetResolver directFirst = new HandoffTargetResolver(p);
        assertThat(directFirst.resolve(handoff).source())
                .as("默认优先级下 direct 优先").isEqualTo(ResolvedTarget.ResolutionSource.DIRECT);

        // 调整为 [intent, domain, direct] → intent 优先
        p.getTarget().setResolutionPriority(List.of("intent", "domain", "direct"));
        assertThat(new HandoffTargetResolver(p).resolve(handoff).source())
                .as("priority=intent 首位时 intent 优先").isEqualTo(ResolvedTarget.ResolutionSource.INTENT_MAPPING);

        // 调整为 [domain] → domain 唯一来源
        p.getTarget().setResolutionPriority(List.of("domain"));
        assertThat(new HandoffTargetResolver(p).resolve(handoff).source())
                .as("priority=domain 唯一时 domain 来源").isEqualTo(ResolvedTarget.ResolutionSource.DOMAIN_MAPPING);
    }

    @Test
    void startupFailsWhenIdentificationIncomplete() {
        // case 1：enabled=true 但未配置任何识别条件 → 启动失败（afterPropertiesSet 校验）
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ControllerHandoffHandlerAutoConfiguration.class))
                .withPropertyValues("openjiuwen.service.versatile.handoff.enabled=true")
                .run(context -> assertThat(context).as("缺 classify 识别条件时启动应失败").hasFailed());
    }

    @Test
    void startupFailsWhenOnlyEventTypeConfigured() {
        // case 1 变体：仅 event-type 不构成完整识别条件 → 启动失败
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ControllerHandoffHandlerAutoConfiguration.class))
                .withPropertyValues(
                        "openjiuwen.service.versatile.handoff.enabled=true",
                        "openjiuwen.service.versatile.handoff.classify.event-type=controller_message")
                .run(context -> assertThat(context).as("仅 event-type 时启动应失败").hasFailed());
    }
}