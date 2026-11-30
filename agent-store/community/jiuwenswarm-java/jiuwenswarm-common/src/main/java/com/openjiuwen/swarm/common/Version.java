/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common;

/**
 * Re-exports the package version from {@link BuildConfig}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/common/version.py}:
 * <pre>{@code
 * from jiuwenswarm.common._build_config import VERSION
 * __version__ = VERSION
 * }</pre>
 *
 * @since 0.2.0
 */
public final class Version {

    /**
     * Version string (re-exported from {@link BuildConfig#VERSION}).
     *
     * @since 0.2.0
     */
    public static final String VERSION = BuildConfig.VERSION;

    private Version() {
    }
}
