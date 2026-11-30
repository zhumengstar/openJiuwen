/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OBS upload helpers: prepare, upload, completeAndQuery to obtain a public URL.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.file_upload_helpers}.
 *
 * <p>Translates the Python {@code aiohttp}-based flow to a synchronous flow using
 * {@link java.net.http.HttpClient}. The three-step protocol is preserved:
 * <ol>
 *   <li>{@code POST /osms/v1/file/manager/prepare} — register the upload</li>
 *   <li>upload bytes to the returned URL with the returned method/headers</li>
 *   <li>{@code POST /osms/v1/file/manager/completeAndQuery} — finalize and read the public URL</li>
 * </ol>
 *
 * @since 0.2.5
 */
public final class FileUploadHelpers {

    private static final Logger LOG = LoggerFactory.getLogger(FileUploadHelpers.class);

    private FileUploadHelpers() {
    }

    /**
     * Configuration for xiaoyi OBS upload (corresponds to {@code channels.xiaoyi} config keys).
     */
    public static final class XiaoyiObsUploadConfig {
        private final String baseUrl;
        private final String apiKey;
        private final String uid;

        public XiaoyiObsUploadConfig(String baseUrl, String apiKey, String uid) {
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.uid = uid;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public String getUid() {
            return uid;
        }
    }

    /**
     * Upload a local file and return a publicly accessible URL via completeAndQuery.
     *
     * <p>Mirrors Python's {@code upload_local_file_public_url}.
     *
     * @param config     OBS upload configuration (base URL, api key, uid)
     * @param filePath   local file path to upload
     * @param objectType object type, defaults to {@code TEMPORARY_MATERIAL_DOC}
     * @return the public URL of the uploaded file
     * @throws RuntimeException if any step (prepare, upload, completeAndQuery) fails
     */
    public static String uploadLocalFilePublicUrl(
            XiaoyiObsUploadConfig config, String filePath, String objectType) {
        if (objectType == null || objectType.isEmpty()) {
            objectType = "TEMPORARY_MATERIAL_DOC";
        }
        String base = config.getBaseUrl().replaceAll("/+$", "");
        String uid = config.getUid();

        try {
            Path path = Paths.get(filePath);
            byte[] fileContent = Files.readAllBytes(path);
            String fileName = path.getFileName().toString();
            long fileSize = fileContent.length;
            String fileSha256 = sha256Hex(fileContent);

            String prepareUrl = base + "/osms/v1/file/manager/prepare";
            Map<String, Object> prepareData = new LinkedHashMap<>();
            prepareData.put("objectType", objectType);
            prepareData.put("fileName", fileName);
            prepareData.put("fileSha256", fileSha256);
            prepareData.put("fileSize", fileSize);
            Map<String, String> ownerInfo = new LinkedHashMap<>();
            ownerInfo.put("uid", uid);
            ownerInfo.put("teamId", uid);
            prepareData.put("fileOwnerInfo", ownerInfo);
            prepareData.put("useEdge", false);

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json");
            headers.put("x-uid", uid);
            headers.put("x-api-key", config.getApiKey());
            headers.put("x-request-from", "openclaw");

            // Step 1: prepare
            HttpRequest prepareReq = HttpRequest.newBuilder()
                    .uri(URI.create(prepareUrl))
                    .header("Content-Type", "application/json")
                    .header("x-uid", uid)
                    .header("x-api-key", config.getApiKey())
                    .header("x-request-from", "openclaw")
                    .timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(prepareData)))
                    .build();
            HttpClient client = newHttpClient();
            HttpResponse<String> prepareResp = client.send(prepareReq, HttpResponse.BodyHandlers.ofString());
            if (prepareResp.statusCode() >= 400) {
                throw new RuntimeException("Prepare failed: HTTP " + prepareResp.statusCode());
            }
            Map<String, Object> prepareBody = Json.parseMap(prepareResp.body());
            Object codeObj = prepareBody.get("code");
            if (codeObj == null || !String.valueOf(codeObj).equals("0")) {
                Object desc = prepareBody.get("desc");
                throw new RuntimeException("Prepare failed: " + (desc != null ? desc : "Unknown error"));
            }

