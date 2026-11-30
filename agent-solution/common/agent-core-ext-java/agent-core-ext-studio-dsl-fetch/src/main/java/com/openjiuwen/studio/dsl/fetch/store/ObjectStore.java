/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

/**
 * Object store used to resolve Studio {@code ir_path} keys (OBS or local mirror).
 *
 * @since 0.1.1
 */
public interface ObjectStore {
    /**
     * Returns the object.
     *
     * @param objectKey String value
     * @return byte[] result
     */
    byte[] getObject(String objectKey);
}
