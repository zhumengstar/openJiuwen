/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.swarm.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Web file download token manager.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.web_file_download}.
 *
 * <p>Provides HMAC-signed file download token generation and validation,
 * supporting cross-process (AgentServer / Gateway / app_web) verification
 * without shared memory.
 *
 * <p>Protocol:
 * <ul>
 *   <li>Token format: {@code Base64URL(payload_json) + "." + Hex(HMAC-SHA256)}</li>
 *   <li>Payload contains: {@code path}, {@code exp}, {@code sid}</li>
 *   <li>Secret source: env var {@code JIUWENSWARM_FILE_DOWNLOAD_SECRET} or
 *       auto-generated and written to a shared file</li>
 * </ul>
 */
public final class WebFileDownloadManager {

    private static final Logger LOG = LoggerFactory.getLogger(WebFileDownloadManager.class);

    private static final int DEFAULT_EXPIRES_SECONDS = 600;
    private static final String SECRET_ENV_KEY = "JIUWENSWARM_FILE_DOWNLOAD_SECRET";
    private static final String SECRET_FILE_NAME = ".file_download_secret";

    private static volatile WebFileDownloadManager instance;

    private final String secret;

    /**
     * Construct with an optional explicit secret.
     *
     * @param secret the HMAC secret (if {@code null}, loaded/created automatically)
     */
    public WebFileDownloadManager(String secret) {
        this.secret = secret != null ? secret : loadOrCreateSecret();
    }

    /**
     * Construct with an auto-loaded secret.
     */
    public WebFileDownloadManager() {
        this(null);
    }

    /**
     * Return the singleton instance.
     *
     * @return the shared manager instance
     */
    public static WebFileDownloadManager getInstance() {
        if (instance == null) {
            synchronized (WebFileDownloadManager.class) {
                if (instance == null) {
                    instance = new WebFileDownloadManager();
                }
            }
        }
        return instance;
    }

    /**
     * Reset the singleton instance (for testing).
     */
    public static void resetInstance() {
        instance = null;
    }

