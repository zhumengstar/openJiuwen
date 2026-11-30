/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import com.openjiuwen.swarm.common.concurrent.Threads;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * File upload/download service for Feishu, backed by the lark OpenAPI.
 *
 * <p>Feishu resource download and upload endpoints are not connected yet. The service still
 * provides file-type mapping, MIME detection, and magic-number inspection used by callers.
 *
 * @since 0.2.0
 */
public class FeishuFileService {

    private static final Logger LOG = LoggerFactory.getLogger(FeishuFileService.class);

    // ── extension → Feishu file_type map ──────────────

    private static final Map<String, String> EXT_TO_FEISHU_FILE_TYPE = new LinkedHashMap<>();

    static {
        EXT_TO_FEISHU_FILE_TYPE.put(".opus", "opus");
        EXT_TO_FEISHU_FILE_TYPE.put(".mp3", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".wav", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".flac", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".ogg", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".aac", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".m4a", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".mp4", "mp4");
        EXT_TO_FEISHU_FILE_TYPE.put(".mov", "mp4");
        EXT_TO_FEISHU_FILE_TYPE.put(".avi", "mp4");
        EXT_TO_FEISHU_FILE_TYPE.put(".mkv", "mp4");
        EXT_TO_FEISHU_FILE_TYPE.put(".pdf", "pdf");
        EXT_TO_FEISHU_FILE_TYPE.put(".doc", "doc");
        EXT_TO_FEISHU_FILE_TYPE.put(".docx", "doc");
        EXT_TO_FEISHU_FILE_TYPE.put(".xls", "xls");
        EXT_TO_FEISHU_FILE_TYPE.put(".xlsx", "stream");
        EXT_TO_FEISHU_FILE_TYPE.put(".ppt", "ppt");
        EXT_TO_FEISHU_FILE_TYPE.put(".pptx", "stream");
    }

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            ".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp", ".tiff", ".svg");
    private static final Set<String> AUDIO_EXTENSIONS = Set.of(
            ".opus", ".mp3", ".wav", ".flac", ".ogg", ".aac", ".m4a");
    private static final Set<String> VIDEO_EXTENSIONS = Set.of(
            ".mp4", ".mov", ".avi", ".mkv", ".flv", ".wmv", ".webm");

    // ── fields ──────────────────────────────────────────

    private volatile Object apiClient;
    private final FeishuConfig config;
    private final String workspaceDir;
    private final Semaphore downloadSemaphore = new Semaphore(3);
    private final ExecutorService executor = Threads.newCachedDaemonExecutor("feishu-file-");

    // ── constructor ─────────────────────────────────────

    /**
     * @param apiClient    lark_oapi client (opaque — nullable until set)
     * @param config       Feishu channel config
     * @param workspaceDir workspace directory for downloaded files
     * @since 0.2.0
     */
    public FeishuFileService(Object apiClient, FeishuConfig config, String workspaceDir) {
        this.apiClient = apiClient;
        this.config = config;
        this.workspaceDir = workspaceDir != null ? workspaceDir : "";
    }

    /**
     * Refresh the lark API client.
     *
     * @param apiClient the lark_oapi client (opaque)
     * @since 0.2.0
     */
    public void setApiClient(Object apiClient) {
        this.apiClient = apiClient;
    }

    /**
     * Get the download timeout in seconds (defaults to 60).
     *
     * <p>Mirrors Python {@code _get_download_timeout}.
     *
     * @return download timeout in seconds
     * @since 0.2.0
     */
    public int getDownloadTimeout() {
        if (config != null && config.getDownloadTimeout() > 0) {
            return (int) config.getDownloadTimeout();
        }
        return 60;
    }

    // ── static helpers ──────────────────────────────────

    /**
     * Map a file's extension to the Feishu {@code file.create} file_type (default {@code "stream"}).
     *
     * @param filePath file path
     * @return Feishu file_type string
     * @since 0.2.0
     */
    public static String getFeishuFileType(String filePath) {
        String ext = extensionOf(filePath).toLowerCase();
        return EXT_TO_FEISHU_FILE_TYPE.getOrDefault(ext, "stream");
    }

    /**
     * @param filePath file path
     * @return true if the extension is an image type
     * @since 0.2.0
     */
    public static boolean isImageFile(String filePath) {
        return IMAGE_EXTENSIONS.contains(extensionOf(filePath).toLowerCase());
    }

    /**
     * @param filePath file path
     * @return true if the extension is an audio type
     * @since 0.2.0
     */
    public static boolean isAudioFile(String filePath) {
        return AUDIO_EXTENSIONS.contains(extensionOf(filePath).toLowerCase());
    }

    /**
     * @param filePath file path
     * @return true if the extension is a video type
     * @since 0.2.0
     */
    public static boolean isVideoFile(String filePath) {
        return VIDEO_EXTENSIONS.contains(extensionOf(filePath).toLowerCase());
    }

    // Downloads

    /**
     * Download an image via {@code messageResource(type=image)}.
     *
     * @param imageKey  the image_key
     * @param messageId the message_id
     * @return metadata ({@code local_path}, {@code image_key}, {@code mime_type}),
     *         or {@code null} while the endpoint is unavailable
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> downloadImage(String imageKey, String messageId) {
        return downloadImageInternal(imageKey, messageId);
    }

    /**
     * Download a generic file via {@code messageResource(type=file)}.
     *
     * @param fileKey   the file_key
     * @param messageId the message_id
     * @param extraInfo extra metadata (nullable)
     * @return metadata, or {@code null} while the endpoint is unavailable
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> downloadFileResource(String fileKey, String messageId,
            Map<String, Object> extraInfo) {
        return downloadFileInternal(fileKey, messageId, extraInfo);
    }

    /**
     * Download audio via {@code messageResource(type=audio)}.
     *
     * @param fileKey   the file_key
     * @param messageId the message_id
     * @return metadata, or {@code null} while the endpoint is unavailable
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> downloadAudio(String fileKey, String messageId) {
        return downloadAudioInternal(fileKey, messageId);
    }

    /**
     * Download video/media via {@code messageResource(type=media)}.
     *
     * @param fileKey   the file_key
     * @param messageId the message_id
     * @return metadata, or {@code null} while the endpoint is unavailable
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> downloadMedia(String fileKey, String messageId) {
        return downloadMediaInternal(fileKey, messageId);
    }

    // Uploads

    /**
     * Upload an image via {@code image.create} (20 MB limit; falls back to {@code file.create} on failure).
     *
     * @param filePath local file path
     * @return key metadata ({@code image_key}), or {@code null} while the endpoint is unavailable
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> uploadImage(String filePath) {
        return uploadImageInternal(filePath);
    }

    /**
     * Upload a generic file via {@code file.create} (30 MB limit; auto-selects file_type from extension).
     *
     * @param filePath local file path
     * @return key metadata ({@code file_key}, {@code file_category}),
     *         or {@code null} while the endpoint is unavailable
     * @since 0.2.0
     */
    public CompletableFuture<Map<String, Object>> uploadFileResource(String filePath) {
        return uploadFileInternal(filePath);
    }

    // Download internals

    private CompletableFuture<Map<String, Object>> downloadImageInternal(String imageKey, String messageId) {
        // TODO: Call Feishu OpenAPI GET /open-apis/im/v1/messages/{message_id}/resources?type=image.
        LOG.debug("[FeishuFileService] download_image stub: image_key={} message_id={}", imageKey, messageId);
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Map<String, Object>> downloadFileInternal(String fileKey, String messageId,
            Map<String, Object> extraInfo) {
        // TODO: Call Feishu OpenAPI GET /open-apis/im/v1/messages/{message_id}/resources?type=file.
        LOG.debug("[FeishuFileService] download_file stub: file_key={} message_id={}", fileKey, messageId);
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Map<String, Object>> downloadAudioInternal(String fileKey, String messageId) {
        // TODO: Call Feishu OpenAPI GET /open-apis/im/v1/messages/{message_id}/resources?type=audio.
        LOG.debug("[FeishuFileService] download_audio stub: file_key={} message_id={}", fileKey, messageId);
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Map<String, Object>> downloadMediaInternal(String fileKey, String messageId) {
        // TODO: Call Feishu OpenAPI GET /open-apis/im/v1/messages/{message_id}/resources?type=media.
        LOG.debug("[FeishuFileService] download_media stub: file_key={} message_id={}", fileKey, messageId);
        return CompletableFuture.completedFuture(null);
    }

    // Upload internals

    private CompletableFuture<Map<String, Object>> uploadImageInternal(String filePath) {
        // TODO: Call Feishu OpenAPI POST /open-apis/im/v1/images.
        LOG.debug("[FeishuFileService] upload_image stub: path={}", filePath);
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Map<String, Object>> uploadFileInternal(String filePath) {
        // TODO: Call Feishu OpenAPI POST /open-apis/im/v1/files.
        LOG.debug("[FeishuFileService] upload_file stub: path={}", filePath);
        return CompletableFuture.completedFuture(null);
    }

    // ── directory helpers ───────────────────────────────

    /**
     * Ensure a directory exists (mirrors Python {@code _ensure_dir}).
     *
     * @param path directory path
     * @since 0.2.0
     */
    public static void ensureDir(String path) {
        if (path == null || path.isEmpty()) return;
        try {
            Files.createDirectories(Paths.get(path));
        } catch (Exception e) {
            LOG.warn("[FeishuFileService] ensureDir failed: path={} {}", path, e.getMessage());
        }
    }

    /**
     * Build and ensure the per-type download subdirectory under the workspace.
     *
     * @param fileType file type (image/audio/file/media)
     * @return download directory path
     * @since 0.2.0
     */
    public String getDownloadDir(String fileType) {
        String dir = workspaceDir;
        if (dir == null || dir.isEmpty()) dir = System.getProperty("java.io.tmpdir");
        String sub = fileType != null ? fileType : "file";
        String result = Paths.get(dir, "feishu_downloads", sub).toString();
        ensureDir(result);
        return result;
    }

    /**
     * Build a unique local filename: {@code {message_id}_{safe_key}{ext}}.
     *
     * @param messageId     message id
     * @param fileKey       file key
     * @param originalName  original filename (nullable)
     * @param extension     file extension including dot (nullable)
     * @return local filename
     * @since 0.2.0
     */
    public static String generateLocalFilename(String messageId, String fileKey, String originalName,
            String extension) {
        String safeKey = sanitizeKey(fileKey);
        String ext = extension;
        if (ext == null || ext.isEmpty()) {
            ext = extensionFromName(originalName);
        }
        if (ext == null || ext.isEmpty()) ext = "";
        if (!ext.isEmpty() && !ext.startsWith(".")) ext = "." + ext;
        return messageId + "_" + safeKey + ext;
    }

    /**
     * Guess MIME type from a filename (default {@code application/octet-stream}).
     *
     * @param fileName file name
     * @return MIME type string
     * @since 0.2.0
     */
    public static String guessMimeType(String fileName) {
        if (fileName == null || fileName.isEmpty()) return "application/octet-stream";
        String ext = extensionOf(fileName).toLowerCase();
        return switch (ext) {
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".png" -> "image/png";
            case ".gif" -> "image/gif";
            case ".bmp" -> "image/bmp";
            case ".webp" -> "image/webp";
            case ".mp3" -> "audio/mpeg";
            case ".wav" -> "audio/wav";
            case ".ogg" -> "audio/ogg";
            case ".flac" -> "audio/flac";
            case ".aac" -> "audio/aac";
            case ".m4a" -> "audio/mp4";
            case ".opus" -> "audio/opus";
            case ".mp4" -> "video/mp4";
            case ".mov" -> "video/quicktime";
            case ".avi" -> "video/x-msvideo";
            case ".mkv" -> "video/x-matroska";
            case ".pdf" -> "application/pdf";
            case ".doc" -> "application/msword";
            case ".docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case ".xls" -> "application/vnd.ms-excel";
            case ".xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case ".ppt" -> "application/vnd.ms-powerpoint";
            case ".pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default -> probeContentTypeSafe(fileName);
        };
    }

    // ── magic-number detection ──────────────────────────

    /**
     * Infer an image extension from magic-number header bytes (default {@code .png}).
     *
     * @param data file content bytes
     * @return image extension (with dot)
     * @since 0.2.0
     */
    public static String detectImageExtension(byte[] data) {
        if (data == null || data.length < 4) return ".png";
        // PNG: 89 50 4E 47
        if ((data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') return ".png";
        // JPEG: FF D8 FF
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) return ".jpg";
        // GIF: 47 49 46 38
        if (data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8') return ".gif";
        // WebP: RIFF....WEBP
        if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') return ".webp";
        // BMP: 42 4D
        if (data[0] == 'B' && data[1] == 'M') return ".bmp";
        return ".png";
    }

    /**
     * Infer an audio extension from header bytes (default {@code .opus} for OggS).
     *
     * @param data file content bytes
     * @return audio extension (with dot)
     * @since 0.2.0
     */
    public static String detectAudioExtension(byte[] data) {
        if (data == null || data.length < 4) return ".opus";
        // OggS
        if (data[0] == 'O' && data[1] == 'g' && data[2] == 'g' && data[3] == 'S') return ".opus";
        // ID3 (MP3)
        if (data[0] == 'I' && data[1] == 'D' && data[2] == '3') return ".mp3";
        // FF Fx (MP3 frame)
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xE0) == 0xE0) return ".mp3";
        // RIFF....WAVE
        if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'A' && data[10] == 'V' && data[11] == 'E') return ".wav";
        // fLaC
        if (data[0] == 'f' && data[1] == 'L' && data[2] == 'a' && data[3] == 'C') return ".flac";
        return ".opus";
    }

    /**
     * Infer a video extension from header bytes (default {@code .mp4}).
     *
     * @param data file content bytes
     * @return video extension (with dot)
     * @since 0.2.0
     */
    public static String detectVideoExtension(byte[] data) {
        if (data == null || data.length < 12) return ".mp4";
        // MP4: ftyp at offset 4
        if (data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') return ".mp4";
        // RIFF....AVI
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'A' && data[9] == 'V' && data[10] == 'I' && data[11] == ' ') return ".avi";
        // MKV: 1A 45 DF A3 (Matroska)
        if ((data[0] & 0xFF) == 0x1A && (data[1] & 0xFF) == 0x45
                && (data[2] & 0xFF) == 0xDF && (data[3] & 0xFF) == 0xA3) return ".mkv";
        return ".mp4";
    }

    // ── util ────────────────────────────────────────────

    private static String probeContentTypeSafe(String fileName) {
        try {
            String mt = java.nio.file.Files.probeContentType(java.nio.file.Path.of(fileName));
            return mt != null ? mt : "application/octet-stream";
        } catch (Exception e) {
            return "application/octet-stream";
        }
    }

    private static String extensionOf(String filePath) {
        if (filePath == null) return "";
        int dot = filePath.lastIndexOf('.');
        if (dot < 0 || dot == filePath.length() - 1) return "";
        return filePath.substring(dot);
    }

    private static String extensionFromName(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot);
    }

    private static String sanitizeKey(String key) {
        if (key == null) return "unknown";
        return key.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
