/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Complete behavior identity of a reusable agent runtime.
 *
 * <p>The diagnostic identifier is a digest and deliberately excludes the full
 * workspace path and all configuration values from logs.
 *
 * @since 0.2.5
 */
public record AgentPoolKey(
        String tenantId,
        String mode,
        String workMode,
        String subMode,
        String projectId,
        String workspace,
        String channel,
        String modelName,
        String modelRevision,
        String channelPolicyRevision,
        String modelToolRevision,
        String skillRevision,
        String runtimeRevision) {

    /** Normalize every key component before it enters a pool map. */
    public AgentPoolKey {
        tenantId = required(tenantId, "tenantId");
        mode = value(mode, "agent").toLowerCase(Locale.ROOT);
        workMode = value(workMode, "work").toLowerCase(Locale.ROOT);
        subMode = value(subMode, defaultSubMode(workMode)).toLowerCase(Locale.ROOT);
        projectId = value(projectId, "default");
        workspace = normalizeWorkspace(workspace);
        channel = value(channel, "default").toLowerCase(Locale.ROOT);
        modelName = value(modelName, "");
        modelRevision = value(modelRevision, "unconfigured");
        channelPolicyRevision = value(channelPolicyRevision, "default");
        modelToolRevision = value(modelToolRevision, "default");
        skillRevision = value(skillRevision, "default");
        runtimeRevision = value(runtimeRevision, "default");
    }

    /** Return a stable, non-sensitive identifier suitable for metrics and logs. */
    public String diagnosticId() {
        String material = String.join("\u001f", tenantId, mode, workMode, subMode, projectId, workspace, channel,
                modelName, modelRevision, channelPolicyRevision, modelToolRevision, skillRevision, runtimeRevision);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String normalizeWorkspace(String raw) {
        String candidate = value(raw, "");
        if (candidate.isEmpty()) {
            return candidate;
        }
        try {
            return Path.of(candidate).toAbsolutePath().normalize().toString();
        } catch (InvalidPathException error) {
            throw new IllegalArgumentException("workspace is not a valid path", error);
        }
    }

    private static String defaultSubMode(String workMode) {
        return "code".equalsIgnoreCase(workMode) ? "normal" : "";
    }

    private static String required(String raw, String field) {
        String result = value(raw, "");
        if (result.isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return result;
    }

    private static String value(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw.trim();
    }
}
