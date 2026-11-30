/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import java.util.List;

/**
 * 受控模板副本元数据（template.meta.yaml 反序列化对象）。
 *
 * @param baseCoreVersion 钉死的 core 版本号/提交号（必备）
 * @param driftChecks 漂移核对记录（date / conclusion / rationale）
 * @since 0.1.1
 */
record TemplateMeta(String baseCoreVersion, List<DriftCheckDto> driftChecks) {

    /**
     * 漂移核对记录反序列化对象。
     *
     * @param date 核对日期
     * @param conclusion 结论（follow / keep）
     * @param rationale 依据
     * @since 0.1.1
     */
    record DriftCheckDto(String date, String conclusion, String rationale) {
    }
}
