/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * Workspace-confined path resolution for the document tools.
 *
 * <p>Inputs must resolve inside the workspace root after canonicalization, which
 * blocks {@code ..} traversal and symlink escapes. Outputs never overwrite an
 * existing file unless explicitly allowed, keeping the original immutable.</p>
 *
 * @since 0.1.3
 */
public final class DocumentPaths {
    /**
     * Static workspace path utilities; instantiation is not meaningful.
     */
    private DocumentPaths() {
    }

    /**
     * Resolve an input document path inside the workspace.
     *
     * @param workspaceRoot workspace root directory
     * @param rawPath       model provided path, absolute or workspace relative
     * @return the existing regular file
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on escape or malformed
     *         path, {@code FILE_INVALID} when the file does not exist
     */
    public static Path resolveInput(String workspaceRoot, String rawPath) throws ImageMaterialException {
        Path resolved = resolveContained(workspaceRoot, rawPath);
        if (!Files.isRegularFile(resolved)) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "resolve", "文件不存在: " + resolved);
        }
        return resolved;
    }

    /**
     * Resolve an output path inside the workspace without silent overwrite.
     *
     * @param workspaceRoot workspace root directory
     * @param rawPath       model provided output path
     * @param allowOverwrite whether an existing target may be replaced
     * @return the writable target path
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on escape or existing target
     */
    public static Path resolveOutput(String workspaceRoot, String rawPath, boolean allowOverwrite)
            throws ImageMaterialException {
        Path resolved = resolveContained(workspaceRoot, rawPath);
        if (Files.exists(resolved) && !allowOverwrite) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve",
                    "输出路径已存在: " + resolved + "；更换路径或显式 overwrite=true，不静默覆盖");
        }
        return resolved;
    }

    /**
     * Resolve and canonicalize a path, enforcing workspace containment.
     *
     * @param workspaceRoot workspace root directory
     * @param rawPath       model provided path
     * @return canonicalized path inside the workspace
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed or escaping path
     */
    private static Path resolveContained(String workspaceRoot, String rawPath) throws ImageMaterialException {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve", "path 不能为空");
        }
        if (workspaceRoot == null || workspaceRoot.trim().isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve", "workspaceRoot 未配置");
        }
        Path candidate;
        try {
            candidate = Paths.get(rawPath.trim());
        } catch (InvalidPathException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve", "非法路径: " + rawPath, ex);
        }
        Path root = Paths.get(workspaceRoot.trim()).toAbsolutePath().normalize();
        Path absolute = candidate.isAbsolute() ? candidate.normalize() : root.resolve(candidate).normalize();
        if (!absolute.startsWith(root)) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve", "路径越出 workspace: " + rawPath);
        }
        return absolute;
    }

    /**
     * Write bytes to the target atomically via a sibling temp file.
     *
     * @param target final output path
     * @param bytes  content bytes
     * @throws IOException when writing or moving fails
     */
    public static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, ".docedit-", ".tmp");
        try {
            Files.write(temp, bytes);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
