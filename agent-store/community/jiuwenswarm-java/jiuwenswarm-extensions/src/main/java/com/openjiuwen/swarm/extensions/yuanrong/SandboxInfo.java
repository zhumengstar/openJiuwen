/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.yuanrong;

import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/** YuanRong persistent-agent lifecycle result. */
public record SandboxInfo(String sandboxId, String status, Map<String, Object> metadata) {
    public SandboxInfo {
        metadata = Collections.unmodifiableMap(new LinkedHashMap<>(metadata == null ? Map.of() : metadata));
    }
}
