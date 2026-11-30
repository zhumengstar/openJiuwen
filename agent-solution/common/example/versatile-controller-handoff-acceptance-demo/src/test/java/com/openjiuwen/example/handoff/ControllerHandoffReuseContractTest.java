/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.handoff;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.agentfw.IntentAgentResolver;
import com.openjiuwen.service.adapters.versatile.agentfw.VersatileHttpClient;
import com.openjiuwen.service.adapters.versatile.agentfw.VersatileRequestExtractor;
import com.openjiuwen.service.adapters.versatile.agentfw.VersatileResponseExtractor;
import com.openjiuwen.service.adapters.versatile.controller.handoff.ControllerHandoffAgentHandler;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.ControllerHandoffHandlerAutoConfiguration;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

/**
 * 基线复用契约验收（设计文档 §7.4 第 1 分组）：新模块对 FEAT-002 基线
 * {@code agent-service-adapters-versatile} 的唯一变更必须是「可见性放大」——
 * 四个包级私有复用类（{@code VersatileHttpClient} / {@code VersatileRequestExtractor} /
 * {@code VersatileResponseExtractor} / {@code IntentAgentResolver}）及其构造器、公共
 * 方法改为 {@code public}，行为/配置/装配不变。并断言 {@code enabled=true} 时同实例
 * 仅注册一个 {@link AgentHandler}（顺序敏感槽位，不被运行时占位 Holder 抢占）。
 *
 * @since 2026-08-25
 */
class ControllerHandoffReuseContractTest {
    private static final List<Class<?>> REUSED_CLASSES = List.of(
            VersatileHttpClient.class,
            VersatileRequestExtractor.class,
            VersatileResponseExtractor.class,
            IntentAgentResolver.class);

    @Test
    void baselineReuseClassesArePublic() {
        for (Class<?> cls : REUSED_CLASSES) {
            assertThat(Modifier.isPublic(cls.getModifiers()))
                    .as("%s 应为 public（可见性放大契约：基线侧仅包级私有 → public）",
                            cls.getSimpleName())
                    .isTrue();
        }
    }

    @Test
    void baselineConstructorsArePublic() {
        for (Class<?> cls : REUSED_CLASSES) {
            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                assertThat(Modifier.isPublic(ctor.getModifiers()))
                        .as("%s 构造器 %s 应为 public", cls.getSimpleName(), ctor.toGenericString())
                        .isTrue();
            }
        }
    }

    @Test
    void baselinePublicApiMethodsStayPublic() {
        // 新模块跨包复用所依赖的关键公共 API，必须保持 public（可见性放大契约）
        assertPublic(VersatileHttpClient.class, "postStream");
        assertPublic(VersatileRequestExtractor.class, "extract");
        assertPublic(VersatileResponseExtractor.class, "consumeLine");
        assertPublic(VersatileResponseExtractor.class, "finish");
        assertPublic(IntentAgentResolver.class, "resolve");
    }

    private static void assertPublic(Class<?> cls, String methodName) {
        boolean found = false;
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(methodName)) {
                found = true;
                assertThat(Modifier.isPublic(m.getModifiers()))
                        .as("%s.%s 应为 public", cls.getSimpleName(), methodName)
                        .isTrue();
            }
        }
        assertThat(found).as("%s.%s 应存在", cls.getSimpleName(), methodName).isTrue();
    }

    @Test
    void singleAgentHandlerRegisteredWhenEnabled() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ControllerHandoffHandlerAutoConfiguration.class))
                .withPropertyValues(
                        "openjiuwen.service.versatile.handoff.enabled=true",
                        "openjiuwen.service.versatile.handoff.classify.field-path=/data/code",
                        "openjiuwen.service.versatile.handoff.classify.field-value=14000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentHandler.class);
                    assertThat(context.getBean(AgentHandler.class))
                            .isInstanceOf(ControllerHandoffAgentHandler.class);
                });
    }
}