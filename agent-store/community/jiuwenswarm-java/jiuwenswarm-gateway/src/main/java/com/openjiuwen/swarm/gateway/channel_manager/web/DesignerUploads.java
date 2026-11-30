/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.Paths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Chunked canvas uploads used by the designer UI.
 *
 * @since 2026-11-06
 */
final class DesignerUploads {

    private static final int MAX_BYTES = 32 * 1024 * 1024;

    private DesignerUploads() {
    }

    static Map<String, Object> upload(Map<?, ?> rawParams) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (rawParams != null) {
            for (Map.Entry<?, ?> entry : rawParams.entrySet()) {
                params.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        String uploadId = text(params.get("upload_id"));
        String targetRelPath = text(params.get("target_rel_path")).replace('\\', '/');
        String data = text(params.get("data"));
        boolean last = Boolean.parseBoolean(text(params.get("final")));
        if (uploadId.isBlank() || targetRelPath.isBlank() || data.isBlank()) {
            throw new IllegalArgumentException("upload_id, target_rel_path and data are required");
        }
        if (!uploadId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("invalid upload_id");
        }
        Path root = Paths.getUserWorkspaceDir().toAbsolutePath().normalize();
        Path target = root.resolve(targetRelPath).normalize();
        if (!target.startsWith(root) || target.equals(root)) {
            throw new IllegalArgumentException("target_rel_path escapes the workspace");
        }
        Path part = root.resolve(targetRelPath + ".part-" + uploadId);
        try {
            Files.createDirectories(target.getParent());
            byte[] bytes = Base64.getDecoder().decode(data);
            long existing = Files.exists(part) ? Files.size(part) : 0L;
            if (existing + bytes.length > MAX_BYTES) {
                Files.deleteIfExists(part);
                throw new IllegalArgumentException("upload exceeds " + MAX_BYTES + " bytes");
            }
            Files.write(part, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (last) {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
                return Map.of("path", target.toString());
            }
            return Map.of("path", part.toString());
        } catch (IOException ex) {
            throw new IllegalStateException("failed to persist upload: " + ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw ex;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
