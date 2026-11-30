/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 条款资产：目录名 + 元数据 + 多语言文本变体。
 *
 * @since 0.1.1
 */
public final class ClauseAsset {
    private final String name;
    private final ClauseMeta meta;
    private final Map<String, String> textByLanguage;

    /**
     * 构造条款资产。
     *
     * @param name 条款名（目录名）
     * @param meta 元数据
     * @param textByLanguage 语言变体到条款文本的映射（语言标识如 en / zh）
     */
    ClauseAsset(String name, ClauseMeta meta, Map<String, String> textByLanguage) {
        this.name = name;
        this.meta = meta;
        this.textByLanguage = Map.copyOf(textByLanguage);
    }

    /**
     * 条款名。
     *
     * @return 条款目录名
     */
    public String getName() {
        return name;
    }

    /**
     * 资产版本标识。
     *
     * @return 版本标识
     */
    public String getAssetVersion() {
        return meta.assetVersion();
    }

    /**
     * 注入位置声明。
     *
     * @return 注入位置
     */
    public String getInjectionTarget() {
        return meta.injectionTarget();
    }

    /**
     * 配置开关键。
     *
     * @return 开关键
     */
    public String getEnableFlag() {
        return meta.enableFlag();
    }

    /**
     * 所基于的 core 模板版本（或 not-applicable）。
     *
     * @return 版本号或 not-applicable
     */
    public String getBaseCoreTemplateVersion() {
        return meta.baseCoreTemplateVersion();
    }

    /**
     * not-applicable 理由。
     *
     * @return 理由文本
     */
    public String getBaseCoreTemplateNotApplicableReason() {
        return meta.baseCoreTemplateNotApplicableReason();
    }

    /**
     * 指令强度分级。
     *
     * @return hard / advisory
     */
    public String getStrength() {
        return meta.strength();
    }

    /**
     * 双生态表述兼容校验结论与日期。
     *
     * @return 校验结论
     */
    public String getDualEcologyReviewed() {
        return meta.dualEcologyReviewed();
    }

    /**
     * 在场性判定关键词清单（装配期校验成品提示词包含全部声明项）。
     *
     * @return 关键词清单（未声明时为空列表，校验器会拒绝）
     */
    public List<String> getPresenceMarkers() {
        return meta.presenceMarkers() == null ? List.of() : meta.presenceMarkers();
    }

    /**
     * 全部语言变体文本。
     *
     * @return 语言标识到文本的映射（只读）
     */
    public Map<String, String> getTextByLanguage() {
        return textByLanguage;
    }

    /**
     * 取指定语言变体文本。
     *
     * @param language 语言标识（如 en / zh）
     * @return 文本；无该变体时为 {@link Optional#empty()}
     */
    public Optional<String> getText(String language) {
        return Optional.ofNullable(textByLanguage.get(language));
    }
}
