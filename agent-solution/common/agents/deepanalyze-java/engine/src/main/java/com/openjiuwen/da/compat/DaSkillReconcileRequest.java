/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.List;

/**
 * 技能即时对账请求体（POST /api/agents/skills/reconcile）。
 *
 * @param names 技能名集（空或缺省＝全量对账；非空＝按名增量对账）
 * @param reason 触发原因（可观测留痕用，可缺省）
 * @since 0.1.4
 */
public record DaSkillReconcileRequest(List<String> names, String reason) {
}
