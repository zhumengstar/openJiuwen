/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 溯源/可解释性/AML 端点路由契约锁（2026-09-25 通用面去 EDD 遗留命名）。
 *
 * <p>纯反射断言三组 Spring 映射注解，零 Spring 上下文/零 MockMvc（lead 无该基建）：
 * <ul>
 *   <li>{@code CitationController}：{@code GET /api/citations/{ticketNo}}——通用四源溯源
 *       （EDD/尽调/IVR 共用；路径自 EDD 场景遗留名硬切而来，不留别名）；</li>
 *   <li>{@code ExplainabilityController}：{@code GET /api/explainability/{ticketNo}}——通用
 *       事后反查（同轮硬切，不留别名）；</li>
 *   <li>{@code AmlHitsController}：{@code GET /api/edd/aml-hits/{ticketNo}}——EDD 场景私有，
 *       <b>有意保持 {@code /api/edd} 前缀</b>（此后该前缀专指 EDD 私有端点），锁住 KEEP 决定。</li>
 * </ul>
 * 类名用 {@link Class#forName(String)} 字符串解析：端点契约对「类被移动/改名」敏感，
 * 这正是本锁要咬住的重命名面——IDE 重构绕不过字符串，改路径/挪包必先红这里。
 */
class ApiPathContractTest {
    @Test
    void citationsEndpointIsDeEdded() throws Exception {
        assertRoute("com.openjiuwen.lead.admin.citation.CitationController",
                "citations", "/api/citations", "/{ticketNo}");
    }

    @Test
    void explainabilityEndpointIsDeEdded() throws Exception {
        assertRoute("com.openjiuwen.lead.admin.explainability.ExplainabilityController",
                "explainability", "/api/explainability", "/{ticketNo}");
    }

    @Test
    void amlHitsKeepsEddPrefixAsEddPrivateEndpoint() throws Exception {
        assertRoute("com.openjiuwen.lead.admin.aml.AmlHitsController",
                "amlHits", "/api/edd", "/aml-hits/{ticketNo}");
    }

    private static void assertRoute(String controllerFqn, String methodName,
                                    String classPath, String methodPath) throws Exception {
        Class<?> ctrl = Class.forName(controllerFqn);
        RequestMapping rm = ctrl.getAnnotation(RequestMapping.class);
        assertNotNull(rm, controllerFqn + " 缺类级 @RequestMapping");
        assertArrayEquals(new String[]{classPath}, rm.value(),
                controllerFqn + " 类级路径契约被破坏");

        Method handler = null;
        for (Method m : ctrl.getDeclaredMethods()) {
            if (m.getName().equals(methodName)) {
                handler = m;
                break;
            }
        }
        assertNotNull(handler, controllerFqn + " 缺方法 " + methodName);
        GetMapping gm = handler.getAnnotation(GetMapping.class);
        assertNotNull(gm, controllerFqn + "." + methodName + " 缺 @GetMapping");
        assertArrayEquals(new String[]{methodPath}, gm.value(),
                controllerFqn + "." + methodName + " 方法级路径契约被破坏");
    }
}
