/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * Multimodal observation tools for the solution repository.
 *
 * <p>Provides the shared image material, preprocessing and asset services plus the
 * {@code image_crop}, {@code image_rotate}, {@code image_resize} and
 * {@code desktop_screenshot} tools. Derived images are always recomposed from the
 * immutable original with a single encode pass; repeated calls with the same
 * original version and parameter chain hit the asset cache. Failures surface
 * structured reasons instead of placeholder successes.</p>
 *
 * @since 0.1.3
 */
package com.openjiuwen.agents.multimodal;
