/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Validates model-supplied local or remote media references before data leaves the process. */
final class ToolResourcePolicy {
    private static final long MAX_LOCAL_MEDIA_BYTES = 100L * 1024L * 1024L;
    private final Path workspaceRoot;

    ToolResourcePolicy(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
    }

    String validate(String value) throws Exception {
        String candidate = value == null ? "" : value.strip();
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
            return WebToolProvider.validatePublicUri(candidate).toASCIIString();
        }
        Path relative = Path.of(candidate);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("absolute media paths are not allowed");
        }
        Path target = workspaceRoot.resolve(relative).normalize();
        if (!target.startsWith(workspaceRoot) || Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("media path must be a regular workspace file");
        }
        Path real = target.toRealPath();
        if (!real.startsWith(workspaceRoot.toRealPath())) {
            throw new IllegalArgumentException("media path escapes the workspace");
        }
        if (Files.size(real) > MAX_LOCAL_MEDIA_BYTES) {
            throw new IllegalArgumentException("media file exceeds 100 MiB");
        }
        return real.toString();
    }
}
