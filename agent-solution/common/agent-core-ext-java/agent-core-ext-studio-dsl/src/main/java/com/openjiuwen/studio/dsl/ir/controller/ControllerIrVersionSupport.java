/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import java.util.Set;

/**
 * 控制器 IR 支持版本静态清单（§7 §4.2；与 Studio 发布矩阵对齐，不承诺跨版本自动兼容）。
 *
 * @since 0.1.2
 */
public final class ControllerIrVersionSupport {
    /** 支持加载的 agentVersion 清单（当前锁定 0.6.0）。 */
    public static final Set<String> SUPPORTED = Set.of("0.6.0");

    private ControllerIrVersionSupport() {
    }

    /**
     * 判断 agentVersion 是否命中支持清单。
     *
     * @param version 待判断的 agentVersion；null 视为不支持
     * @return 命中 {@link #SUPPORTED} 时返回 true
     */
    public static boolean supports(String version) {
        return version != null && SUPPORTED.contains(version);
    }
}
