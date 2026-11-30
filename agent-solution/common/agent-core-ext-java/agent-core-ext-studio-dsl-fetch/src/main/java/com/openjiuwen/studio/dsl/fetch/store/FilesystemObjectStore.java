/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Local directory mirror of OBS keys: {@code root/objectKey} → file bytes.
 *
 * <p><strong>Test / offline mirror stub only</strong> — not the default production ObjectStore
 * (FEAT-031 §4 / L2: default is {@link S3CompatibleObjectStore}).
 *
 * @since 0.1.1
 */
public final class FilesystemObjectStore implements ObjectStore {
    private final Path root;

    /**
     * Creates a new FilesystemObjectStore instance.
     *
     * @param root Path value
     */
    public FilesystemObjectStore(Path root) {
        if (root == null) {
            throw new FetchException("FETCH_OBS_UNAVAILABLE", "object store root is null");
        }
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public byte[] getObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            throw new FetchException("FETCH_OBS_KEY_MISSING", "empty object key");
        }
        String normalized = ObjectKeyNormalizer.toObjectKey(objectKey).orElse(null);
        if (normalized == null || normalized.isBlank()) {
            throw new FetchException(
                    "FETCH_OBS_KEY_MISSING", "empty object key after normalize: " + objectKey);
        }
        Path file = root.resolve(normalized).normalize();
        if (!file.startsWith(root)) {
            throw new FetchException(
                    "FETCH_OBS_KEY_MISSING", "object key escapes store root: " + objectKey);
        }
        if (!Files.isRegularFile(file)) {
            throw new FetchException(
                    "FETCH_OBS_KEY_MISSING", "object not found under " + root + ": " + objectKey);
        }
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            String kind = e.getClass().getSimpleName();
            throw new FetchException(
                    "FETCH_OBS_READ_FAILED",
                    "read object store at " + file + " (" + kind + ")",
                    e);
        }
    }
}
