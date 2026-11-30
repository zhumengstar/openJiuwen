/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import com.moaagent.agent.support.PromptTemplates;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * moa 模型配置
 *
 * <p>headers 供模型网关采用 userId/token 等自定义请求头的鉴权形态使用。
 * openjiuwen.service.llm 的 LlmProperties 不可扩展，故使用 moa 前缀；
 * SDK ModelClientConfig 原生支持 headers。
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "moa")
public record MoaProperties(@DefaultValue Llm llm, Map<String, String> prompts) {

    @ConstructorBinding
    public MoaProperties {
        prompts = prompts == null ? Map.of() : Map.copyOf(prompts);
        prompts.keySet().forEach(PromptTemplates::requireName);
    }

    public MoaProperties(Llm llm) {
        this(llm, Map.of());
    }

    /**
     * 加载指定名称的外置提示词或内置默认文本。
     *
     * @param name 已注册的提示词名称
     * @return 外置配置或内置默认提示词的文本
     */
    public String prompt(String name) {
        PromptTemplates.requireName(name);
        String location = prompts.get(name);
        if (location == null) {
            return PromptTemplates.defaultPrompt(name);
        }
        if (!location.startsWith("file:") && !location.startsWith("classpath:")) {
            throw new IllegalArgumentException("提示词必须使用 file: 或 classpath: 资源：" + name);
        }
        var resource = new DefaultResourceLoader().getResource(location);
        try (var input = resource.getInputStream()) {
            return PromptTemplates.requireText(new String(input.readAllBytes(),
                    StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法读取提示词：" + name + "，resource=" + location, exception);
        }
    }

    public record Llm(Map<String, String> headers) {
    }

    /**
     * 有效模型请求头：null 容错 + 剔除空值（env 占位空串不发送，避免携带无意义 header）。
     *
     * @return {@code Map<String, String>} 形式的模型请求头
     */
    public Map<String, String> effectiveLlmHeaders() {
        Map<String, String> raw = llm == null ? null : llm.headers();
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> effective = new LinkedHashMap<>();
        raw.forEach((key, value) -> {
            if (key != null && !key.isBlank() && value != null && !value.isBlank()) {
                effective.put(key.trim(), value.trim());
            }
        });
        return effective;
    }
}
