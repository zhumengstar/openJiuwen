/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * FallbackHandler — 兜底处理（框架方案 §5.4）。
 * 
 * <p>兜底话术外置到 {@code fallback-messages.yml}（classpath），按场景配置，支持变量替换：
 * {@code {estimated_wait}} {@code {capability}} {@code {agent_name}} {@code {role}}。
 * 未配置某场景时用代码内置默认话术（不崩）。
 * 
 * <p>兜底场景：无意图匹配 / 无可用 Agent / 能力不支持 / Agent 执行超时 / Agent 执行异常。
 *
 * @since v1.0.0
 */
@Component
public class FallbackHandler {
    private static final Logger log = LoggerFactory.getLogger(FallbackHandler.class);

    /** 5 场景内置默认话术（yml 未配置时兜底，不崩）。 */
    private static final Map<String, String> DEFAULTS = Map.of(
            "no-intent", "模型暂时无法访问，请稍后重试。",
            "no-agent", "当前暂无可用的智能体处理您的请求，已为您留言转人工，预计 {estimated_wait} 内回复。",
            "capability-not-supported", "该智能体暂不支持「{capability}」能力，建议尝试其他描述或联系人工处理。",
            "agent-timeout", "{agent_name}处理超时，已生成简化版结果，完整报告将在人工复核后推送。",
            "agent-exception", "{agent_name}处理异常，已自动转人工处理，请稍候。");

    /** 从 fallback-messages.yml 加载的话术（场景 key → 模板）。 */
    private Map<String, String> templates = new HashMap<>();

    @PostConstruct
    void loadTemplates() {
        try (InputStream in = new ClassPathResource("fallback-messages.yml").getInputStream()) {
            Yaml yaml = new Yaml();
            Map<String, Object> root = yaml.load(in);
            if (root != null && root.get("fallback") instanceof Map<?, ?> fb) {
                fb.forEach((k, v) -> {
                    if (k instanceof String key && v instanceof String val) {
                        templates.put(key, val);
                    }
                });
            }
            log.info("Loaded {} fallback message templates", templates.size());
        } catch (IOException | YAMLException e) {
            // 边界兜底：classpath 流读取 IOException + SnakeYAML 解析 YAMLException；失败退回内置默认话术
            log.warn("Failed to load fallback-messages.yml, using defaults: {}", e.getMessage());
            templates = new HashMap<>(DEFAULTS);
        }
    }

    /**
     * 无意图匹配。 
     *
     * @return 返回处理结果。
     */
    public String noIntentMatched() {
        return render("no-intent", Map.of());
    }

    /**
     * 无可用 Agent。 
     *
     * @return 返回处理结果。
     */
    public String noAvailableAgent() {
        // estimated_wait：骨架固定值，后续 RegistryService 估算恢复时间
        return render("no-agent", Map.of("estimated_wait", "10分钟"));
    }

    /**
     * 能力不支持。 
     *
     * @param capability 能力。
     * @return 返回处理结果。
     */
    public String capabilityNotSupported(String capability) {
        return render("capability-not-supported", Map.of("capability", capability == null ? "" : capability));
    }

    /**
     * Agent 执行超时。 
     *
     * @param agentName 智能体名称。
     * @return 返回智能体超时的结果。
     */
    public String agentTimeout(String agentName) {
        return render("agent-timeout", Map.of("agent_name", agentName == null ? "" : agentName));
    }

    /**
     * Agent 执行异常。 
     *
     * @param agentName 智能体名称。
     * @return 返回智能体异常的结果。
     */
    public String agentException(String agentName) {
        return render("agent-exception", Map.of("agent_name", agentName == null ? "" : agentName));
    }

    /**
     * 渲染话术：取模板（yml 优先，否则默认）+ 变量替换。
     * 变量格式 {@code {name}}，未提供值的占位符保留原样（便于排查缺哪个变量）。
     *
     * @param scene 场景。
     * @param vars 变量。
     * @return 返回渲染的结果。
     */
    private String render(String scene, Map<String, String> vars) {
        String template = templates.getOrDefault(scene, DEFAULTS.getOrDefault(scene, ""));
        if (template == null || template.isEmpty()) {
            return "";
        }
        String result = template;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            result = result.replace("{" + e.getKey() + "}", e.getValue());
        }
        return result;
    }
}
