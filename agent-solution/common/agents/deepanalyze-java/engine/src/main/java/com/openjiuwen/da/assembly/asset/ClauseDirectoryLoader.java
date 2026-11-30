/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import com.openjiuwen.da.assembly.ClauseContent;
import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.PromptClauseSource;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 条款目录加载器：按配置列出的条款名从资产目录加载条款，并校验元数据完整性。
 *
 * <p>目录契约：{@code <clausesRoot>/<clauseName>/clause.meta.yaml} + {@code clause.<lang>.md}。
 * 元数据不全、目录缺失、enable-flag 与所属装配线开关不命中，均加载即失败。</p>
 *
 * @since 0.1.1
 */
public class ClauseDirectoryLoader implements PromptClauseSource {
    private static final String META_FILE_NAME = "clause.meta.yaml";
    private static final String TEXT_FILE_PREFIX = "clause.";
    private static final String TEXT_FILE_SUFFIX = ".md";
    private static final String DEFAULT_LANGUAGE = "en";

    private final ResourcePatternResolver resolver;
    private final String clausesRootLocation;
    private final List<String> clauseNames;
    private final String expectedEnableFlag;
    private final String preferredLanguage;
    private final AssetMetadataValidator validator = new AssetMetadataValidator();

    /**
     * 构造加载器（首选语言 en）。
     *
     * @param resolver 资源解析器
     * @param clausesRootLocation 条款资产根目录位置（如 classpath:prompt-assets/clauses）
     * @param clauseNames 参与装配的条款名列表（须命中资产目录）
     * @param expectedEnableFlag 所属装配线的配置开关键（条款 enable-flag 必须命中）
     */
    public ClauseDirectoryLoader(ResourcePatternResolver resolver, String clausesRootLocation, List<String> clauseNames,
            String expectedEnableFlag) {
        this(resolver, clausesRootLocation, clauseNames, expectedEnableFlag, DEFAULT_LANGUAGE);
    }

    /**
     * 构造加载器。
     *
     * @param resolver 资源解析器
     * @param clausesRootLocation 条款资产根目录位置（如 classpath:prompt-assets/clauses）
     * @param clauseNames 参与装配的条款名列表（须命中资产目录）
     * @param expectedEnableFlag 所属装配线的配置开关键（条款 enable-flag 必须命中）
     * @param preferredLanguage 首选语言变体（无该变体时回落 en）
     */
    public ClauseDirectoryLoader(ResourcePatternResolver resolver, String clausesRootLocation, List<String> clauseNames,
            String expectedEnableFlag, String preferredLanguage) {
        this.resolver = resolver;
        this.clausesRootLocation = clausesRootLocation;
        this.clauseNames = List.copyOf(clauseNames);
        this.expectedEnableFlag = expectedEnableFlag;
        this.preferredLanguage = preferredLanguage;
    }

    /**
     * 加载并校验全部配置条款。
     *
     * @return 已启用条款列表（按配置顺序）
     */
    @Override
    public List<ClauseContent> loadEnabled() {
        List<ClauseContent> contents = new ArrayList<>();
        for (String name : clauseNames) {
            ClauseAsset asset = loadAsset(name);
            validator.validate(asset);
            validateEnableFlag(asset);
            contents.add(toContent(asset));
        }
        return List.copyOf(contents);
    }

    private ClauseAsset loadAsset(String name) {
        Resource metaResource = resolver.getResource(clausesRootLocation + "/" + name + "/" + META_FILE_NAME);
        if (!metaResource.exists()) {
            throw new DaAssetException("clause asset metadata file missing asset=" + name + " location="
                    + clausesRootLocation + "/" + name + "/" + META_FILE_NAME);
        }
        ClauseMeta meta = AssetYaml.parse(readText(metaResource, name), ClauseMeta.class, name);
        return new ClauseAsset(name, meta, loadTexts(name));
    }

    private Map<String, String> loadTexts(String name) {
        Resource[] resources;
        try {
            resources = resolver.getResources(
                    clausesRootLocation + "/" + name + "/" + TEXT_FILE_PREFIX + "*" + TEXT_FILE_SUFFIX);
        } catch (IOException ex) {
            throw new DaAssetException("clause asset text scan failed asset=" + name + " reason=" + ex.getMessage(),
                    ex);
        }
        Map<String, String> texts = new LinkedHashMap<>();
        for (Resource resource : resources) {
            String fileName = resource.getFilename();
            if (fileName == null || !fileName.startsWith(TEXT_FILE_PREFIX) || !fileName.endsWith(TEXT_FILE_SUFFIX)) {
                continue;
            }
            String language =
                    fileName.substring(TEXT_FILE_PREFIX.length(), fileName.length() - TEXT_FILE_SUFFIX.length());
            texts.put(language, readText(resource, name));
        }
        return texts;
    }

    private void validateEnableFlag(ClauseAsset asset) {
        if (!expectedEnableFlag.equals(asset.getEnableFlag())) {
            throw new DaAssetException("clause asset enable-flag mismatch asset=" + asset.getName()
                    + " declared=" + asset.getEnableFlag() + " expected=" + expectedEnableFlag);
        }
    }

    private ClauseContent toContent(ClauseAsset asset) {
        String language = pickLanguage(asset);
        String text = asset.getText(language).orElseThrow(() -> new DaAssetException(
                "clause asset text missing asset=" + asset.getName() + " language=" + language));
        return new ClauseContent(asset.getName(), text, language, asset.getInjectionTarget(), asset.getStrength(),
                asset.getAssetVersion(), asset.getPresenceMarkers());
    }

    private String pickLanguage(ClauseAsset asset) {
        Map<String, String> texts = asset.getTextByLanguage();
        if (texts.containsKey(preferredLanguage)) {
            return preferredLanguage;
        }
        if (texts.containsKey(DEFAULT_LANGUAGE)) {
            return DEFAULT_LANGUAGE;
        }
        return texts.keySet().iterator().next();
    }

    private static String readText(Resource resource, String assetName) {
        try (InputStream input = resource.getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new DaAssetException(
                    "clause asset read failed asset=" + assetName + " reason=" + ex.getMessage(), ex);
        }
    }
}
