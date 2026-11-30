/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.discovery;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 加载并校验候选能力目录，支持类路径和外部资源位置。
 *
 * @since 0.1.0
 */
public record CandidatePack(List<CandidateCard> cards) {

    public CandidatePack {
        cards = List.copyOf(cards);
        var ids = new HashSet<String>();
        if (cards.stream().anyMatch(card -> !ids.add(card.id()))) {
            throw new IllegalArgumentException("重复候选 id");
        }
        if (cards.stream().anyMatch(card -> !card.id().matches("[A-Za-z0-9][A-Za-z0-9._:-]*"))) {
            throw new IllegalArgumentException("候选 id 必须为 ASCII 标识，中文展示名放入 name");
        }
        var routes = new HashSet<List<String>>();
        if (cards.stream().anyMatch(card -> !routes.add(List.of(card.adapter(), card.intent())))) {
            throw new IllegalArgumentException("重复候选路由 adapter/intent");
        }
    }

    /**
     * 加载并校验候选资源包。
     *
     * @param input 待解析的输入数据
     * @return 加载并校验候选资源包
     */
    public static CandidatePack load(InputStream input) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Map<String, Object> root = new Yaml(new SafeConstructor(options)).load(input);
        if (root == null || !(root.get("candidates") instanceof List<?> candidates)) {
            throw new IllegalArgumentException("缺少 candidates 列表");
        }
        return new CandidatePack(candidates.stream().map(item -> {
            if (!(item instanceof Map<?, ?> card) || !(card.get("versatile") instanceof Map<?, ?> route)) {
                throw new IllegalArgumentException("候选缺少 versatile 路由");
            }
            CandidateCard.Resource resource = card.get("resource") instanceof Map<?, ?> spec
                    ? new CandidateCard.Resource(text(spec, "url"), text(spec, "sha256")) : null;
            return new CandidateCard(text(card, "id"), text(card, "name"), text(card, "description"),
                    strings(card.get("utterances")), strings(card.get("keywords")),
                    text(route, "adapter"), text(route, "intent"),
                    CandidateCard.Risk.valueOf(text(card, "risk")), resource,
                    card.get("kind") == null ? CandidateCard.Kind.AGENT
                            : CandidateCard.Kind.valueOf(text(card, "kind")), outputs(card.get("outputs")),
                    card.get("handoff") == null ? HandoffSpec.target()
                            : new com.fasterxml.jackson.databind.ObjectMapper().convertValue(card.get("handoff"),
                                    HandoffSpec.class));
        }).toList());
    }

    /**
     * 从类路径加载候选资源包，缺失或无效时拒绝启动。
     *
     * @param path 授权资源的相对路径
     * @return 从类路径加载候选资源包，缺失或无效时拒绝启动
     */
    public static CandidatePack loadFromClasspath(String path) {
        String resolved = path.replaceFirst("^classpath:", "").replaceFirst("^/", "");
        try (InputStream input = CandidatePack.class.getResourceAsStream("/" + resolved)) {
            if (input == null) {
                throw new IllegalArgumentException("候选包不存在: " + path);
            }
            return load(input);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * 按配置位置加载候选资源包。
     *
     * @param location 资源包位置
     * @return 按配置位置加载候选资源包
     */
    public static CandidatePack loadLocation(String location) {
        if (location.startsWith("classpath:")) {
            return loadFromClasspath(location);
        }
        java.nio.file.Path path = location.startsWith("file:")
                ? java.nio.file.Path.of(java.net.URI.create(location)) : java.nio.file.Path.of(location);
        try (InputStream input = java.nio.file.Files.newInputStream(path)) {
            return load(input);
        } catch (IOException exception) {
            throw new UncheckedIOException("无法加载候选包: " + location, exception);
        }
    }

    private static String text(Map<?, ?> map, String key) {
        return map.get(key) == null ? "" : String.valueOf(map.get(key)).trim();
    }

    private static Map<String, ResultField> outputs(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        if (!(raw instanceof Map<?, ?> fields)) {
            throw new IllegalArgumentException("outputs 必须为对象");
        }
        Map<String, ResultField> result = new java.util.LinkedHashMap<>();
        fields.forEach((key, spec) -> result.put(String.valueOf(key),
                new com.fasterxml.jackson.databind.ObjectMapper().convertValue(spec, ResultField.class)));
        return result;
    }

    private static List<String> strings(Object value) {
        return value instanceof List<?> items ? items.stream().map(String::valueOf).toList() : List.of();
    }
}
