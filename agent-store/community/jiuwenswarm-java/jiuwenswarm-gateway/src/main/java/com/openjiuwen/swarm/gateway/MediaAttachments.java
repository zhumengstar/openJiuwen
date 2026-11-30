/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Helpers for normalizing browser-uploaded media attachments.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.media_attachments} module. The frontend sends
 * images as base64 for cross-platform browser compatibility; the gateway stores images under the
 * current session and returns structured image file records so downstream multimodal rails can
 * load images from these paths without sending long base64 payloads through normal text context.
 *
 * @since 0.2.5
 */
public final class MediaAttachments {

    private MediaAttachments() {
    }

    private static final Map<String, String> SUPPORTED_IMAGE_MIME_TYPES = Map.of(
            "image/png", ".png",
            "image/jpeg", ".jpg",
            "image/webp", ".webp",
            "image/gif", ".gif");

    private static final Set<String> SUPPORTED_IMAGE_SUFFIXES =
            Set.copyOf(SUPPORTED_IMAGE_MIME_TYPES.values());

    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final int MAX_IMAGE_COUNT = 8;

    /**
     * Validate browser media_items, persist images, and enrich the chat params.
     *
     * <p>Mutates {@code params} in place (mirrors Python's {@code normalize_chat_media_attachments}).
     *
     * @param params    chat params dict
     * @param sessionId session id (nullable)
     * @since 0.2.5
     */
    public static void normalizeChatMediaAttachments(Map<String, Object> params, String sessionId) {
        normalizeChatMediaAttachments(params, com.openjiuwen.swarm.common.Paths.getAgentSessionsDir(), sessionId);
    }

    /**
     * Same as {@link #normalizeChatMediaAttachments(Map, String)} against an injected sessions
     * directory (test seam).
     */
    static void normalizeChatMediaAttachments(
            Map<String, Object> params, Path sessionsDir, String sessionId) {
        Object rawItems = params.get("media_items");
        if (!(rawItems instanceof List<?>) || ((List<?>) rawItems).isEmpty()) {
            return;
        }
        List<Map<String, Object>> stored = storeImageItems((List<?>) rawItems, sessionsDir, sessionId);

        if (stored.isEmpty()) {
            params.remove("media_items");
            return;
        }

        params.put("media_items", stored);
        Object filesObj = params.get("files");
        Map<String, Object> files;
        if (!(filesObj instanceof Map<?, ?>)) {
            files = new LinkedHashMap<>();
        } else {
            files = new LinkedHashMap<>((Map<String, ?>) filesObj);
        }
        List<Map<String, Object>> uploadedImages = new ArrayList<>();
        for (Map<String, Object> item : stored) {
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("filename", item.get("filename"));
            record.put("path", item.get("path"));
            record.put("mime_type", item.get("mime_type"));
            record.put("size_bytes", item.get("size_bytes"));
            uploadedImages.add(record);
        }
        files.put("uploaded_images", uploadedImages);
        params.put("files", files);
    }

    /**
     * Handle a {@code media.persist} request: persist every valid image item and build the
     * response payload.
     *
     * <p>Invalid items are skipped rather than failing the request, mirroring Python's suppressed
     * per-item errors; an all-invalid request therefore yields an empty {@code media_items} list.
     *
     * @param params    request params with a {@code media_items} list
     * @param sessionId session id (nullable)
     * @return response payload with {@code media_items} records and {@code files.uploaded_images}
     * @since 0.2.5
     */
    public static Map<String, Object> persistChatMedia(Map<String, Object> params, String sessionId) {
        return persistChatMedia(params, com.openjiuwen.swarm.common.Paths.getAgentSessionsDir(), sessionId);
    }

