/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

/** Downloading a pin and listing available versions are independent capabilities. */
public record HubCapabilities(
        boolean catalogListing, boolean pinnedDownload, boolean packageChecksum, boolean versionListing,
        boolean changeSubscription) {
}
