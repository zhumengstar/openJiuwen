/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.PromptTemplateSource;
import com.openjiuwen.da.assembly.TemplateContent;

import java.util.ArrayList;
import java.util.List;

/**
 * 受控模板副本存储：读取受控副本文本与 template.meta.yaml，产出钉死基线版本的模板内容。
 *
 * <p>受控副本不是分叉：存在目的是"不改写模板既有章节"的增量注入；
 * 副本与消费构件的漂移由 TemplateDriftChecker 检出并显式处置。</p>
 *
 * @since 0.1.1
 */
public class ControlledTemplateStore implements PromptTemplateSource {
    private final String templateText;
    private final String metaYaml;

    /**
     * 构造受控模板存储。
     *
     * @param templateText 受控副本完整文本
     * @param metaYaml template.meta.yaml 文本（钉死 core 基线版本与漂移核对记录）
     */
    public ControlledTemplateStore(String templateText, String metaYaml) {
        this.templateText = templateText;
        this.metaYaml = metaYaml;
    }

    /**
     * 加载模板内容并校验元数据。
     *
     * @return 模板内容（含钉死的 core 基线版本）
     */
    @Override
    public TemplateContent load() {
        if (templateText == null || templateText.isBlank()) {
            throw new DaAssetException("controlled template copy missing or blank");
        }
        TemplateMeta meta = AssetYaml.parse(metaYaml, TemplateMeta.class, "controlled-template");
        if (meta.baseCoreVersion() == null || meta.baseCoreVersion().isBlank()) {
            throw new DaAssetException("controlled template metadata missing field=base-core-version");
        }
        return new TemplateContent(templateText, meta.baseCoreVersion(), toDriftChecks(meta));
    }

    /**
     * 钉死的 core 基线版本。
     *
     * @return 基线版本号/提交号
     */
    public String pinnedCoreVersion() {
        return load().baseCoreVersion();
    }

    private static List<TemplateContent.DriftCheckRecord> toDriftChecks(TemplateMeta meta) {
        List<TemplateContent.DriftCheckRecord> records = new ArrayList<>();
        if (meta.driftChecks() == null) {
            return List.of();
        }
        for (TemplateMeta.DriftCheckDto dto : meta.driftChecks()) {
            records.add(new TemplateContent.DriftCheckRecord(dto.date(), dto.conclusion(), dto.rationale()));
        }
        return List.copyOf(records);
    }
}
