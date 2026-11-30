/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

/**
 * 封装召回服务返回的领域、细化意图、描述和适配器信息。
 *
 * @since 0.1.0
 */
public record RecalledIntent(String predomain, String intentName, String description, String adapter, String name) {
}
