/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.model;

import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/** Registry image resolved for an AgentOS agent type. */
public record ImageInfo(String imageName, String imageUri, Map<String, Object> metadata) {
    public ImageInfo {
        metadata = Collections.unmodifiableMap(new LinkedHashMap<>(metadata == null ? Map.of() : metadata));
    }
}
