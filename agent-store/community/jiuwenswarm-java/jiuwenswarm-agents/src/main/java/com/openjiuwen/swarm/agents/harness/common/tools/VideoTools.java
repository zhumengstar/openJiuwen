/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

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
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Video understanding tool — GLM video analysis via chat completions API.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.video_tools}.
 */
public final class VideoTools {

    private static final Logger LOG = LoggerFactory.getLogger(VideoTools.class);

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Safari/537.36";

    private VideoTools() {
    }

    /** Immutable request DTO. */
    public static final class VideoUnderstandingRequest {
        private final String query;
        private final String videoPath;
        private final String model;
        private final int timeoutSeconds;
        private final int maxTokens;
        private final double temperature;
        private final boolean thinkingEnabled;

        public VideoUnderstandingRequest(String query, String videoPath, String model,
                int timeoutSeconds, int maxTokens, double temperature, boolean thinkingEnabled) {
            this.query = query;
            this.videoPath = videoPath;
            this.model = model;
            this.timeoutSeconds = timeoutSeconds;
            this.maxTokens = maxTokens;
            this.temperature = temperature;
            this.thinkingEnabled = thinkingEnabled;
        }

        public String getQuery() { return query; }
        public String getVideoPath() { return videoPath; }
        public String getModel() { return model; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public int getMaxTokens() { return maxTokens; }
        public double getTemperature() { return temperature; }
        public boolean isThinkingEnabled() { return thinkingEnabled; }
    }

    /**
     * Analyze and understand video content.
     *
     * <p>Mirrors Python's {@code @tool video_understanding}.
     */
    @ToolDefinition(
            name = "video_understanding",
            description = "Analyze and understand video content. "
                    + "Use this tool when the user provides a video file path (e.g., .mp4, .mov, .avi) "
                    + "or video URL and asks questions about the video content, such as describing "
                    + "scenes, actions, people, or objects in the video. "
                    + "Input: query (question about the video) and video_path (local file path or HTTP/HTTPS URL)."
    )
    public static String videoUnderstanding(Map<String, Object> inputs) {
        try {
            // Refresh config from YAML (apply_video_model_config_from_yaml)
            try {
                MultimodalConfig.applyVideoModelConfigFromYaml(Config.getConfig());
            } catch (Exception e) {
                LOG.warn("[video_understanding] refresh config failed: {}", e.getMessage());
            }

            VideoUnderstandingRequest req = normalizeRequest(inputs);
            LOG.info("[video_understanding] using model: {} (api_base: {})",
                    req.getModel(), System.getenv("VIDEO_API_BASE"));
            return glmVideoUnderstandingSync(req);
        } catch (Exception exc) {
            return "[ERROR]: glm video understanding failed: " + exc.getMessage();
        }
    }

    // ---- Request normalization ----

    static VideoUnderstandingRequest normalizeRequest(Map<String, Object> inputs) {
        String query = strOr(inputs.get("query")).trim();
        String videoPath = strOr(inputs.get("video_path")).trim();

        String defaultModel = System.getenv("VIDEO_MODEL_NAME");
        if (defaultModel == null || defaultModel.trim().isEmpty()) {
            defaultModel = "glm-4.6v";
        }
        String model = strOr(inputs.get("model"), defaultModel).trim();
        if (model.isEmpty()) {
            model = defaultModel;
        }

        int timeoutSeconds;
        try {
            timeoutSeconds = Math.max(10, Math.min(intVal(inputs.get("timeout_seconds"), 120), 600));
        } catch (Exception e) {
            timeoutSeconds = 120;
        }

        int maxTokens;
        try {
            maxTokens = Math.max(128, Math.min(intVal(inputs.get("max_tokens"), 2048), 8192));
        } catch (Exception e) {
            maxTokens = 2048;
        }

        double temperature;
        try {
            temperature = Math.max(0.0, Math.min(doubleVal(inputs.get("temperature"), 0.2), 2.0));
        } catch (Exception e) {
            temperature = 0.2;
        }

        boolean thinkingEnabled = boolVal(inputs.get("thinking_enabled"), false);

        if (query.isEmpty()) {
            throw new IllegalArgumentException("query cannot be empty.");
        }
        if (videoPath.isEmpty()) {
            throw new IllegalArgumentException("video_path cannot be empty.");
        }

        return new VideoUnderstandingRequest(query, videoPath, model,
                timeoutSeconds, maxTokens, temperature, thinkingEnabled);
    }

    // ---- Core video understanding ----

    static String glmVideoUnderstandingSync(VideoUnderstandingRequest req) throws Exception {
        String yamlKey = envStr("VIDEO_API_KEY");
        String yamlBase = envStr("VIDEO_API_BASE");

        String apiKey;
        String apiUrl;

        if (!yamlKey.isEmpty() && !yamlBase.isEmpty()) {
            apiKey = yamlKey;
            apiUrl = resolveChatCompletionsUrl(yamlBase);
        } else if (!yamlKey.isEmpty()) {
            throw new IllegalArgumentException("VIDEO_API_BASE is required when VIDEO_API_KEY is set.");
        } else {
            apiKey = envStr("ZHIPU_API_KEY");
            if (apiKey.isEmpty()) {
                throw new IllegalArgumentException(
                        "No video API credentials. Set models.video.model_config with "
                                + "api_key and api_base, or set ZHIPU_API_KEY.");
            }
            apiUrl = envUrl("ZHIPU_API_URL",
                    "https://open.bigmodel.cn/api/paas/v4/chat/completions");
        }

        String videoUrl = videoPathToUrl(req.getVideoPath());

        // Build payload
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", req.getModel());

        Map<String, Object> contentItem1 = new LinkedHashMap<>();
        contentItem1.put("type", "video_url");
        contentItem1.put("video_url", Map.of("url", videoUrl));

        Map<String, Object> contentItem2 = new LinkedHashMap<>();
        contentItem2.put("type", "text");
        contentItem2.put("text", req.getQuery());

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", List.of(contentItem1, contentItem2));

        payload.put("messages", List.of(message));
        payload.put("stream", false);
        payload.put("max_tokens", req.getMaxTokens());
        payload.put("temperature", req.getTemperature());

        if (req.isThinkingEnabled()) {
            payload.put("thinking", Map.of("type", "enabled"));
        }

        // HTTP POST
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();

        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("User-Agent", USER_AGENT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(req.getTimeoutSeconds()))
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(payload)));

