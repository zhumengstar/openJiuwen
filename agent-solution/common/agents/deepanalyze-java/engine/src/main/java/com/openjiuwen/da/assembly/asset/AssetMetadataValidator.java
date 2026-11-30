/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.InjectionTargets;

import java.util.Map;

/**
 * 资产元数据校验器：必备元数据缺一即 {@link DaAssetException}（启动失败）。
 *
 * <p>校验口径（全部资产三项必备 + 一项条件必备 + 条款资产两项）：</p>
 * <ul>
 *     <li>asset-version / injection-target / enable-flag：全部资产必备；</li>
 *     <li>base-core-template-version：以受控副本为基底的资产（压缩面）钉死版本；
 *         无基底的资产显式声明 not-applicable 并给出理由；</li>
 *     <li>strength / dual-ecology-reviewed：条款资产必备；</li>
 *     <li>文本变体：至少一个语言变体必备；压缩面资产（core 默认模板为英文）英文变体必备。</li>
 * </ul>
 *
 * @since 0.1.1
 */
public class AssetMetadataValidator {
    private static final String NOT_APPLICABLE = "not-applicable";
    private static final String STRENGTH_HARD = "hard";
    private static final String STRENGTH_ADVISORY = "advisory";
    private static final String REQUIRED_LANGUAGE = "en";

    /**
     * 校验条款资产元数据完整性。
     *
     * @param asset 条款资产
     * @throws DaAssetException 任一元数据缺失或非法时抛出（错误指明资产名与缺失字段）
     */
    public void validate(ClauseAsset asset) {
        requireNonBlank(asset.getName(), "name", "unknown");
        String name = asset.getName();
        requireNonBlank(asset.getAssetVersion(), "asset-version", name);
        requireNonBlank(asset.getInjectionTarget(), "injection-target", name);
        validateInjectionTarget(asset);
        requireNonBlank(asset.getEnableFlag(), "enable-flag", name);
        validateBaseCoreTemplateVersion(asset);
        validateStrength(asset);
        requireNonBlank(asset.getDualEcologyReviewed(), "dual-ecology-reviewed", name);
        if (asset.getPresenceMarkers().isEmpty()) {
            throw new DaAssetException("asset metadata missing asset=" + name
                    + " field=presence-markers reason=presence-judgment-markers-required");
        }
        validateTexts(asset);
    }

    private static void validateInjectionTarget(ClauseAsset asset) {
        String target = asset.getInjectionTarget();
        boolean isKnown = InjectionTargets.COMPRESSION_OUTPUT_RULES.equals(target)
                || InjectionTargets.SYSTEM_PROMPT.equals(target);
        if (!isKnown) {
            throw new DaAssetException("asset metadata invalid asset=" + asset.getName()
                    + " field=injection-target value=" + target + " reason=unknown-injection-target");
        }
    }

    private static void validateBaseCoreTemplateVersion(ClauseAsset asset) {
        String name = asset.getName();
        String version = asset.getBaseCoreTemplateVersion();
        requireNonBlank(version, "base-core-template-version", name);
        if (InjectionTargets.COMPRESSION_OUTPUT_RULES.equals(asset.getInjectionTarget())
                && NOT_APPLICABLE.equals(version)) {
            throw new DaAssetException("asset metadata invalid asset=" + name
                    + " field=base-core-template-version reason=compression-asset-must-pin-core-version");
        }
        if (NOT_APPLICABLE.equals(version) && isBlank(asset.getBaseCoreTemplateNotApplicableReason())) {
            throw new DaAssetException("asset metadata missing asset=" + name
                    + " field=base-core-template-not-applicable-reason reason=not-applicable-requires-reason");
        }
    }

    private static void validateStrength(ClauseAsset asset) {
        String strength = asset.getStrength();
        requireNonBlank(strength, "strength", asset.getName());
        if (!STRENGTH_HARD.equals(strength) && !STRENGTH_ADVISORY.equals(strength)) {
            throw new DaAssetException("asset metadata invalid asset=" + asset.getName()
                    + " field=strength value=" + strength + " reason=must-be-hard-or-advisory");
        }
    }

    private static void validateTexts(ClauseAsset asset) {
        Map<String, String> texts = asset.getTextByLanguage();
        if (texts.isEmpty()) {
            throw new DaAssetException("asset metadata missing asset=" + asset.getName()
                    + " field=text reason=no-language-variant");
        }
        if (InjectionTargets.COMPRESSION_OUTPUT_RULES.equals(asset.getInjectionTarget())
                && !texts.containsKey(REQUIRED_LANGUAGE)) {
            throw new DaAssetException("asset metadata missing asset=" + asset.getName()
                    + " field=text reason=english-variant-required");
        }
    }

    private static void requireNonBlank(String value, String field, String assetName) {
        if (isBlank(value)) {
            throw new DaAssetException("asset metadata missing asset=" + assetName + " field=" + field);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
