/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.prompt;

import com.openjiuwen.swarm.common.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * User prompt helpers for multimodal image attachments.
 *
 * <p>Translates {@code prompt/user_prompt_builder.py}.
 *
 * <p>The Python version uses a {@code ContextVar} to bind image files to the current
 * Core model-call task. In Java, the equivalent is a {@link ThreadLocal} that holds
 * a list of normalized image-file maps; the caller must {@link #resetCurrent} after
 * the model call to avoid leaks.
 *
 * @since 0.2.5
 */
public final class UserPromptBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(UserPromptBuilder.class);

    public static final String IMAGE_CONTENT_OMITTED =
            "[Image content omitted from chat-model context. Use the original image "
                    + "path or a vision tool when image analysis is required.]";

    /**
     * Message-metadata key carrying the request's stored image-file records from the
     * adapter to {@code MultimodalImageRail}. Python binds the same records through a
     * {@code ContextVar}; Java forwards them on the ServeRequest's latest user message,
     * which the runtime copies into the agent invoke extras.
     */
    public static final String MULTIMODAL_IMAGE_FILES_METADATA_KEY = "_multimodal_image_files";

    private static final Set<String> IMAGE_CONTENT_TYPES = Set.of("image", "image_url", "input_image");
    private static final Set<String> VISION_INLINE_IMAGE_MIME_TYPES = Set.of(
            "image/png", "image/jpeg", "image/webp", "image/gif");
    private static final long MAX_VISION_INLINE_IMAGE_BYTES = 10L * 1024 * 1024;

    private static final ThreadLocal<List<Map<String, Object>>> CURRENT_IMAGE_FILES =
            ThreadLocal.withInitial(List::of);

    private UserPromptBuilder() {
    }

    /** Check if a content part is an image block. */
    @SuppressWarnings("unchecked")
    public static boolean isImageContentBlock(Object part) {
        if (!(part instanceof Map<?, ?> rawMap)) {
            return false;
        }
        Map<String, Object> partMap = (Map<String, Object>) rawMap;
        String blockType = String.valueOf(partMap.getOrDefault("type", "")).strip().toLowerCase();
        if (IMAGE_CONTENT_TYPES.contains(blockType)) {
            return true;
        }
        return partMap.containsKey("image_url") || partMap.containsKey("image");
    }

    /** Return normalized image-file records from a request payload. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> extractMultimodalImageFiles(Object params) {
        if (!(params instanceof Map<?, ?>)) {
            return List.of();
        }
        Map<String, Object> paramMap = (Map<String, Object>) params;
        List<Object> candidates = new ArrayList<>();

        Object rawMediaItems = paramMap.get("media_items");
        if (rawMediaItems instanceof List<?> list) {
            candidates.addAll(list);
        }

        Object filesObj = paramMap.get("files");
        if (filesObj instanceof Map<?, ?> files) {
            Map<String, Object> filesMap = (Map<String, Object>) files;
            Object uploadedImages = filesMap.get("uploaded_images");
            if (uploadedImages instanceof List<?> list) {
                candidates.addAll(list);
            }
        }

        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();
        for (Object item : candidates) {
            Map<String, Object> image = normalizeImageFile(item);
            if (image == null) {
                continue;
            }
            String path = (String) image.get("path");
            if (seenPaths.contains(path)) {
                continue;
            }
            seenPaths.add(path);
            normalized.add(image);
        }
        return normalized;
    }

    /** Bind request image files to the current thread's model-call context. */
    public static void setCurrentMultimodalImageFiles(List<Map<String, Object>> imageFiles) {
        CURRENT_IMAGE_FILES.set(normalizeImageFiles(imageFiles));
    }

    /**
     * Normalize the image-file records carried under
     * {@link #MULTIMODAL_IMAGE_FILES_METADATA_KEY} on a message metadata map.
     *
     * @param metadata message metadata map, or any object; non-map input yields no files
     * @return deduplicated normalized image-file records, never {@code null}
     */
    public static List<Map<String, Object>> imageFilesFromMetadata(Object metadata) {
        if (!(metadata instanceof Map<?, ?> metadataMap)) {
            return List.of();
        }
        Object rawFiles = metadataMap.get(MULTIMODAL_IMAGE_FILES_METADATA_KEY);
        if (!(rawFiles instanceof List<?> rawList)) {
            return List.of();
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();
        for (Object item : rawList) {
            Map<String, Object> image = normalizeImageFile(item);
            if (image == null) {
                continue;
            }
            String path = (String) image.get("path");
            if (!seenPaths.add(path)) {
                continue;
            }
            normalized.add(image);
        }
        return normalized;
    }

    /** Reset the thread-local image files (call after the model call completes). */
    public static void resetCurrent() {
        CURRENT_IMAGE_FILES.remove();
    }

    /** Return the image files bound to the current thread. */
    public static List<Map<String, Object>> currentMultimodalImageFiles() {
        return new ArrayList<>(CURRENT_IMAGE_FILES.get());
    }

    /**
     * Inject image content parts into the latest user message's content.
     *
     * @param messages   list of message maps (each with {@code role} and {@code content})
     * @param imageFiles optional image files (uses current thread-local if null)
     * @return a {@code [updatedMessages, injectedCount]} tuple
     */
    @SuppressWarnings("unchecked")
    public static Object[] prepareMultimodalImageMessages(
            List<Object> messages, List<Map<String, Object>> imageFiles) {
        List<Map<String, Object>> images = normalizeImageFiles(
                imageFiles != null ? imageFiles : currentMultimodalImageFiles());
        if (images.isEmpty()) {
            return new Object[]{messages, 0};
        }

        int targetIndex = latestUserMessageIndex(messages);
        if (targetIndex < 0) {
            return new Object[]{messages, 0};
        }

        Object message = messages.get(targetIndex);
        Object content;
        if (message instanceof Map<?, ?> msg) {
            content = ((Map<String, Object>) msg).get("content");
        } else {
            content = getAttribute(message, "content");
        }
        Object[] result = appendImageFilesToContent(content, images);
        Object updatedContent = result[0];
        int injected = (int) result[1];
        if (injected == 0) {
            return new Object[]{messages, 0};
        }

        List<Object> updatedMessages = new ArrayList<>(messages);
        updatedMessages.set(targetIndex, copyMessageWithContent(message, updatedContent));
        return new Object[]{updatedMessages, injected};
    }

    /**
     * Attach normalized image-file records to the latest user message's metadata.
     *
     * <p>The runtime forwards ServeRequest messages into the agent invoke extras, so
     * {@code MultimodalImageRail} resolves the records there at model-call time. The
     * records travel by reference; no base64 data is embedded.
     *
     * @param messages   ServeRequest message maps, mutated in place
     * @param imageFiles normalized image-file records
     * @return {@code true} when a user message was found and enriched
     */
    public static boolean attachImageFilesToLastUserMessage(
            List<Map<String, Object>> messages, List<Map<String, Object>> imageFiles) {
        if (messages == null || imageFiles == null || imageFiles.isEmpty()) {
            return false;
        }
        for (int index = messages.size() - 1; index >= 0; index--) {
            Object message = messages.get(index);
            if (!(message instanceof Map<?, ?> messageMap)
                    || !"user".equalsIgnoreCase(String.valueOf(messageMap.get("role")))) {
                continue;
            }
            Map<String, Object> messageMetadata = new HashMap<>();
            if (messageMap.get("metadata") instanceof Map<?, ?> existing) {
                for (Map.Entry<?, ?> entry : existing.entrySet()) {
                    if (entry.getKey() != null) {
                        messageMetadata.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
            }
            messageMetadata.put(MULTIMODAL_IMAGE_FILES_METADATA_KEY, List.copyOf(imageFiles));
            Map<String, Object> enriched = new HashMap<>();
            messageMap.forEach((key, item) -> {
                if (key != null) {
                    enriched.put(String.valueOf(key), item);
                }
            });
            enriched.put("metadata", messageMetadata);
            messages.set(index, enriched);
            return true;
        }
        return false;
    }

    /** Strip image content blocks from a content object. Returns {@code [sanitizedContent, removedCount]}. */
    @SuppressWarnings("unchecked")
    public static Object[] stripImageContentBlocks(Object content) {
        if (!(content instanceof List<?> list)) {
            return new Object[]{content, 0};
        }

        List<Object> keptParts = new ArrayList<>();
        int removed = 0;
        for (Object part : list) {
            if (isImageContentBlock(part)) {
                removed++;
            } else {
                keptParts.add(part);
            }
        }

        if (removed == 0) {
            return new Object[]{content, 0};
        }
        if (keptParts.isEmpty()) {
            return new Object[]{IMAGE_CONTENT_OMITTED, removed};
        }

        List<String> textParts = new ArrayList<>();
        for (Object part : keptParts) {
            String text = textFromContentPart(part);
            if (text == null) {
                return new Object[]{keptParts, removed};
            }
            if (!text.isEmpty()) {
                textParts.add(text);
            }
        }
        String joined = String.join("\n", textParts).strip();
        return new Object[]{joined.isEmpty() ? IMAGE_CONTENT_OMITTED : joined, removed};
    }

    // ── internal helpers ──────────────────────────────────────────────

    private static List<Map<String, Object>> normalizeImageFiles(List<Map<String, Object>> imageFiles) {
        if (imageFiles == null) {
            return List.of();
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();
        for (Map<String, Object> item : imageFiles) {
            Map<String, Object> image = normalizeImageFile(item);
            if (image == null) {
                continue;
            }
            String path = (String) image.get("path");
            if (seenPaths.contains(path)) {
                continue;
            }
            seenPaths.add(path);
            normalized.add(image);
        }
        return normalized;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeImageFile(Object item) {
        if (!(item instanceof Map<?, ?> rawItem)) {
            return null;
        }
        Map<String, Object> itemMap = (Map<String, Object>) rawItem;
        Object itemType = itemMap.get("type");
        if (itemType != null && !"image".equals(itemType)) {
            return null;
        }

        String path = String.valueOf(itemMap.getOrDefault("path", "")).strip();
        if (path.isEmpty()) {
            return null;
        }

        String mimeType = String.valueOf(
                itemMap.getOrDefault("mime_type",
                        itemMap.getOrDefault("mimeType", ""))).strip().toLowerCase();
        if (mimeType.isEmpty()) {
            mimeType = guessMimeType(path);
        }
        if (!VISION_INLINE_IMAGE_MIME_TYPES.contains(mimeType)) {
            return null;
        }

        String filename = String.valueOf(itemMap.getOrDefault("filename",
                Paths.get(path).getFileName().toString())).strip();
        if (filename.isEmpty()) {
            filename = Paths.get(path).getFileName().toString();
        }

        Map<String, Object> image = new HashMap<>();
        image.put("type", "image");
        image.put("filename", filename);
        image.put("path", path);
        image.put("mime_type", mimeType);
        Object sizeBytes = itemMap.get("size_bytes");
        if (sizeBytes instanceof Integer) {
            image.put("size_bytes", sizeBytes);
        }
        return image;
    }

    private static int latestUserMessageIndex(List<Object> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (isUserMessage(messages.get(i))) {
                return i;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static boolean isUserMessage(Object message) {
        Object role;
        if (message instanceof Map<?, ?> msg) {
            role = ((Map<String, Object>) msg).get("role");
        } else {
            role = getAttribute(message, "role");
        }
        if (role != null && "user".equalsIgnoreCase(String.valueOf(role))) {
            return true;
        }
        return message != null && message.getClass().getSimpleName().equals("UserMessage");
    }

    @SuppressWarnings("unchecked")
    private static Object[] appendImageFilesToContent(Object content, List<Map<String, Object>> imageFiles) {
        List<Object> imageUrlParts = new ArrayList<>();
        List<Map<String, Object>> injectedFiles = new ArrayList<>();
        for (Map<String, Object> imageFile : imageFiles) {
            String dataUri = imageDataUriFromPath(
                    (String) imageFile.get("path"), (String) imageFile.get("mime_type"));
            if (appendImageUrlPart(imageUrlParts, dataUri)) {
                injectedFiles.add(imageFile);
            }
        }
        if (injectedFiles.isEmpty()) {
            return new Object[]{content, 0};
        }

        List<Object> parts = new ArrayList<>();
        Map<String, Object> textPart = new HashMap<>();
        textPart.put("type", "text");
        textPart.put("text", buildQueryFileText(content, injectedFiles));
        parts.add(textPart);
        parts.addAll(imageUrlParts);
        return new Object[]{parts, injectedFiles.size()};
    }

    private static String buildQueryFileText(Object content, List<Map<String, Object>> imageFiles) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("query", contentToQueryText(content));

        List<Map<String, Object>> fileList = new ArrayList<>();
        for (Map<String, Object> imageFile : imageFiles) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("filename", imageFile.get("filename"));
            entry.put("path", imageFile.get("path"));
            entry.put("mime_type", imageFile.get("mime_type"));
            fileList.add(entry);
        }
        payload.put("file", fileList);
        return Json.stringify(payload);
    }

    @SuppressWarnings("unchecked")
    private static String contentToQueryText(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof List<?> list) {
            List<String> texts = new ArrayList<>();
            for (Object part : list) {
                String text = textFromContentPart(part);
                if (text != null && !text.isEmpty()) {
                    texts.add(text);
                }
            }
            return String.join("\n", texts);
        }
        return String.valueOf(content);
    }

    @SuppressWarnings("unchecked")
    private static String textFromContentPart(Object part) {
        if (part instanceof String s) {
            return s;
        }
        if (part instanceof Map<?, ?> map) {
            Object text = ((Map<String, Object>) map).get("text");
            if (text instanceof String s) {
                return s;
            }
        }
        return null;
    }

    private static String imageDataUriFromPath(String pathText, String mimeType) {
        if (pathText == null || pathText.isBlank()) {
            return "";
        }
        Path path = Paths.get(pathText.strip());
        if (!Files.isRegularFile(path)) {
            return "";
        }
        if (!VISION_INLINE_IMAGE_MIME_TYPES.contains(mimeType)) {
            return "";
        }
        try {
            // VisionImageEncoder downscales and re-encodes oversized images so the
            // inline base64 payload stays within the vision-context budget.
            return VisionImageEncoder.toDataUrl(path, mimeType);
        } catch (Exception e) {
            LOG.warn("[UserPromptBuilder] Skipped undecodable inline image {}: {}",
                    path.getFileName(), e.getMessage());
            return "";
        }
    }

    private static boolean appendImageUrlPart(List<Object> parts, String dataUri) {
        if (dataUri == null || !dataUri.startsWith("data:image/")) {
            return false;
        }
        Map<String, Object> part = new HashMap<>();
        part.put("type", "image_url");
        part.put("image_url", Map.of("url", dataUri));
        parts.add(part);
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Object copyMessageWithContent(Object message, Object content) {
        if (message instanceof com.openjiuwen.core.foundation.llm.schema.BaseMessage base) {
            // Model-call messages are live context objects; the copy keeps image parts
            // transient so persisted history stays text-only.
            return new com.openjiuwen.core.foundation.llm.schema.BaseMessage(
                    base.getRole(), content, base.getName(), base.getMetadata());
        }
        if (message instanceof Map<?, ?> msg) {
            Map<String, Object> updated = new HashMap<>((Map<String, Object>) msg);
            updated.put("content", content);
            return updated;
        }
        // For non-map messages, try reflection-free attribute set via a shallow copy.
        // If the message type has a model_copy equivalent, callers should adapt it.
        LOG.warn("[UserPromptBuilder] copyMessageWithContent: non-map message type {} — "
                + "content not updated", message.getClass().getSimpleName());
        return message;
    }

    /**
     * Read an attribute by declared field walking up the class hierarchy, then by
     * getter. Message subclasses such as {@code UserMessage} declare their fields on
     * {@link BaseMessage}, so a same-class-only field lookup returns null.
     */
    private static Object getAttribute(Object obj, String name) {
        if (obj == null || name == null) {
            return null;
        }
        for (Class<?> type = obj.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            try {
                var field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(obj);
            } catch (NoSuchFieldException e) {
                // walk up the hierarchy
            } catch (IllegalAccessException e) {
                return null;
            }
        }
        String[] methodNames = {
                "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1),
                "is" + Character.toUpperCase(name.charAt(0)) + name.substring(1),
                name};
        for (String methodName : methodNames) {
            try {
                var method = obj.getClass().getMethod(methodName);
                return method.invoke(obj);
            } catch (NoSuchMethodException e) {
                // try next candidate
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static String guessMimeType(String path) {
        String lower = path.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        String probed = java.net.URLConnection.getFileNameMap().getContentTypeFor(path);
        return probed != null ? probed.toLowerCase() : "";
    }
}
