/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import com.openjiuwen.swarm.common.security.CryptoProvider;

/** Extension exposing a crypto provider. */
public interface CryptoUtility extends BaseExtension {
    CryptoProvider getCrypto();
}
