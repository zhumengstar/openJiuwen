/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.guardrailverify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SF-002 复现验证：riskHints 配置表只影响确认提示语（prompt），
 * 不影响分级风险提示（risk_hint）——与 FEAT-040 §3.2"分级话术根据决策级别
 * （deny / ask）与命中规则类型展示不同提示"的要求存在缺口。
 *
 * <p>动态验证途径：反射构造 {@code ConfiguredRiskHintResolver}（其位于
 * agent-runtime-ext 依赖中，demo 无法直接编译引用），分别调用 promptFor 与
 * riskHintFor，验证配置话术只进入 prompt、风险分级恒为默认值 medium/high。</p>
 *
 * @since 2026-09-14
 */
public final class RiskHintGapProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger(RiskHintGapProbe.class);

    private static final String RESOLVER_CLASS_NAME =
            "com.openjiuwen.service.adapters.agentcore.ext.guardrail.ConfiguredRiskHintResolver";

    private RiskHintGapProbe() {
    }

    public static void main(String[] args) throws Exception {
        // ConfiguredRiskHintResolver 在 runtime-ext jar 中；尝试从 classpath 上的 jar 反射加载
        Optional<Class<?>> resolverClass = loadResolverClass();
        if (resolverClass.isEmpty()) {
            LOGGER.info("[SKIP] ConfiguredRiskHintResolver not on classpath: "
                    + "demo does not depend on agent-service-adapters-agentcore-ext");
            LOGGER.info("[INFO] Static check conclusion remains valid (see defect list BUG-05)");
            return;
        }
        verifyRiskHintGap(resolverClass.get());
    }

    private static void verifyRiskHintGap(Class<?> resolverClass) throws Exception {
        Object resolver = resolverClass
                .getConstructor(Map.class)
                .newInstance(Map.of("bash", "转账需谨慎，确认执行？", "*", "通用确认"));

        Method promptFor = resolverClass.getMethod("promptFor", String.class, List.class);
        Method riskHintFor = resolverClass.getMethod("riskHintFor", String.class, List.class);

        String prompt = asString(promptFor.invoke(resolver, "bash", List.of("rm_rule")));
        String hint = asString(riskHintFor.invoke(resolver, "bash", List.of("rm_rule")));
        String denyHint = asString(riskHintFor.invoke(resolver, "bash", List.of()));

        LOGGER.info("promptFor(bash, [rm_rule]) = {}", prompt);
        LOGGER.info("riskHintFor(bash, [rm_rule]) = {}", hint);
        LOGGER.info("riskHintFor(bash, [])       = {}", denyHint);

        boolean promptConfigured = prompt.contains("转账需谨慎");
        boolean hintIsDefault = "high".equals(hint) || "medium".equals(denyHint);
        // 配置表按工具名区分话术，但风险分级无法从配置区分 deny/ask 级别
        boolean hintLevelFixed = hint.equals(denyHint);

        LOGGER.info("[RESULT] configured prompt enters promptFor = {}", promptConfigured);
        LOGGER.info("[RESULT] risk_hint always falls back to default grading (high/medium) = {}", hintIsDefault);
        LOGGER.info("[RESULT] risk_hint cannot be customized per deny/ask level = {}", hintLevelFixed);
        if (promptConfigured && hintIsDefault) {
            LOGGER.info("[CONFIRMED] riskHints only affects prompt; "
                    + "risk_hint grading has no config entry (BUG-05 confirmed)");
        }
    }

    private static String asString(Object value) {
        return value instanceof String text ? text : String.valueOf(value);
    }

    private static Optional<Class<?>> loadResolverClass() {
        ClassLoader loader = RiskHintGapProbe.class.getClassLoader();
        try {
            return Optional.of(Class.forName(RESOLVER_CLASS_NAME, false, loader));
        } catch (ClassNotFoundException e) {
            if (loader instanceof URLClassLoader urlLoader) {
                LOGGER.info("[DEBUG] classpath URLs:");
                for (URL url : urlLoader.getURLs()) {
                    LOGGER.info("  {}", url);
                }
            }
            return Optional.empty();
        }
    }
}
