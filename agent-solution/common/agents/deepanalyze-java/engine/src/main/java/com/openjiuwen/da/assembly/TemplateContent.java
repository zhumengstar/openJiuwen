/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import java.util.List;

/**
 * 模板内容：模板完整文本 + 元数据（版本钉死）。
 *
 * <p>压缩线从受控副本读取（以 core 默认模板为基底，钉死 core 基线版本）；
 * 系统线无 core 模板基底（baseCoreVersion 为 not-applicable）。</p>
 *
 * @param text 模板完整文本
 * @param baseCoreVersion 钉死的 core 版本号/提交号；无 core 基底时为 not-applicable
 * @param driftChecks 每次 core 发版后的漂移核对记录
 * @since 0.1.1
 */
public record TemplateContent(String text, String baseCoreVersion, List<DriftCheckRecord> driftChecks) {

    /**
     * 漂移核对记录：日期、结论（跟随/保留）与依据。
     *
     * @param date 核对日期（YYYY-MM-DD）
     * @param conclusion 核对结论（follow 跟随 / keep 保留）
     * @param rationale 决策依据
     * @since 0.1.1
     */
    public record DriftCheckRecord(String date, String conclusion, String rationale) {
    }
}
