/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import java.util.List;

/**
 * 条款资产元数据（clause.meta.yaml 反序列化对象，kebab-case 键名映射）。
 *
 * @param assetVersion 资产版本标识（必备）
 * @param injectionTarget 注入位置声明（必备）
 * @param enableFlag 配置开关键（必备）
 * @param baseCoreTemplateVersion 所基于的 core 模板版本；无基底时为 not-applicable
 * @param baseCoreTemplateNotApplicableReason not-applicable 理由（值为 not-applicable 时必备）
 * @param strength 指令强度分级（hard / advisory）
 * @param dualEcologyReviewed 双生态表述兼容校验结论与日期
 * @param presenceMarkers 在场性判定关键词清单（必备；装配期校验成品包含全部声明项）
 * @since 0.1.1
 */
record ClauseMeta(String assetVersion, String injectionTarget, String enableFlag, String baseCoreTemplateVersion,
        String baseCoreTemplateNotApplicableReason, String strength, String dualEcologyReviewed,
        List<String> presenceMarkers) {
}