        HttpResponse<String> response = client.send(requestBuilder.build(),
                HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String errorBody = response.body();
            String errorMsg;
            try {
                Map<String, Object> errorData = Json.parseMap(errorBody);
                Object errorObj = errorData.get("error");
                if (errorObj instanceof Map<?, ?> em) {
                    Object msgObj = em.get("message");
                    errorMsg = msgObj != null ? msgObj.toString() : errorBody.substring(0, Math.min(200, errorBody.length()));
                } else {
                    errorMsg = errorBody.substring(0, Math.min(200, errorBody.length()));
                }
            } catch (Exception e) {
                errorMsg = errorBody.substring(0, Math.min(200, errorBody.length()));
            }
            throw new IllegalArgumentException("API error " + response.statusCode() + ": " + errorMsg);
        }

        Map<String, Object> data = Json.parseMap(response.body());
        String answer = extractAnswer(data);
        return answer.isEmpty() ? "[ERROR]: GLM returned empty answer." : answer;
    }

    // ---- Helpers ----

    static String videoPathToUrl(String videoPath) throws Exception {
        String value = videoPath.trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("video_path cannot be empty");
        }
        if (value.startsWith("http://") || value.startsWith("https://")) {
            return value;
        }
        Path path = Paths.get(value);
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("video file does not exist: " + path);
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("video_path is not a file: " + path);
        }
        String mime = guessVideoMime(path);
        byte[] bytes = Files.readAllBytes(path);
        String encoded = Base64.getEncoder().encodeToString(bytes);
        return "data:" + mime + ";base64," + encoded;
    }

    static String guessVideoMime(Path path) {
        String fileName = path.getFileName().toString();
        int dotIdx = fileName.lastIndexOf('.');
        if (dotIdx >= 0) {
            String ext = fileName.substring(dotIdx).toLowerCase();
            switch (ext) {
                case ".mp4": return "video/mp4";
                case ".mov": return "video/quicktime";
                case ".avi": return "video/x-msvideo";
                case ".mkv": return "video/x-matroska";
                case ".webm": return "video/webm";
                case ".mpeg": case ".mpg": return "video/mpeg";
                case ".m4v": return "video/x-m4v";
                default: break;
            }
        }
        return "video/mp4";
    }

    @SuppressWarnings("unchecked")
    static String extractAnswer(Map<String, Object> data) {
        Object choicesObj = data.get("choices");
        if (!(choicesObj instanceof List) || ((List<Object>) choicesObj).isEmpty()) {
            return "";
        }
        Object first = ((List<Object>) choicesObj).get(0);
        if (!(first instanceof Map<?, ?>)) {
            return "";
        }
        Object messageObj = ((Map<?, ?>) first).get("message");
        if (!(messageObj instanceof Map<?, ?>)) {
            return "";
        }
        Object content = ((Map<?, ?>) messageObj).get("content");
        if (content == null) {
            return "";
        }
        if (content instanceof String) {
            return ((String) content).trim();
        }
        if (content instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<Object>) content) {
                if (item instanceof Map<?, ?> im) {
                    Object text = im.get("text");
                    if (text != null) {
                        if (sb.length() > 0) {
                            sb.append("\n");
                        }
                        sb.append(text);
                    }
                }
            }
            return sb.toString().trim();
        }
        return String.valueOf(content).trim();
    }

    static String resolveChatCompletionsUrl(String base) {
        String b = base.trim();
        if (b.isEmpty()) {
            return "";
        }
        if (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        if (b.endsWith("/chat/completions")) {
            return b;
        }
        return b + "/chat/completions";
    }

    // ---- Primitive helpers ----

    private static String strOr(Object value) {
        return value != null ? String.valueOf(value) : "";
    }

    private static String strOr(Object value, String fallback) {
        if (value == null) return fallback;
        String s = String.valueOf(value);
        return s.isEmpty() ? fallback : s;
    }

    private static int intVal(Object value, int fallback) {
        if (value == null) return fallback;
        if (value instanceof Number) return ((Number) value).intValue();
        return Integer.parseInt(value.toString());
    }

    private static double doubleVal(Object value, double fallback) {
        if (value == null) return fallback;
        if (value instanceof Number) return ((Number) value).doubleValue();
        return Double.parseDouble(value.toString());
    }

    private static boolean boolVal(Object value, boolean fallback) {
        if (value == null) return fallback;
        if (value instanceof Boolean) return (Boolean) value;
        String s = value.toString().trim().toLowerCase();
        return "true".equals(s) || "1".equals(s) || "yes".equals(s);
    }

    private static String envStr(String key) {
        String v = System.getenv(key);
        return v != null ? v.trim() : "";
    }

    private static String envUrl(String envKey, String defaultUrl) {
        String v = System.getenv(envKey);
        if (v != null && !v.trim().isEmpty()) {
            return v.trim();
        }
        // Try Utils.envUrl if available
        try {
            return com.openjiuwen.swarm.common.Utils.envUrl(envKey, defaultUrl);
        } catch (Throwable t) {
            return defaultUrl;
        }
    }
}