    /**
     * Same as {@link #persistChatMedia(Map, String)} against an injected sessions directory
     * (test seam).
     */
    static Map<String, Object> persistChatMedia(
            Map<String, Object> params, Path sessionsDir, String sessionId) {
        Object rawItems = params.get("media_items");
        List<Map<String, Object>> stored = storeImageItems(
                rawItems instanceof List<?> items ? items : List.of(), sessionsDir, sessionId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("media_items", stored);
        if (!stored.isEmpty()) {
            List<Map<String, Object>> uploadedImages = new ArrayList<>();
            for (Map<String, Object> item : stored) {
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("filename", item.get("filename"));
                record.put("path", item.get("path"));
                record.put("mime_type", item.get("mime_type"));
                record.put("size_bytes", item.get("size_bytes"));
                uploadedImages.add(record);
            }
            Map<String, Object> files = new LinkedHashMap<>();
            files.put("uploaded_images", uploadedImages);
            response.put("files", files);
        }
        return response;
    }

    /**
     * Persist valid image items under the current session's uploads directory.
     *
     * @param items     raw media items; non-map, non-image and undecodable items are skipped
     * @param sessionId session id (nullable)
     * @return stored records, at most 8 entries
     * @since 0.2.5
     */
    public static List<Map<String, Object>> persistImageItems(List<?> items, String sessionId) {
        return storeImageItems(items, com.openjiuwen.swarm.common.Paths.getAgentSessionsDir(), sessionId);
    }

    static List<Map<String, Object>> storeImageItems(List<?> items, Path sessionsDir, String sessionId) {
        List<Map<String, Object>> stored = new ArrayList<>();
        if (items == null || items.isEmpty()) {
            return stored;
        }
        int limit = Math.min(items.size(), MAX_IMAGE_COUNT);
        for (int index = 0; index < limit; index++) {
            Object item = items.get(index);
            if (!(item instanceof Map<?, ?> itemMap) || !"image".equals(itemMap.get("type"))) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> imageItem = (Map<String, Object>) itemMap;
            Map<String, Object> storedItem = storeImageItem(imageItem, sessionsDir, sessionId, index);
            if (storedItem != null) {
                stored.add(storedItem);
            }
        }
        return stored;
    }

    /**
     * Validate a single image item, decode base64, persist to disk, and return a structured record.
     *
     * @param item        image item dict
     * @param sessionsDir agent sessions directory backing the upload storage
     * @param sessionId   session id
     * @param index       item index (for fallback filename)
     * @return stored record, or {@code null} if the item is invalid
     */
    private static Map<String, Object> storeImageItem(
            Map<String, Object> item, Path sessionsDir, String sessionId, int index) {
        Object mimeObj = item.get("mimeType");
        if (mimeObj == null) {
            mimeObj = item.get("mime_type");
        }
        String mimeType = String.valueOf(mimeObj).toLowerCase(Locale.ROOT).strip();
        String suffix = SUPPORTED_IMAGE_MIME_TYPES.get(mimeType);
        if (suffix == null) {
            return null;
        }

        Object rawBase64 = item.get("base64Data");
        if (rawBase64 == null) {
            rawBase64 = item.get("base64_data");
        }
        if (!(rawBase64 instanceof String) || ((String) rawBase64).isBlank()) {
            return null;
        }
        byte[] data;
        try {
            data = Base64.getMimeDecoder().decode((String) rawBase64);
        } catch (IllegalArgumentException e) {
            // Python uses suppress(binascii.Error); invalid base64 is skipped.
            return null;
        }
        if (data.length == 0 || data.length > MAX_IMAGE_BYTES) {
            return null;
        }

        Path uploadDir = sessionsDir
                .resolve(UploadStorage.safeSessionDirname(sessionId))
                .resolve("uploads");
        try {
            Files.createDirectories(uploadDir);
        } catch (IOException e) {
            return null;
        }

        Object filenameObj = item.get("filename");
        String filenameHint = filenameObj != null ? String.valueOf(filenameObj) : "";
        String fallback = "image-" + (index + 1) + suffix;
        String filename = UploadStorage.safeUploadFilename(
                filenameHint.isEmpty() ? fallback : filenameHint, fallback);

        String lowerName = filename.toLowerCase(Locale.ROOT);
        String nameSuffix = lowerName.lastIndexOf('.') > 0
                ? lowerName.substring(lowerName.lastIndexOf('.'))
                : "";
        if (!SUPPORTED_IMAGE_SUFFIXES.contains(nameSuffix)) {
            filename = filename + suffix;
        }
        Path path = UploadStorage.uniqueUploadPath(uploadDir.resolve(filename));
        try {
            Files.write(path, data);
        } catch (IOException e) {
            return null;
        }

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("type", "image");
        record.put("filename", path.getFileName().toString());
        record.put("mime_type", mimeType);
        record.put("path", path.toString());
        record.put("size_bytes", data.length);
        return record;
    }

    /**
     * Handle a {@code media.discard} request: delete one previously persisted upload.
     *
     * @param params    request params with the stored {@code path}
     * @param sessionId session id (nullable)
     * @return {@code true} when the file was deleted
     * @since 0.2.5
     */
    public static boolean discardChatMedia(Map<String, Object> params, String sessionId) {
        Object rawPath = params.get("path");
        if (!(rawPath instanceof String raw) || raw.isBlank()) {
            return false;
        }
        return discardUpload(raw, com.openjiuwen.swarm.common.Paths.getAgentSessionsDir(), sessionId);
    }

    static boolean discardUpload(String rawPath, Path sessionsDir, String sessionId) {
        Path uploadsDir = sessionsDir
                .resolve(UploadStorage.safeSessionDirname(sessionId))
                .resolve("uploads")
                .normalize();
        Path candidate = Paths.get(rawPath).normalize();
        Path resolved = (candidate.isAbsolute() ? candidate : uploadsDir.resolve(candidate)).normalize();
        if (!resolved.startsWith(uploadsDir) || resolved.equals(uploadsDir)) {
            return false;
        }
        try {
            if (!Files.isRegularFile(resolved)) {
                return false;
            }
            if (!resolved.toRealPath().startsWith(uploadsDir.toRealPath())) {
                return false;
            }
            return Files.deleteIfExists(resolved);
        } catch (IOException e) {
            return false;
        }
    }
}
