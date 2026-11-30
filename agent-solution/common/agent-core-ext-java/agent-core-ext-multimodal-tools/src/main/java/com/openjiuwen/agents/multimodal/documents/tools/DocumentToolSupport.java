/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.DocumentPaths;
import com.openjiuwen.agents.multimodal.material.ImageMaterialService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Shared plumbing of the document tools: workspace-confined paths, byte budgets,
 * content-digest versions and new-version publication.
 *
 * @since 0.1.3
 */
public final class DocumentToolSupport {
    /** Default per-file byte budget for document operations. */
    public static final long DEFAULT_MAX_FILE_BYTES = 100L * 1024 * 1024;

    private final String workspaceRoot;
    private final long maxFileBytes;

    /**
     * Create the support with default budget.
     *
     * @param workspaceRoot workspace root directory for path confinement
     */
    public DocumentToolSupport(String workspaceRoot) {
        this(workspaceRoot, DEFAULT_MAX_FILE_BYTES);
    }

    /**
     * Create the support with an explicit budget.
     *
     * @param workspaceRoot workspace root directory
     * @param maxFileBytes  per-file byte budget
     */
    public DocumentToolSupport(String workspaceRoot, long maxFileBytes) {
        this.workspaceRoot = workspaceRoot;
        this.maxFileBytes = maxFileBytes;
    }

    /**
     * Resolve and budget-check an input document.
     *
     * @param rawPath model provided path
     * @return existing file inside the workspace
     * @throws ImageMaterialException with a structured reason on escape, absence or oversize
     */
    public Path input(String rawPath) throws ImageMaterialException {
        Path file = DocumentPaths.resolveInput(workspaceRoot, rawPath);
        try {
            long size = Files.size(file);
            if (size > maxFileBytes) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "resolve",
                        "文件超过预算 " + maxFileBytes + " 字节, 实际 " + size);
            }
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "resolve", ex.getMessage(), ex);
        }
        return file;
    }

    /**
     * Resolve an output path inside the workspace.
     *
     * @param rawPath      model provided path
     * @param allowOverwrite whether an existing target may be replaced
     * @return writable target path
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on escape or existing target
     */
    public Path output(String rawPath, boolean allowOverwrite) throws ImageMaterialException {
        return DocumentPaths.resolveOutput(workspaceRoot, rawPath, allowOverwrite);
    }

    /**
     * Detect the format of a resolved input file.
     *
     * @param file existing file
     * @return detection outcome
     * @throws ImageMaterialException with {@code FILE_INVALID} when unreadable
     */
    public DocumentFormats.Detection detect(Path file) throws ImageMaterialException {
        return DocumentFormats.detect(file);
    }

    /**
     * Compute the content digest version of a file.
     *
     * @param file existing file
     * @return SHA-256 hex digest
     * @throws ImageMaterialException with {@code FILE_INVALID} when unreadable
     */
    public String versionOf(Path file) throws ImageMaterialException {
        try {
            return ImageMaterialService.sha256Hex(Files.readAllBytes(file));
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "version", ex.getMessage(), ex);
        }
    }

    /**
     * Verify the optimistic version expectation of an edit call.
     *
     * @param file            input file
     * @param expectedVersion caller provided digest, empty to skip the check
     * @return the actual version digest
     * @throws ImageMaterialException with {@code VERSION_CONFLICT} on mismatch
     */
    public String checkExpectedVersion(Path file, Optional<String> expectedVersion) throws ImageMaterialException {
        String actual = versionOf(file);
        if (expectedVersion.isPresent() && !expectedVersion.get().equals(actual)) {
            throw new ImageMaterialException(MaterialReasons.VERSION_CONFLICT, "edit",
                    "版本冲突: expected=" + expectedVersion.get() + " actual=" + actual + "，原文件未被修改");
        }
        return actual;
    }

    /**
     * Publish a produced file as a new version with digest facts.
     *
     * @param target        written output file
     * @param parentVersion digest of the source version
     * @return facts with path, version and parentVersion
     * @throws ImageMaterialException with {@code FILE_INVALID} when the digest fails
     */
    public Map<String, Object> publish(Path target, String parentVersion) throws ImageMaterialException {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("output", target.toString());
        facts.put("version", versionOf(target));
        facts.put("parentVersion", parentVersion);
        return facts;
    }

    /**
     * Read a mandatory non-blank text parameter.
     *
     * @param inputs tool inputs
     * @param key    parameter name
     * @return the trimmed text
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when absent or blank
     */
    public static String requiredText(Map<String, Object> inputs, String key) throws ImageMaterialException {
        Object raw = inputs == null ? null : inputs.get(key);
        String value = raw == null ? "" : String.valueOf(raw).trim();
        if (value.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", key + " 不能为空");
        }
        return value;
    }

    /**
     * Read a boolean parameter with a default.
     *
     * @param inputs       tool inputs
     * @param key          parameter name
     * @param defaultValue fallback
     * @return the effective flag
     */
    public static boolean boolOr(Map<String, Object> inputs, String key, boolean defaultValue) {
        Object raw = inputs == null ? null : inputs.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean isFlag) {
            return isFlag.booleanValue();
        }
        return Boolean.parseBoolean(String.valueOf(raw).trim());
    }
}
