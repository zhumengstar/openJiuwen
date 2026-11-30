/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

/**
 * SkillHub search result entry: one skill candidate returned by a runtime search.
 *
 * @param assetId the skill asset id on the hub (download key)
 * @param name the skill display name
 * @param latestVersion the latest published version (may be empty when the hub omits it)
 * @param description the skill description (may be empty when the hub omits it)
 * @since 2026-09-16
 */
public record SkillHubSearchResult(String assetId, String name, String latestVersion, String description) {
}
