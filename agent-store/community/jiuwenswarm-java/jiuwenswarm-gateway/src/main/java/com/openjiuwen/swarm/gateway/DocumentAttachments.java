/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Helpers for normalizing browser document attachments.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.document_attachments} module. Documents are not
 * persisted or parsed: the client supplies a local absolute path, which is validated against the
 * extension blacklist and returned for the main chat as an {@code @path} reference.
 *
 * @since 0.2.5
 */
public final class DocumentAttachments {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentAttachments.class);

    private DocumentAttachments() {
    }

    /**
     * Executable / script / package types rejected by document upload.
     */
    private static final Set<String> FORBIDDEN_DOCUMENT_EXTENSIONS = Set.of(
            ".exe", ".dll", ".msi", ".scr", ".bat", ".cmd", ".ps1", ".vbs", ".wsf", ".hta",
            ".jar", ".lnk", ".bin", ".so", ".dylib", ".app", ".dmg", ".pkg", ".command",
            ".scpt", ".scptd", ".workflow", ".xpc", ".bundle", ".framework", ".kext",
            ".prefpane", ".saver", ".component");

    /**
     * Return sorted list of forbidden upload extensions.
     *
     * @return sorted forbidden extensions
     * @since 0.2.5
     */
    public static List<String> forbiddenFormats() {
        return new ArrayList<>(new TreeSet<>(FORBIDDEN_DOCUMENT_EXTENSIONS));
    }

    /**
     * Extract the lowercased suffix from a filename.
     */
    private static String documentSuffix(String filename) {
        if (filename == null) {
            return "";
        }
        Path name = Paths.get(filename).getFileName();
        String nameStr = name != null ? name.toString() : "";
        int dot = nameStr.lastIndexOf('.');
        return dot > 0 ? nameStr.substring(dot).toLowerCase(Locale.ROOT) : "";
    }

    /**
     * Return {@code true} when the file extension is on the upload blacklist.
     *
     * @param filename filename (nullable); ignored if {@code suffix} is provided
     * @param suffix   explicit suffix (nullable); takes precedence over {@code filename}
     * @return whether the extension is forbidden
     * @since 0.2.5
     */
    public static boolean isForbiddenDocument(String filename, String suffix) {
        String ext = suffix != null ? suffix : documentSuffix(filename);
        if (ext == null) {
            ext = "";
        }
        ext = ext.toLowerCase(Locale.ROOT);
        if (!ext.isEmpty() && !ext.startsWith(".")) {
            ext = "." + ext;
        }
        return FORBIDDEN_DOCUMENT_EXTENSIONS.contains(ext);
    }

    /**
     * Return {@code true} when the filename is allowed for document upload (not blacklisted).
     *
     * @param filename filename (nullable)
     * @return whether the document is supported
     * @since 0.2.5
     */
    public static boolean isSupportedDocument(String filename) {
        if (filename == null) {
            return false;
        }
        String name = Paths.get(filename).getFileName().toString().strip();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            return false;
        }
        return !isForbiddenDocument(name, null);
    }

    /**
     * Validate document items by local path; do not write or parse content.
     *
     * <p>Accepts either {@code params.get("documents")} or {@code params.get("media_items")}
     * entries with {@code type == "document"}. Each item must provide an existing local
     * {@code path} (absolute or expandable) plus filename/mime metadata.
     *
     * <p>Mutates and returns {@code params} with:
     * <ul>
     *   <li>{@code media_items}: document records pointing at the original local path</li>
     *   <li>{@code files.uploaded_documents}: lightweight path metadata for chat.send</li>
     * </ul>
     *
     * @param params chat params dict
     * @return the mutated params dict
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> persistAndParseDocuments(Map<String, Object> params) {
        List<Map<String, Object>> rawItems = collectDocumentItems(params);
        if (rawItems.isEmpty()) {
            params.remove("documents");
            return params;
        }

        List<Map<String, Object>> stored = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();

        for (int index = 0; index < rawItems.size(); index++) {
            Map<String, Object> item = rawItems.get(index);
            try {
                Map<String, Object> storedItem = resolveDocumentItem(item, index);
                if (storedItem != null) {
                    stored.add(storedItem);
                }
            } catch (Exception exc) {
                // FileNotFoundError (java.nio.file.NoSuchFileException) is an IOException subclass.
                String filename = String.valueOf(item.getOrDefault(
                        item.get("filename") != null ? "filename" : "name", ""));
                if (filename.isEmpty() && item.get("name") != null) {
                    filename = String.valueOf(item.get("name"));
                }
                LOG.warn("[document.persist] rejected item {}: {}", index, exc.getMessage());
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("index", index);
                err.put("filename", filename);
                err.put("error", exc.getMessage());
                errors.add(err);
            }
        }

        if (!stored.isEmpty()) {
            // Keep previously persisted images if caller mixed them in; only replace documents.
            List<Map<String, Object>> keptImages = new ArrayList<>();
            Object existingMedia = params.get("media_items");
            if (existingMedia instanceof List<?>) {
                for (Object entry : (List<?>) existingMedia) {
                    if (entry instanceof Map<?, ?> m
                            && "image".equals(m.get("type"))
                            && m.get("path") != null) {
                        keptImages.add((Map<String, Object>) m);
                    }
                }
            }
            List<Map<String, Object>> combined = new ArrayList<>(keptImages);
            combined.addAll(stored);
            params.put("media_items", combined);

            Object filesObj = params.get("files");
            Map<String, Object> files;
            if (!(filesObj instanceof Map<?, ?>)) {
                files = new LinkedHashMap<>();
            } else {
                files = new LinkedHashMap<>((Map<String, ?>) filesObj);
            }
            List<Map<String, Object>> uploadedDocuments = new ArrayList<>();
            for (Map<String, Object> item : stored) {
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("filename", item.get("filename"));
                record.put("path", item.get("path"));
                Object originalPath = item.get("original_path");
                if (originalPath == null) {
                    originalPath = item.get("path");
                }
                record.put("original_path", originalPath);
                record.put("mime_type", item.get("mime_type"));
                record.put("size_bytes", item.get("size_bytes"));
                uploadedDocuments.add(record);
            }
            files.put("uploaded_documents", uploadedDocuments);
            params.put("files", files);
        } else {
            params.remove("documents");
        }

        if (!errors.isEmpty()) {
            params.put("document_errors", errors);
        }
        params.put("forbidden_formats", forbiddenFormats());
        return params;
    }

    /**
     * Collect document items from both {@code documents} and {@code media_items} lists.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> collectDocumentItems(Map<String, Object> params) {
        List<Map<String, Object>> items = new ArrayList<>();

        Object documents = params.get("documents");
        if (documents instanceof List<?>) {
            for (Object item : (List<?>) documents) {
                if (item instanceof Map<?, ?>) {
                    items.add((Map<String, Object>) item);
                }
            }
        }

        Object mediaItems = params.get("media_items");
        if (mediaItems instanceof List<?>) {
            for (Object item : (List<?>) mediaItems) {
                if (!(item instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> itemMap = (Map<String, Object>) item;
                Object itemType = itemMap.get("type");
                String filename = String.valueOf(itemMap.getOrDefault(
                        itemMap.get("filename") != null ? "filename" : "name", ""));
                if (filename.isEmpty() && itemMap.get("name") != null) {
                    filename = String.valueOf(itemMap.get("name"));
                }
                if (filename.isEmpty() && itemMap.get("path") != null) {
                    filename = String.valueOf(itemMap.get("path"));
                }
                if ("document".equals(itemType)
                        || (itemType == null && isSupportedDocument(filename))) {
                    items.add(itemMap);
                }
            }
        }
        return items;
    }

    /**
     * Resolve a single document item: validate path, check blacklist, stat file size.
     */
    private static Map<String, Object> resolveDocumentItem(Map<String, Object> item, int index)
            throws Exception {
        String filenameHint = String.valueOf(item.getOrDefault(
                item.get("filename") != null ? "filename" : "name", ""));
        if (filenameHint.isEmpty() && item.get("name") != null) {
            filenameHint = String.valueOf(item.get("name"));
        }
        Object mimeObj = item.get("mimeType");
        if (mimeObj == null) {
            mimeObj = item.get("mime_type");
        }
        String mimeType = String.valueOf(mimeObj).toLowerCase(Locale.ROOT).strip();

        Object pathObj = item.get("path");
        if (pathObj == null) {
            pathObj = item.get("original_path");
        }
        if (pathObj == null) {
            pathObj = item.get("originalPath");
        }
        String rawPath = pathObj != null ? String.valueOf(pathObj).strip() : "";
        if (rawPath.isEmpty()) {
            throw new IllegalArgumentException(
                    "Missing local path for document upload; base64 persist is no longer supported");
        }

        Path path;
        try {
            path = Paths.get(rawPath).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid path: " + rawPath);
        }

        if (!Files.isRegularFile(path)) {
            throw new java.nio.file.NoSuchFileException("File not found: " + path);
        }

        String filename = !filenameHint.isEmpty() ? filenameHint
                : path.getFileName() != null ? path.getFileName().toString()
                : "document-" + (index + 1);
        String pathName = path.getFileName() != null ? path.getFileName().toString() : "";
        if (isForbiddenDocument(filename, null) || isForbiddenDocument(pathName, null)) {
            throw new IllegalArgumentException(
                    "Forbidden document type: filename=" + filename + " path=" + pathName
                            + ". Forbidden: " + forbiddenFormats());
        }

        long size;
        try {
            size = Files.size(path);
        } catch (Exception e) {
            size = 0;
        }

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("type", "document");
        record.put("filename", Paths.get(filename).getFileName().toString());
        record.put("mime_type", mimeType.isEmpty() ? "application/octet-stream" : mimeType);
        record.put("path", path.toString());
        record.put("original_path", path.toString());
        record.put("size_bytes", size);
        return record;
    }
}