    /**
     * Generate a download token for a file.
     *
     * @param filePath  the file path
     * @param sessionId the session id (may be empty)
     * @param expiresIn  the token expiry in seconds
     * @return the signed token string
     */
    public String generateToken(String filePath, String sessionId, int expiresIn) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("path", filePath);
        payload.put("exp", System.currentTimeMillis() / 1000 + expiresIn);
        payload.put("sid", sessionId == null ? "" : sessionId);
        String payloadJson = Json.stringify(payload);
        String payloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signature = hmacSha256Hex(secret, payloadB64);
        return payloadB64 + "." + signature;
    }

    /**
     * Validate a download token and return its payload.
     *
     * @param token the token to validate
     * @return the payload map, or {@code null} if invalid
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> validateToken(String token) {
        if (token == null) {
            return null;
        }
        try {
            String[] parts = token.split("\\.", 2);
            if (parts.length != 2) {
                return null;
            }
            String payloadB64 = parts[0];
            String signature = parts[1];
            String expectedSig = hmacSha256Hex(secret, payloadB64);
            if (!constantTimeEquals(signature, expectedSig)) {
                LOG.warn("[WebFileDownload] token signature verification failed");
                return null;
            }
            byte[] payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
            String payloadJson = new String(payloadBytes, StandardCharsets.UTF_8);
            Object parsed = Json.parseMap(payloadJson);
            if (!(parsed instanceof Map)) {
                return null;
            }
            return (Map<String, Object>) parsed;
        } catch (Exception e) {
            LOG.debug("[WebFileDownload] token parse exception", e);
            return null;
        }
    }

    /**
     * Build a download URL from a token.
     *
     * @param token the download token
     * @return the relative download URL
     */
    public static String generateDownloadUrl(String token) {
        return "/file-api/download?token=" + token;
    }

    // ---------------------------------------------------------------------
    // Module-level convenience functions
    // ---------------------------------------------------------------------

    /**
     * Generate a file download token using the shared instance.
     *
     * @param filePath  the file path
     * @param sessionId the session id
     * @param expiresIn the expiry in seconds
     * @return the token string
     */
    public static String generateFileDownloadToken(String filePath, String sessionId, int expiresIn) {
        return getInstance().generateToken(filePath, sessionId, expiresIn);
    }

    /**
     * Validate a file download token using the shared instance.
     *
     * @param token the token
     * @return the payload, or {@code null}
     */
    public static Map<String, Object> validateFileDownloadToken(String token) {
        return getInstance().validateToken(token);
    }

    /**
     * Build a download info map for a file.
     *
     * @param filePath  the file path on disk
     * @param fileName  the display file name
     * @param sessionId the session id
     * @param expiresIn the expiry in seconds
     * @return a map with {@code name}, {@code size}, {@code mime_type},
     *         {@code download_url}, {@code download_token}
     */
    public static Map<String, Object> buildFileDownloadInfo(
            String filePath, String fileName, String sessionId, int expiresIn) {
        String token = generateFileDownloadToken(filePath, sessionId, expiresIn);
        String downloadUrl = generateDownloadUrl(token);

        long fileSize = 0;
        String mimeType = "application/octet-stream";
        try {
            fileSize = Files.size(Paths.get(filePath));
        } catch (Exception e) {
            // leave default
        }

        String guessed = guessMimeType(fileName);
        if (guessed != null) {
            mimeType = guessed;
        }

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", fileName);
        info.put("size", fileSize);
        info.put("mime_type", mimeType);
        info.put("download_url", downloadUrl);
        info.put("download_token", token);
        return info;
    }

    // ---------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------

    private static Path getSecretFilePath() {
        String workspace = System.getenv("JIUWENSWARM_WORKSPACE");
        if (workspace != null && !workspace.isEmpty()) {
            return Paths.get(workspace, "config", SECRET_FILE_NAME);
        }
        return Paths.get(System.getProperty("user.home"), ".jiuwenswarm-java", "config", SECRET_FILE_NAME);
    }

    private static String loadOrCreateSecret() {
        String envSecret = System.getenv(SECRET_ENV_KEY);
        if (envSecret != null && envSecret.length() >= 32) {
            return envSecret;
        }

        Path secretFile = getSecretFilePath();
        try {
            if (Files.exists(secretFile)) {
                String existing = Files.readString(secretFile).trim();
                if (!existing.isEmpty() && existing.length() >= 32) {
                    return existing;
                }
            }
        } catch (Exception e) {
            LOG.debug("[WebFileDownload] failed to read secret file, will regenerate");
        }

        byte[] randomBytes = new byte[32];
        new SecureRandom().nextBytes(randomBytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : randomBytes) {
            sb.append(String.format("%02x", b));
        }
        String newSecret = sb.toString();
        try {
            Files.createDirectories(secretFile.getParent());
            Files.writeString(secretFile, newSecret);
            try {
                Files.setAttribute(secretFile, "posix:permissions",
                        java.util.Set.of(
                                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
                        ));
            } catch (UnsupportedOperationException e) {
                // Non-POSIX filesystem (Windows) — skip permission setting
            }
        } catch (Exception e) {
            LOG.warn("[WebFileDownload] failed to write secret file, using in-memory secret (lost on restart)");
        }
        return newSecret;
    }

    private static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.US_ASCII));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("HMAC-SHA256 computation failed", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.length() != b.length()) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < a.length(); i++) {
            result |= a.charAt(i) ^ b.charAt(i);
        }
        return result == 0;
    }

    private static String guessMimeType(String fileName) {
        if (fileName == null) {
            return null;
        }
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".txt")) return "text/plain";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js")) return "application/javascript";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".xml")) return "application/xml";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".gz")) return "application/gzip";
        if (lower.endsWith(".tar")) return "application/x-tar";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".md")) return "text/markdown";
        if (lower.endsWith(".java")) return "text/x-java-source";
        if (lower.endsWith(".py")) return "text/x-python";
        if (lower.endsWith(".sh")) return "application/x-sh";
        return null;
    }
}
