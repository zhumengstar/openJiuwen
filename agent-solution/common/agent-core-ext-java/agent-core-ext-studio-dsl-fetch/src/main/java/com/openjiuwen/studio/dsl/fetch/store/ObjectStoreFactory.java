/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import java.nio.file.Path;

/**
 * Builds the ObjectStore for fetch CLI: default S3-compatible OBS; filesystem only when
 * {@code --obs-root} is set (test / local mirror stub).
 *
 * @since 0.1.1
 */
public final class ObjectStoreFactory {
    /**
     * Creates a new ObjectStoreFactory instance.
     */
    private ObjectStoreFactory() {
        throw new AssertionError("no ObjectStoreFactory instances");
    }

    /**
     * create.
     *
     * @param obsRoot Path value
     * @param s3Config ObsFetchConfig value
     * @return ObjectStore result
     */
    public static ObjectStore create(Path obsRoot, ObsFetchConfig s3Config) {
        if (obsRoot != null) {
            return new FilesystemObjectStore(obsRoot);
        }
        if (s3Config == null) {
            throw new FetchException("FETCH_OBS_UNAVAILABLE", "OBS config is null");
        }
        return new S3CompatibleObjectStore(s3Config);
    }
}
