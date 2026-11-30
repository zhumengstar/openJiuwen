/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.drift;

import java.util.List;

/**
 * 漂移核对报告：受控副本与消费构件默认模板的 diff 结果。
 *
 * @param isDrifted 是否发现漂移
 * @param pinnedCoreVersion 受控副本元数据钉死的基线版本
 * @param consumedCoreVersion 当前消费的 core 构件版本（不可判定时为 unknown）
 * @param diffSummary diff 摘要（首个差异行号与差异规模）
 * @param diffLines 差异行明细（受控副本 vs 消费构件，截断采样）
 * @since 0.1.1
 */
public record DriftReport(boolean isDrifted, String pinnedCoreVersion, String consumedCoreVersion,
        String diffSummary, List<String> diffLines) {
}
