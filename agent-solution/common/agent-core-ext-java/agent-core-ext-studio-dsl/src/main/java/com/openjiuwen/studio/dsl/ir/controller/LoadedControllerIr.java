/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import java.util.Map;

/** 加载产物：只读 IR 视图 + 诊断路径 + 顶层 agentVersion（缺省 null）。 */
public record LoadedControllerIr(Map<String, Object> ir, String sourcePath, String agentVersion) {
}