            Object objectId = prepareBody.get("objectId");
            Object draftId = prepareBody.get("draftId");
            Object uploadInfosObj = prepareBody.get("uploadInfos");
            List<?> uploadInfos = uploadInfosObj instanceof List<?> l ? l : List.of();
            if (uploadInfos.isEmpty()) {
                throw new RuntimeException("No upload information returned");
            }
            Object uploadInfoObj = uploadInfos.get(0);
            Map<?, ?> uploadInfo = uploadInfoObj instanceof Map<?, ?> m ? m : Map.of();

            // Step 2: upload bytes
            String method = uploadInfo.get("method") instanceof String s ? s : "PUT";
            if (!"PUT".equalsIgnoreCase(method)) {
                throw new RuntimeException("Unsupported upload method: " + method);
            }
            Object uploadUrlObj = uploadInfo.get("url");
            String uploadUrl = uploadUrlObj instanceof String s ? s : (uploadUrlObj == null ? "" : String.valueOf(uploadUrlObj));
            if (uploadUrl == null || uploadUrl.isEmpty()) {
                throw new RuntimeException("Upload URL missing from prepare response");
            }
            HttpRequest.Builder uploadReqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(uploadUrl))
                    .timeout(Duration.ofSeconds(120))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(fileContent));
            Object uploadHeadersObj = uploadInfo.get("headers");
            if (uploadHeadersObj instanceof Map<?, ?> hm) {
                for (Map.Entry<?, ?> e : hm.entrySet()) {
                    uploadReqBuilder.header(
                            String.valueOf(e.getKey()),
                            e.getValue() == null ? "" : String.valueOf(e.getValue()));
                }
            }
            HttpClient uploadClient = newHttpClient();
            HttpResponse<Void> uploadResp = uploadClient.send(
                    uploadReqBuilder.build(), HttpResponse.BodyHandlers.discarding());
            if (uploadResp.statusCode() >= 400) {
                throw new RuntimeException("Upload failed: HTTP " + uploadResp.statusCode());
            }

            // Step 3: completeAndQuery
            String cqUrl = base + "/osms/v1/file/manager/completeAndQuery";
            Map<String, Object> cqData = new LinkedHashMap<>();
            cqData.put("objectId", objectId);
            cqData.put("draftId", draftId);

            HttpRequest cqReq = HttpRequest.newBuilder()
                    .uri(URI.create(cqUrl))
                    .header("Content-Type", "application/json")
                    .header("x-uid", uid)
                    .header("x-api-key", config.getApiKey())
                    .header("x-request-from", "openclaw")
                    .timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(cqData)))
                    .build();
            HttpClient cqClient = newHttpClient();
            HttpResponse<String> cqResp = cqClient.send(cqReq, HttpResponse.BodyHandlers.ofString());
            if (cqResp.statusCode() >= 400) {
                throw new RuntimeException("completeAndQuery failed: HTTP " + cqResp.statusCode());
            }
            Map<String, Object> cqBody = Json.parseMap(cqResp.body());
            Object fileDetailInfoObj = cqBody.get("fileDetailInfo");
            String fileUrl = "";
            if (fileDetailInfoObj instanceof Map<?, ?> fdm) {
                Object urlObj = fdm.get("url");
                fileUrl = urlObj == null ? "" : String.valueOf(urlObj);
            }
            if (fileUrl.isEmpty()) {
                throw new RuntimeException("completeAndQuery 未返回 fileDetailInfo.url");
            }
            return fileUrl;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[upload_local_file_public_url] {}", e.getMessage());
            throw new RuntimeException("OBS 上传失败: " + e.getMessage(), e);
        }
    }

    /** Default object type when caller does not specify one. */
    private static final String DEFAULT_OBJECT_TYPE = "TEMPORARY_MATERIAL_DOC";

    /** Overload preserving the Python default for {@code object_type}. */
    public static String uploadLocalFilePublicUrl(
            XiaoyiObsUploadConfig config, String filePath) {
        return uploadLocalFilePublicUrl(config, filePath, DEFAULT_OBJECT_TYPE);
    }

    /**
     * Build a fresh {@link HttpClient} with a 30-second connect timeout.
     */
    private static HttpClient newHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    /**
     * Compute the SHA-256 hex digest of {@code bytes}.
     */
    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
