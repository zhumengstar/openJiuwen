/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * 翻译泵产物：一个待入缓冲的 DA 事件（事件名 + 载荷，id/seq 由缓冲赋值）。
 *
 * @param event DA 事件名
 * @param data 事件载荷
 * @since 0.1.1
 */
record DaEvent(String event, Object data) {
}
