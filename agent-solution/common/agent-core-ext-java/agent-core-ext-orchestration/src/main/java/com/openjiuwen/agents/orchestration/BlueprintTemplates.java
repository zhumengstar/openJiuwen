/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/**
 * 随包工作流模板（classpath {@code workflow-templates/<模板名>.yaml}）的按名解析。
 *
 * <p>模板名只许字母、数字、- 和 _（防路径穿越）。另外可按团队名解析：
 * {@code workflow-templates/team-names.properties}（UTF-8）把原版的内置团队名（如“研究管道”）
 * 映射到模板名，供原版入参 {@code teamName} 使用。</p>
 *
 * @since 0.1.3
 */
public final class BlueprintTemplates {
    /** 模板目录（classpath）。 */
    public static final String DIR = "/workflow-templates/";

    /** 团队名映射文件（classpath）。 */
    public static final String TEAM_NAMES = DIR + "team-names.properties";

    private static final String SAFE_NAME = "[a-zA-Z0-9-_]+";

    private BlueprintTemplates() {
    }

    /**
     * 按模板名或团队名取模板 id。
     *
     * @param anchor 用于定位 classpath 资源的类
     * @param name 模板名或团队名
     * @return 模板 id（团队名映射到的值可能是宿主约定的动态模板标记）
     */
    public static Optional<String> resolve(final Class<?> anchor, final String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        if (name.matches(SAFE_NAME)) {
            return Optional.of(name);
        }
        return Optional.ofNullable(teamNames(anchor).get(name.trim()));
    }

    /**
     * 按模板名或团队名读取模板 YAML。
     *
     * @param anchor 用于定位 classpath 资源的类
     * @param name 模板名或团队名
     * @return 模板 YAML 全文；非法名、未映射或资源不存在时为空
     */
    public static Optional<String> load(final Class<?> anchor, final String name) {
        Optional<String> id = resolve(anchor, name).filter(value -> value.matches(SAFE_NAME));
        if (id.isEmpty()) {
            return Optional.empty();
        }
        try (InputStream in = anchor.getResourceAsStream(DIR + id.orElseThrow() + ".yaml")) {
            return in == null ? Optional.empty()
                    : Optional.of(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    /**
     * 团队名 → 模板 id 映射（文件缺失时为空）。
     *
     * @param anchor 用于定位 classpath 资源的类
     * @return 映射（按文件顺序无保证）
     */
    public static Map<String, String> teamNames(final Class<?> anchor) {
        Map<String, String> names = new LinkedHashMap<>();
        try (InputStream in = anchor.getResourceAsStream(TEAM_NAMES)) {
            if (in == null) {
                return names;
            }
            Properties properties = new Properties();
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            properties.stringPropertyNames().forEach(key -> names.put(key, properties.getProperty(key).trim()));
        } catch (IOException ex) {
            return names;
        }
        return names;
    }
}
