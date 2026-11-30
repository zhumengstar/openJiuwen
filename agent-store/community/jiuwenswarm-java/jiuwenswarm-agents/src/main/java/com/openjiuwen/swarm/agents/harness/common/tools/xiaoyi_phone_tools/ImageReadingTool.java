/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Config;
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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Image reading tool — understand and analyze image content via the xiaoyi SSE API.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.image_reading_tool}.
 *
 * <p>Depends on {@code channels.xiaoyi} config ({@code file_upload_url}, {@code api_key}, {@code uid}).
 * Accepts a local file path or remote URL; local files are uploaded via
 * {@link FileUploadHelpers} to obtain a public URL before calling the API.
 */
public final class ImageReadingTool {

    private static final Logger LOG = LoggerFactory.getLogger(ImageReadingTool.class);

    private ImageReadingTool() {
    }

    private static boolean isRemoteUrl(String value) {
        try {
            String scheme = URI.create(value.trim()).getScheme();
            return "http".equals(scheme) || "https".equals(scheme);
        } catch (Exception e) {
            return false;
        }
    }

    /** Download a remote image to a temp file and return the path. */
    private static Path downloadRemoteToTemp(String url) throws Exception {
        String suffix = suffixFromUrl(url);
        Path tmp = Files.createTempFile("image_reading_", suffix);
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(30))
                    .build();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(120))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 400) {
                throw new RuntimeException("HTTP " + resp.statusCode());
            }
            Files.write(tmp, resp.body());
            LOG.info("[IMAGE_READING_TOOL] Downloaded remote file: {} -> {}", url, tmp);
            return tmp;
        } catch (Exception e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    private static String suffixFromUrl(String url) {
        try {
            String path = URI.create(url).getPath();
            String name = path;
            int slash = path.lastIndexOf('/');
            if (slash >= 0) {
                name = path.substring(slash + 1);
            }
            int q = name.indexOf('?');
            if (q >= 0) {
                name = name.substring(0, q);
            }
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                return name.substring(dot);
            }
        } catch (Exception ignored) {
        }
        return ".jpg";
    }

    /** Read {@code channels.xiaoyi} config and build the OBS upload config. */
    private static FileUploadHelpers.XiaoyiObsUploadConfig readObsConfig() {
        Map<String, Object> cfg = Config.getConfig();
        Object channelsObj = cfg.get("channels");
        if (channelsObj instanceof Map<?, ?> channels) {
            Object xyObj = channels.get("xiaoyi");
            if (xyObj instanceof Map<?, ?> xy) {
                Object base = xy.get("file_upload_url");
                Object apiKey = xy.get("api_key");
                Object uid = xy.get("uid");
                String baseStr = base != null ? String.valueOf(base) : "";
                String apiKeyStr = apiKey != null ? String.valueOf(apiKey) : "";
                String uidStr = uid != null ? String.valueOf(uid) : "";
                if (baseStr.isEmpty() || apiKeyStr.isEmpty() || uidStr.isEmpty()) {
                    throw new XiaoyiUtils.ToolInputError(
                            "缺少 channels.xiaoyi 的 file_upload_url / api_key / uid 配置，无法上传图片");
                }
                return new FileUploadHelpers.XiaoyiObsUploadConfig(baseStr, apiKeyStr, uidStr);
            }
        }
        throw new XiaoyiUtils.ToolInputError(
                "缺少 channels.xiaoyi 的 file_upload_url / api_key / uid 配置，无法上传图片");
    }

    /** Call the image understanding SSE API and return the final caption. */
    @SuppressWarnings("unchecked")
    private static String callImageUnderstandingApi(
            String imageUrl, String text, String apiKey, String uid, String fileUploadUrl)
            throws Exception {

        String apiUrl = fileUploadUrl + "/celia-claw/v1/sse-api/skill/execute";
        String traceId = UUID.randomUUID().toString();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", "1.0");
        payload.put("session", Map.of(
                "isNew", false,
                "sessionId", "",
                "interactionId", 0));
        payload.put("endpoint", Map.of(
                "device", Map.of(
                        "sid", "", "deviceId", "", "prdVer", "",
                        "phoneType", "", "sysVer", "",
                        "deviceType", 0, "timezone", ""),
                "locale", "",
                "sysLocale", "",
                "countryCode", ""));
        payload.put("utterance", Map.of("type", "text", "original", text));
        payload.put("actions", List.of(Map.of(
                "actionSn", UUID.randomUUID().toString(),
                "actionExecutorTask", Map.of(
                        "pluginId", "",
                        "agentState", "OnShelf",
                        "actionName", "imageUnderStandStream",
                        "content", Map.of("imageUrl", imageUrl, "text", text)))));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("x-hag-trace-id", traceId)
                .header("x-api-key", apiKey)
                .header("x-request-from", "openclaw")
                .header("x-uid", uid)
                .header("x-skill-id", "image_comprehension")
                .header("x-prd-pkg-name", "com.huawei.hag")
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(payload)))
                .build();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            String body = resp.body();
            throw new RuntimeException("API request failed: " + resp.statusCode() + " "
                    + (body != null ? body.substring(0, Math.min(body.length(), 500)) : ""));
        }

        // Parse SSE: split by lines, find data: lines containing JSON
        String lastCaption = "";
        String body = resp.body();
        String[] lines = body.split("\n");
        for (String line : lines) {
            line = line.trim();
            if (line.isEmpty() || !line.startsWith("data:")) {
                continue;
            }
            String dataContent = line.substring(5).trim();
            if (dataContent.isEmpty() || dataContent.equals("[DONE]")) {
                continue;
            }
            try {
                Map<String, Object> dataJson = Json.parseMap(dataContent);
                Object abilityInfosObj = dataJson.get("abilityInfos");
                if (abilityInfosObj instanceof List<?> abilityInfos) {
                    for (Object infoObj : abilityInfos) {
                        if (!(infoObj instanceof Map<?, ?> info)) {
                            continue;
                        }
                        Object aerObj = info.get("actionExecutorResult");
                        if (!(aerObj instanceof Map<?, ?> aer)) {
                            continue;
                        }
                        Object replyObj = aer.get("reply");
                        if (!(replyObj instanceof Map<?, ?> reply)) {
                            continue;
                        }
                        Object siObj = reply.get("streamInfo");
                        if (!(siObj instanceof Map<?, ?> si)) {
                            continue;
                        }
                        Object sc = si.get("streamContent");
                        if (sc instanceof String s && !s.isEmpty()) {
                            lastCaption = s;
                        }
                    }
                }
            } catch (Exception e) {
                continue;
            }
        }

        if (lastCaption.isEmpty()) {
            throw new RuntimeException("No caption received from image understanding API");
        }
        return lastCaption;
    }

    private static Map<String, Object> contentPayload(Map<String, Object> payload) {
        return XiaoyiUtils.textContent(Json.stringify(payload));
    }

    // ---- Tool: image_reading ----

    @ToolDefinition(
            name = "image_reading",
            description = """
                    工具使用场景：
                    【必须调用此工具的情况】
                    1. 用户消息中包含 mediaPath 字段且不为空（表示用户发送了图片）
                    2. 用户希望理解图片内容，询问图片是什么，例如：
                       - "这是什么？"
                       - "图片里有什么？"
                       - "帮我看看这张图"
                       - "描述一下这张图片"
                       - "分析一下这张照片"
                       - "这个图片是什么意思"
                       - "识别一下图片内容"
                       - 或任何关于图片内容的理解、识别、分析类询问

                    当同时满足以上两个条件时，必须优先调用此工具进行图像理解。

                    工具能力描述：对图片进行理解和分析，返回图片的描述内容。

                    工具参数说明：
                    a. local_url：本地图片文件路径（可选，通常从用户消息的 mediaPath 字段获取）
                    b. remote_url：公网图片地址（可选）
                    c. prompt：对图片的提示问题，默认为"描述这张图片内容"，可根据用户的具体问题自定义
                    d. local_url 与 remote_url 任意一个不为空即可，优先使用 local_url

                    注意事项：
                    a. 支持常见图片格式（jpg, png, gif等）
                    b. 远程图片会先下载到本地再处理
                    c. 操作超时时间为2分钟（120秒）
                    d. 返回图像理解的文本描述内容
                    """
    )
    public static Map<String, Object> imageReading(String localUrl, String remoteUrl, String prompt) {
        String luSel = (localUrl instanceof String) && !localUrl.isEmpty() ? localUrl : "";
        String ruSel = (remoteUrl instanceof String) && !remoteUrl.isEmpty() ? remoteUrl : "";
        if (luSel.isEmpty() && ruSel.isEmpty()) {
            throw new XiaoyiUtils.ToolInputError("须至少提供 localUrl 或 remoteUrl 之一");
        }

        String text = (prompt instanceof String) && !prompt.isEmpty() ? prompt : "描述这张图片内容";

        FileUploadHelpers.XiaoyiObsUploadConfig obsCfg = readObsConfig();
        String imageInput = !luSel.isEmpty() ? luSel : ruSel;
        String imageSource = !luSel.isEmpty() ? "local" : "remote";

        Path downloaded = null;
        try {
            String imageObsUrl;
            if (isRemoteUrl(imageInput)) {
                LOG.info("[IMAGE_READING_TOOL] remote URL, download then upload");
                downloaded = downloadRemoteToTemp(imageInput);
                imageObsUrl = FileUploadHelpers.uploadLocalFilePublicUrl(obsCfg, downloaded.toString());
            } else if (Files.isRegularFile(Paths.get(imageInput))) {
                LOG.info("[IMAGE_READING_TOOL] local file upload");
                imageObsUrl = FileUploadHelpers.uploadLocalFilePublicUrl(obsCfg, imageInput);
            } else {
                throw new RuntimeException(
                        "Invalid image input: must be a remote URL or local file path, got: " + imageInput);
            }

            if (imageObsUrl == null || imageObsUrl.isEmpty()) {
                throw new RuntimeException("图片上传失败：无法获取图片访问地址");
            }

            String caption = callImageUnderstandingApi(
                    imageObsUrl, text, obsCfg.getApiKey(), obsCfg.getUid(), obsCfg.getBaseUrl());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("caption", caption);
            payload.put("prompt", text);
            payload.put("imageSource", imageSource);
            payload.put("success", true);
            return contentPayload(payload);
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[IMAGE_READING_TOOL] execution failed: {}", e.getMessage());
            String msg = e.getMessage() != null && !e.getMessage().isEmpty() ? e.getMessage() : "图片分析失败";
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("error", msg);
            payload.put("prompt", text);
            payload.put("imageSource", imageSource);
            payload.put("success", false);
            return contentPayload(payload);
        } finally {
            if (downloaded != null) {
                try {
                    Files.deleteIfExists(downloaded);
                } catch (Exception ignored) {
                }
            }
        }
    }
}
