/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.Collection;

/**
 * Service-provider entry point used instead of importing and installing executable
 * code at runtime. Implementations are discovered through {@link java.util.ServiceLoader}.
 */
public interface ExtensionProvider {
    Collection<? extends BaseExtension> createExtensions(ExtensionRegistry registry);
}
