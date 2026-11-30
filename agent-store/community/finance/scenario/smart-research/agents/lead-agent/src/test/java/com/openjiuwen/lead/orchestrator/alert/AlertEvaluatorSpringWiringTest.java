/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Spring 装配冒烟测试 —— 治「测试形状≠运行时形状」。
 *
 * <p>背景（live 实证 2026-10-08 23:56）：!837 防抖给 AlertEvaluator 加了第二个（包级）构造器后，
 * Spring 对「多构造器且无 @Autowired」的 bean 不回落任选、只找无参默认构造器——没有即
 * BeanInstantiationException，lead 启动失败，被部署健康检查自动回滚。plain JUnit 不建
 * Spring 上下文，全量测试全绿也拦不住这个洞。
 */
class AlertEvaluatorSpringWiringTest {
    @Configuration
    static class WiringConfig {
        @Bean
        AlertNotifier noopNotifier() {
            return new AlertNotifier() {
                @Override
                public void notify(Alert alert) { }

                @Override
                public boolean isEnabled() {
                    return true;
                }
            };
        }
    }

    @Test
    void springContextStartsWithAlertEvaluator() {
        assertDoesNotThrow(() -> {
            try (AnnotationConfigApplicationContext ctx =
                        new AnnotationConfigApplicationContext(WiringConfig.class, AlertEvaluator.class)) {
                assertNotNull(ctx.getBean(AlertEvaluator.class));
            }
        });
    }
}
