/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.router;

import java.nio.file.Path;
import java.util.Map;

/** File-transfer path and authorization normalization shared by AgentOS channels. */
public final class AgentOsFilePaths {
    public static final String ROOT = "/home/agentos";
    public static final long MAX_UPLOAD_BYTES = 50L * 1024 * 1024;
    private AgentOsFilePaths() { }

    public static String uploadPath(String path, String directoryPrefix) {
        String relative = normalizeSeparators(path);
        if (relative.isBlank() || ".".equals(relative) || "/".equals(relative)) {
            throw new AgentOsFileTransferException("path is required", "BAD_REQUEST");
        }
        if (relative.startsWith("/")) {
            throw new AgentOsFileTransferException(
                    "upload path must be relative (AgentOS prefixes /home/agentos)", "BAD_REQUEST");
        }
        Path parsed = Path.of(relative).normalize();
        if (containsTraversal(relative) || parsed.isAbsolute()) {
            throw new AgentOsFileTransferException("path must not contain '..'", "BAD_REQUEST");
        }
        String prefix = normalizePrefix(directoryPrefix);
        String combined = prefix.isEmpty() ? parsed.toString() : Path.of(prefix).resolve(parsed).toString();
        return ROOT + "/" + combined.replace('\\', '/');
    }

    public static String downloadPath(String path) {
        String value = normalizeSeparators(path);
        if (value.isBlank()) throw new AgentOsFileTransferException("path is required", "BAD_REQUEST");
        if (!value.startsWith("/")) {
            throw new AgentOsFileTransferException("download path must be absolute", "BAD_REQUEST");
        }
        if (containsTraversal(value)) throw new AgentOsFileTransferException("path must not contain '..'", "BAD_REQUEST");
        String normalized = Path.of(value).normalize().toString().replace('\\', '/');
        if (!ROOT.equals(normalized) && !normalized.startsWith(ROOT + "/")) {
            throw new AgentOsFileTransferException("path must be under " + ROOT, "BAD_REQUEST");
        }
        return normalized;
    }

    public static void enforceUploadSize(byte[] data) {
        long size = data == null ? 0 : data.length;
        if (size > MAX_UPLOAD_BYTES) {
            throw new AgentOsFileTransferException(
                    "file size exceeds " + MAX_UPLOAD_BYTES + " bytes limit", "file_too_large");
        }
    }

    public static Map<String, String> authHeaders(Map<String, String> headers) {
        if (headers == null) return Map.of();
        String authorization = find(headers, "authorization");
        if (!authorization.isBlank()) return Map.of("Authorization", authorization);
        String token = find(headers, "x-token");
        return token.isBlank() ? Map.of() : Map.of("Authorization", "Bearer " + token);
    }

    public static Map<String, String> authHeaders(String token) {
        String value = token == null ? "" : token.strip();
        if (value.isEmpty()) return Map.of();
        return Map.of("Authorization", value.toLowerCase().startsWith("bearer ") ? value : "Bearer " + value);
    }

    private static String normalizePrefix(String value) {
        String prefix = normalizeSeparators(value);
        if (prefix.isBlank() || ".".equals(prefix)) return "";
        if (prefix.startsWith("/") || containsTraversal(prefix)) {
            throw new AgentOsFileTransferException("path must not contain '..'", "BAD_REQUEST");
        }
        return Path.of(prefix).normalize().toString().replace('\\', '/');
    }
    private static boolean containsTraversal(String value) {
        for (String part : value.split("/")) if ("..".equals(part)) return true;
        return false;
    }
    private static String normalizeSeparators(String value) {
        return value == null ? "" : value.strip().replace('\\', '/');
    }
    private static String find(Map<String, String> headers, String key) {
        return headers.entrySet().stream().filter(item -> key.equalsIgnoreCase(item.getKey()))
                .map(Map.Entry::getValue).filter(value -> value != null).findFirst().orElse("").strip();
    }
}
