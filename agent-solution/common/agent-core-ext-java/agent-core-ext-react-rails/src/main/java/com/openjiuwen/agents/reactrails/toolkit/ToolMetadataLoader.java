/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * tool-metadata.yaml 装载与校验（《DA工具交付约定》§2.5 治理面）。
 *
 * <p>校验规则：顶层 {@code tools} 数组；每条 {@code name}（snake_case）非空且全局
 * 唯一；{@code channel} ∈ builtin/mcp/openapi/embedded；{@code risk-level} ∈
 * allow/ask/deny；{@code default-visibility} ∈ visible/deferred/conditional；
 * conditional 必须带 {@code conditional-on}。可缺省：domain/external-deps/ts-source。
 * metadata-version 若声明必须 x.y.z。fail-fast——不带病上线。</p>
 *
 * @since 2026-10
 */
public final class ToolMetadataLoader {
    private ToolMetadataLoader() {
    }

    /**
     * 装载并校验。
     *
     * @param yaml tool-metadata.yaml 全文
     * @return 治理条目列表（声明序）
     * @throws IllegalArgumentException 结构不合规
     */
    public static List<ToolContract> load(final String yaml) {
        Map<String, Object> root;
        try {
            root = new ObjectMapper(new YAMLFactory()).readValue(yaml,
                    new TypeReference<Map<String, Object>>() {
                    });
        } catch (IOException ex) {
            throw new IllegalArgumentException("tool-metadata.yaml is not parseable: " + ex.getMessage());
        }
        if (root != null && root.containsKey("metadata-version")) {
            String declared = String.valueOf(root.get("metadata-version"));
            if (!declared.matches("\\d+\\.\\d+\\.\\d+")) {
                throw new IllegalArgumentException(
                        "tool-metadata.yaml metadata-version must be x.y.z, got: " + declared);
            }
        }
        Object tools = root == null ? null : root.get("tools");
        if (!(tools instanceof List<?> entries)) {
            throw new IllegalArgumentException("tool-metadata.yaml missing top-level 'tools' array");
        }
        List<ToolContract> contracts = new ArrayList<>(entries.size());
        Set<String> seenNames = new HashSet<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> tool)) {
                throw new IllegalArgumentException("tool-metadata entry must be a mapping");
            }
            String name = text(tool.get("name"));
            if (name.isBlank() || !name.matches("[a-z0-9_]+")) {
                throw new IllegalArgumentException("tool-metadata name must be snake_case, got: '" + name + "'");
            }
            if (!seenNames.add(name)) {
                throw new IllegalArgumentException("tool-metadata duplicate name=" + name);
            }
            ToolContract contract = new ToolContract(name, text(tool.get("channel")),
                    text(tool.get("domain")), text(tool.get("risk-level")),
                    text(tool.get("default-visibility")), stringList(tool.get("conditional-on")),
                    stringList(tool.get("external-deps")), text(tool.get("ts-source")));
            validateContract(contract);
            contracts.add(contract);
        }
        return List.copyOf(contracts);
    }

    private static void validateContract(final ToolContract contract) {
        if (!contract.validChannel()) {
            throw new IllegalArgumentException("tool-metadata name=" + contract.name()
                    + " channel must be builtin|mcp|openapi|embedded, got: " + contract.channel());
        }
        if (!contract.validRisk()) {
            throw new IllegalArgumentException("tool-metadata name=" + contract.name()
                    + " risk-level must be allow|ask|deny, got: " + contract.riskLevel());
        }
        if (!contract.validVisibility()) {
            throw new IllegalArgumentException("tool-metadata name=" + contract.name()
                    + " default-visibility must be visible|deferred|conditional, got: "
                    + contract.defaultVisibility());
        }
        if ("conditional".equals(contract.defaultVisibility()) && contract.conditionalOn().isEmpty()) {
            throw new IllegalArgumentException("tool-metadata name=" + contract.name()
                    + " default-visibility=conditional requires conditional-on");
        }
    }

    private static String text(final Object raw) {
        return raw == null ? "" : String.valueOf(raw).strip();
    }

    private static List<String> stringList(final Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.strip());
            }
        }
        return out;
    }
}
