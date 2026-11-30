/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

/**
 * One file system entry inside the sandbox.
 *
 * @param path absolute path inside the sandbox
 * @param name last path segment
 * @param directory whether the entry is a directory
 * @param size size in bytes, {@code 0} for directories
 * @param modifiedTime ISO-8601 instant of the last modification, or an empty string when unknown
 * @since 0.1.3
 */
public record FileEntry(String path, String name, boolean directory, long size, String modifiedTime) {
    /**
     * Normalizes a missing modification time to an empty string.
     *
     * @param path absolute path
     * @param name last path segment
     * @param directory whether the entry is a directory
     * @param size size in bytes
     * @param modifiedTime ISO-8601 instant or {@code null}
     */
    public FileEntry {
        modifiedTime = modifiedTime == null ? "" : modifiedTime;
    }

    /**
     * Returns the last segment of a slash-separated path.
     *
     * @param path slash-separated path
     * @return last segment, or the path itself when it has no separator
     */
    public static String nameOf(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String trimmed = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        int slash = trimmed.lastIndexOf('/');
        return slash < 0 ? trimmed : trimmed.substring(slash + 1);
    }
}
