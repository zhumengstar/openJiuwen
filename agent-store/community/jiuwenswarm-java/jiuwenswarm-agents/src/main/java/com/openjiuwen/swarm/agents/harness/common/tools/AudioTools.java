/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Function;

/**
 * Audio-oriented agent tools: audio question answering and metadata identification.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.audio_tools}.
 *
 * <p>Two tools are exposed:
 * <ul>
 *   <li>{@code audio_question_answering} — transcribe/answer questions over a local
 *       or remote audio file via an OpenAI-compatible Chat Completions endpoint
 *       with {@code input_audio} content blocks.</li>
 *   <li>{@code audio_metadata} — identify title/artist via the ACRCloud API
 *       (HMAC-SHA1 signed multipart upload).</li>
 * </ul>
 *
 * <p>Audio duration is read via {@link AudioSystem} (WAV/PCM) with a best-effort
 * fallback; the Python version uses {@code wave} + {@code mutagen}. All
 * {@code async} coroutines are translated to synchronous Java methods.
 *
 * @since 0.2.5
 */
public final class AudioTools {

    private static final Logger LOG = LoggerFactory.getLogger(AudioTools.class);

    private static final String ACR_ACCESS_KEY = env("ACR_ACCESS_KEY", "");
    private static final String ACR_ACCESS_SECRET = env("ACR_ACCESS_SECRET", "");
    private static final String ACR_BASE_URL = env(
            "ACR_BASE_URL", "https://identify-ap-southeast-1.acrcloud.com/v1/identify");

    private static final int HTTP_TIMEOUT = 20;
    private static final long MAX_AUDIO_BYTES = 25L * 1024 * 1024;

    private static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final String SANDBOX_MARKER = "home/user";

    private static final Map<String, Object> AUDIO_EXT_MAP = mapOf(
            ".mp3", "mp3", ".wav", "wav", ".m4a", "m4a",
            ".aac", "aac", ".ogg", "ogg", ".flac", "flac", ".wma", "wma");

    private static final Map<String, Object> MIME_TO_FORMAT = mapOf(
            "mpeg", "mp3", "wav", "wav", "wave", "wav");

    private AudioTools() {
    }

    // ------------------------------------------------------------------
    // Extension / MIME helpers
    // ------------------------------------------------------------------

    /**
     * Resolve the audio file extension from a URL path and optional
     * {@code Content-Type} header, mirroring Python
     * {@code _resolve_audio_extension}.
     *
     * @param sourceUrl          the source URL
     * @param headerContentType  the response {@code Content-Type} header (may be {@code null})
     * @return the extension including the leading dot (defaults to {@code .mp3})
     */
    private static String resolveAudioExtension(String sourceUrl, String headerContentType) {
        String pathLower;
        try {
            pathLower = URI.create(sourceUrl).getPath().toLowerCase();
        } catch (Exception e) {
            pathLower = sourceUrl == null ? "" : sourceUrl.toLowerCase();
        }
        for (String ext : AUDIO_EXT_MAP.keySet()) {
            if (pathLower.endsWith(ext)) {
                return ext;
            }
        }
        if (headerContentType != null && !headerContentType.isEmpty()) {
            String ctLower = headerContentType.toLowerCase();
            for (Map.Entry<String, Object> e : MIME_TO_FORMAT.entrySet()) {
                if (ctLower.contains(e.getKey())) {
                    return "." + e.getValue();
                }
            }
            for (String extKey : AUDIO_EXT_MAP.keySet()) {
                if (ctLower.contains(extKey.substring(1))) {
                    return extKey;
                }
            }
        }
        return ".mp3";
    }

    /**
     * Compute the audio length in seconds, mirroring Python
     * {@code _compute_audio_length_seconds}.
     *
     * <p>Uses {@link AudioSystem} (JDK bundled) to read WAV/PCM frames and the
     * duration reported for other container formats. Throws
     * {@link IllegalArgumentException} when the duration cannot be determined.
     *
     * @param filePath audio file path
     * @return duration in seconds
     */
    private static double computeAudioLengthSeconds(String filePath) {
        Path path = Paths.get(filePath);
        // First attempt: AudioSystem for WAV/PCM frame-based formats.
        try (AudioInputStream ais = AudioSystem.getAudioInputStream(path.toFile())) {
            AudioFormat format = ais.getFormat();
            long frameLength = ais.getFrameLength();
            if (frameLength > 0 && format.getFrameRate() > 0) {
                double secs = frameLength / (double) format.getFrameRate();
                if (secs > 0) {
                    return secs;
                }
            }
        } catch (UnsupportedAudioFileException e) {
            LOG.debug("AudioSystem could not parse {} ({}); trying frame-size fallback", filePath, e.getMessage());
        } catch (Exception e) {
            LOG.debug("AudioSystem failed to read {}, trying file-size fallback", filePath, e);
        }

        // Fallback: estimate duration from file size + a nominal byte rate.
        try {
            long size = Files.size(path);
            if (size > 0) {
                // 16kHz mono 16-bit ≈ 32 000 bytes/s is a common speech rate used
                // by the gpt-4o-audio-preview family; this is an approximation
                // matching the Python mutagen best-effort path.
                double secs = size / 32000.0;
                if (secs > 0) {
                    return secs;
                }
            }
        } catch (IOException e) {
            LOG.debug("Failed to stat audio file {}", filePath, e);
        }
        throw new IllegalArgumentException("Unable to determine audio duration");
    }

    /**
     * Load an audio file and return {@code [base64, format]}, mirroring Python
     * {@code _load_audio_as_base64}.
     *
     * @param filePath audio file path
     * @return {@code String[]{base64, format}}
     */
    private static String[] loadAudioAsBase64(String filePath) throws IOException {
        byte[] rawBytes = Files.readAllBytes(Paths.get(filePath));
        String b64Str = Base64.getEncoder().encodeToString(rawBytes);
        String fmt = guessFormatFromPath(filePath);
        return new String[]{b64Str, fmt};
    }

    /**
     * Guess the audio format from the file extension, mirroring the
     * {@code mimetypes.guess_type} + {@code _MIME_TO_FORMAT} logic in Python.
     */
    private static String guessFormatFromPath(String filePath) {
        String ext = extOf(filePath).toLowerCase();
        if (ext.isEmpty()) {
            return "mp3";
        }
        // Map known extensions directly to their format token.
        Object mappedObj = AUDIO_EXT_MAP.get(ext);
        String mapped = mappedObj != null ? String.valueOf(mappedObj) : null;
        if (mapped != null) {
            return mapped;
        }
        return "mp3";
    }

    private static String extOf(String path) {
        if (path == null) {
            return "";
        }
        int dot = path.lastIndexOf('.');
        return dot >= 0 ? path.substring(dot) : "";
    }

    // ------------------------------------------------------------------
    // HTTP download
    // ------------------------------------------------------------------

    /**
     * Download a remote audio file to a temporary file, mirroring Python
     * {@code _download_audio_to_tempfile}.
     *
     * <p>Streams the response to disk, enforcing the 25&nbsp;MB size cap.
     *
     * @param url source URL
     * @return the temp file path
     */
    private static String downloadAudioToTempfile(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", DEFAULT_USER_AGENT)
                .timeout(Duration.ofSeconds(HTTP_TIMEOUT))
                .GET()
                .build();
        HttpClient client = buildHttpClient();
        HttpResponse<InputStream> response = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + response.statusCode());
        }
        String ct = response.headers().firstValue("Content-Type").orElse("");
        String ext = resolveAudioExtension(url, ct);
        Path tmp = Files.createTempFile("audio-", ext);

        long total = 0;
        try (InputStream in = response.body();
             java.io.OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_AUDIO_BYTES) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                        // best-effort cleanup
                    }
                    throw new IllegalArgumentException("Audio file exceeds size limit (25MB).");
                }
                out.write(buf, 0, n);
            }
        } catch (Exception e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best-effort cleanup
            }
            throw e;
        }
        return tmp.toAbsolutePath().toString();
    }

    // ------------------------------------------------------------------
    // Credentials
    // ------------------------------------------------------------------

    /**
     * Read audio API credentials from the environment, mirroring Python
     * {@code _create_openai_client_for_audio}.
     *
     * @return {@code String[]{apiKey, apiBase}}
     */
    private static String[] createOpenaiClientForAudio() {
        String key = envOr("AUDIO_API_KEY", envOr("API_KEY", ""));
        String base = envOr("AUDIO_API_BASE", envOr("API_BASE", ""));
        return new String[]{key, base};
    }

    private static String buildSandboxUnavailableMsg(String toolName) {
        return "The " + toolName + " tool cannot access to sandbox file, "
                + "please use the local path provided by original instruction";
    }

    private static String buildMissingKeyMsg(String toolName) {
        return "[ERROR]: AUDIO_API_KEY or API_KEY is not configured "
                + "for " + toolName + ".";
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null ? fallback : v;
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? fallback : v;
    }

    // ------------------------------------------------------------------
    // Tool: audio_question_answering
    // ------------------------------------------------------------------

    /**
     * Answer questions based on audio content.
     *
     * <p>Mirrors Python {@code audio_question_answering}. Sends a system message
     * plus a user message containing the question text and a base64-encoded
     * {@code input_audio} block to an OpenAI-compatible Chat Completions endpoint.
     *
     * @param audioPathOrUrl audio file path or URL
     * @param question       question about the audio
     * @return the model answer plus audio duration
     */
    @ToolDefinition(
            name = "audio_question_answering",
            description = "Answer questions based on audio content. Use this tool when the user provides "
                    + "an audio file and asks questions about the audio content, such as 'what is "
                    + "discussed in this audio', 'how many speakers', or any analysis requiring "
                    + "understanding of the audio."
    )
    public static String audioQuestionAnswering(String audioPathOrUrl, String question) {
        try {
            MultimodalConfig.applyAudioModelConfigFromYaml(Config.getConfig());
        } catch (Exception e) {
            LOG.debug("Failed to apply audio model config from yaml", e);
        }

        String[] creds = createOpenaiClientForAudio();
        String apiKey = creds[0];
        String apiBase = creds[1];
        if (apiKey.isEmpty()) {
            return buildMissingKeyMsg("audio question answering");
        }

        String audioModel = env("AUDIO_MODEL_NAME", "gpt-4o-audio-preview");
        LOG.info("[audio_question_answering] using model: {} (api_base: {})", audioModel, apiBase);

        try {
            String promptText = "Answer the following question based on the given audio information:\n\n"
                    + question;
            boolean cleanupNeeded = false;
            String targetPath = audioPathOrUrl;

            if (Files.exists(Paths.get(audioPathOrUrl))) {
                // use local file directly
            } else if (audioPathOrUrl.contains(SANDBOX_MARKER)) {
                return buildSandboxUnavailableMsg("audio_question_answering");
            } else {
                targetPath = downloadAudioToTempfile(audioPathOrUrl);
                cleanupNeeded = true;
            }

            String b64Data;
            String fmt;
            double duration;
            try {
                String[] loaded = loadAudioAsBase64(targetPath);
                b64Data = loaded[0];
                fmt = loaded[1];
                duration = computeAudioLengthSeconds(targetPath);
            } finally {
                if (cleanupNeeded && Files.exists(Paths.get(targetPath))) {
                    try {
                        Files.deleteIfExists(Paths.get(targetPath));
                    } catch (IOException ignored) {
                        // best-effort cleanup
                    }
                }
            }

            if (b64Data.isEmpty() || fmt.isEmpty()) {
                return "[ERROR]: Audio question answering failed: Failed to encode audio file.\n"
                        + "Note: Files from sandbox are not available. "
                        + "You should use local path given in the instruction.\n"
                        + "URLs must include the proper scheme (e.g., 'https://') "
                        + "and be publicly accessible. The file should be in a common audio "
                        + "format such as MP3.\n"
                        + "Note: YouTube video URL is not supported.";
            }

            Map<String, Object> textBlock = new LinkedHashMap<>();
            textBlock.put("type", "text");
            textBlock.put("text", promptText);

            Map<String, Object> audioData = new LinkedHashMap<>();
            audioData.put("data", b64Data);
            audioData.put("format", fmt);
            Map<String, Object> audioBlock = new LinkedHashMap<>();
            audioBlock.put("type", "input_audio");
            audioBlock.put("input_audio", audioData);

            List<Map<String, Object>> userContent = new ArrayList<>();
            userContent.add(textBlock);
            userContent.add(audioBlock);

            Map<String, Object> userMsg = new LinkedHashMap<>();
            userMsg.put("role", "user");
            userMsg.put("content", userContent);

            Map<String, Object> systemMsg = new LinkedHashMap<>();
            systemMsg.put("role", "system");
            systemMsg.put("content", "You are a helpful assistant specializing in audio analysis.");

            List<Map<String, Object>> messages = new ArrayList<>();
            messages.add(systemMsg);
            messages.add(userMsg);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", audioModel);
            payload.put("messages", messages);

            String endpoint = resolveChatCompletionsEndpoint(apiBase);
            String answer = callChatCompletions(endpoint, apiKey, payload);
            return answer + "\n\nAudio duration: " + duration + " seconds";
        } catch (Exception err) {
            return "[ERROR]: Audio question answering failed when calling OpenAI API: " + err + "\n"
                    + "Note: Files from sandbox are not available. "
                    + "You should use local path given in the instruction. "
                    + "The file should be in a common audio format such as MP3, WAV, or M4A.\n"
                    + "Note: YouTube video URL is not supported.";
        }
    }

    // ------------------------------------------------------------------
    // Tool: audio_metadata
    // ------------------------------------------------------------------

    /**
     * Identify the metadata (name, author, year) of an audio file via ACRCloud.
     *
     * <p>Mirrors Python {@code audio_metadata}. Computes the HMAC-SHA1 signature
     * over the canonical signature string, uploads the audio sample as a
     * multipart form, and parses the {@code metadata.music} or
     * {@code metadata.humming} result. Returns duration only when ACR
     * credentials are missing or the audio exceeds 15 seconds.
     *
     * @param audioPathOrUrl audio file path or URL
     * @return the identified metadata or an error message
     */
    @ToolDefinition(
            name = "audio_metadata",
            description = "Identify the metadata (name, author, year) of the given audio file using the ACRCloud API."
    )
    public static String audioMetadata(String audioPathOrUrl) {
        boolean cleanup = false;
        String localPath = audioPathOrUrl;

        try {
            if (Files.exists(Paths.get(audioPathOrUrl))) {
                // use local file directly
            } else if (audioPathOrUrl.contains(SANDBOX_MARKER)) {
                return "The audio_question_answering tool cannot access to sandbox file, "
                        + "please use a local path instead. If the audio file has been preprocessed "
                        + "in the sandbox, please download the file to your local machine and use "
                        + "the local path instead.";
            } else {
                localPath = downloadAudioToTempfile(audioPathOrUrl);
                cleanup = true;
            }

            double duration = computeAudioLengthSeconds(localPath);

            if (ACR_ACCESS_KEY.isEmpty() || ACR_ACCESS_SECRET.isEmpty()) {
                return String.format("Duration (seconds): %.2f%n", duration)
                        + "Note: Title/artist identification is disabled because ACR credentials are not provided.";
            }

            if (duration > 15) {
                return "The audio_metadata tool is better used to process audio file with less than 15 seconds, "
                        + "please cut your audio file to a small one and try again.";
            }

            long ts = System.currentTimeMillis() / 1000L;
            String sigBase = "POST\n/v1/identify\n" + ACR_ACCESS_KEY + "\naudio\n1\n" + ts;
            String sig = hmacSha1Base64(ACR_ACCESS_SECRET, sigBase);

            String fname = Paths.get(localPath).getFileName().toString();
            long fsize = Files.size(Paths.get(localPath));
            String uploadFmt = guessFormatFromPath(localPath);

            byte[] sampleBytes = Files.readAllBytes(Paths.get(localPath));
            String boundary = "----jiuwenacr" + UUID.randomUUID().toString().replace("-", "");
            byte[] bodyBytes = buildAcrMultipartBytes(boundary, fname, sampleBytes, uploadFmt,
                    ACR_ACCESS_KEY, fsize, ts, sig);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ACR_BASE_URL))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .timeout(Duration.ofSeconds(HTTP_TIMEOUT))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
                    .build();

            HttpClient client = buildHttpClient();
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            String text = new String(response.body() == null ? new byte[0] : response.body(),
                    StandardCharsets.UTF_8);
            Map<String, Object> parsed = Json.parseMap(text);

            Object metaObj = parsed.get("metadata");
            Map<String, Object> meta = metaObj instanceof Map<?, ?> m
                    ? castStringMap(m) : new LinkedHashMap<>();

            if (meta.containsKey("humming")) {
                Object itemsObj = meta.get("humming");
                if (itemsObj instanceof List<?> items) {
                    List<Object> scored = new ArrayList<>();
                    for (Object o : items) {
                        if (o instanceof Map<?, ?> im) {
                            Map<String, Object> itm = castStringMap(im);
                            scored.add(itm);
                        }
                    }
                    scored.sort((a, b) -> {
                        Long da = toLong(((Map<?, ?>) a).get("duration_ms"));
                        Long db = toLong(((Map<?, ?>) b).get("duration_ms"));
                        return Long.compare(db == null ? 0 : db, da == null ? 0 : da);
                    });
                    if (!scored.isEmpty()) {
                        Map<?, ?> best = (Map<?, ?>) scored.get(0);
                        return "Name: " + best.get("title") + ", Artist: "
                                + firstArtistName(best.get("artists")) + ", Release Date: "
                                + best.get("release_date") + ". Note: score=" + best.get("score");
                    }
                }
            } else if (meta.containsKey("music")) {
                Object musicObj = meta.get("music");
                if (musicObj instanceof List<?> music && !music.isEmpty()
                        && music.get(0) instanceof Map<?, ?> itm) {
                    return "Name: " + itm.get("title") + ", Artist: "
                            + firstArtistName(itm.get("artists")) + ", Release Date: "
                            + itm.get("release_date") + ".";
                }
            }
            return String.format("Duration (seconds): %.2f%n", duration)
                    + "ACR: No metadata found for the given audio file.";
        } catch (Exception err) {
            return "[ERROR]: Audio metadata identification failed: " + err + "\n";
        } finally {
            if (cleanup && Files.exists(Paths.get(localPath))) {
                try {
                    Files.deleteIfExists(Paths.get(localPath));
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
            }
        }
    }

    /**
     * Extract the first artist name from an {@code artists} list value.
     */
    private static String firstArtistName(Object artistsObj) {
        if (artistsObj instanceof List<?> list && !list.isEmpty()
                && list.get(0) instanceof Map<?, ?> first) {
            Object name = first.get("name");
            return name == null ? "" : String.valueOf(name);
        }
        return "";
    }

    /**
     * Build the ACRCloud multipart/form-data body as raw bytes, mixing UTF-8
     * text fields with the binary audio sample, mirroring the Python
     * {@code requests.post(..., files=..., data=...)} form upload.
     */
    private static byte[] buildAcrMultipartBytes(
            String boundary, String fileName, byte[] sampleBytes, String fmt,
            String accessKey, long sampleBytesSize, long ts, String sig) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] nl = "\r\n".getBytes(StandardCharsets.UTF_8);
        addFieldBytes(out, boundary, "access_key", accessKey, nl);
        addFieldBytes(out, boundary, "sample_bytes", String.valueOf(sampleBytesSize), nl);
        addFieldBytes(out, boundary, "timestamp", String.valueOf(ts), nl);
        addFieldBytes(out, boundary, "signature", sig, nl);
        addFieldBytes(out, boundary, "data_type", "audio", nl);
        addFieldBytes(out, boundary, "signature_version", "1", nl);

        // File part
        StringBuilder header = new StringBuilder();
        header.append("--").append(boundary).append("\r\n");
        header.append("Content-Disposition: form-data; name=\"sample\"; filename=\"")
                .append(fileName).append("\"\r\n");
        header.append("Content-Type: ").append(fmt).append("\r\n\r\n");
        out.write(header.toString().getBytes(StandardCharsets.UTF_8));
        out.write(sampleBytes);
        out.write(nl);
        // Closing boundary
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static void addFieldBytes(ByteArrayOutputStream out, String boundary,
                                      String name, String value, byte[] nl) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("--").append(boundary).append("\r\n");
        sb.append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n");
        sb.append(value).append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // HMAC / helpers
    // ------------------------------------------------------------------

    /**
     * Compute the HMAC-SHA1 signature and base64-encode it, mirroring Python
     * {@code hmac.new(secret, msg, hashlib.sha1).digest()} + base64.
     *
     * @param secret HMAC secret
     * @param msg    message
     * @return base64-encoded HMAC-SHA1 digest
     */
    private static String hmacSha1Base64(String secret, String msg) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    secret.getBytes(StandardCharsets.US_ASCII), "HmacSHA1"));
            byte[] digest = mac.doFinal(msg.getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new RuntimeException("Failed to compute HMAC-SHA1 signature", e);
        }
    }

    private static Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        return (Map<String, Object>) (Map<String, ?>) m;
    }

    // ------------------------------------------------------------------
    // HTTP client + chat completions
    // ------------------------------------------------------------------

    /**
     * Build an {@link HttpClient} that honors the shared SSL verification
     * setting (see {@link SslConfig}).
     */
    private static HttpClient buildHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(HTTP_TIMEOUT));
        if (!SslConfig.getRequestsVerify()) {
            builder.sslContext(SslConfig.getInsecureSslContext());
        }
        return builder.build();
    }

    /**
     * Resolve the OpenAI Chat Completions endpoint from a base URL.
     */
    private static String resolveChatCompletionsEndpoint(String apiBase) {
        String endpoint = apiBase;
        if (endpoint == null || endpoint.isEmpty()) {
            endpoint = "https://api.openai.com/v1";
        }
        endpoint = endpoint.replaceAll("/+$", "");
        if (!endpoint.endsWith("/chat/completions")) {
            if (endpoint.endsWith("/v1")) {
                endpoint = endpoint + "/chat/completions";
            } else {
                endpoint = endpoint + "/v1/chat/completions";
            }
        }
        return endpoint;
    }

    /**
     * POST to an OpenAI Chat Completions endpoint and return the first choice's
     * message content.
     */
    @SuppressWarnings("unchecked")
    private static String callChatCompletions(String endpoint, String apiKey,
                                              Map<String, Object> payload) throws Exception {
        String body = Json.stringify(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpClient client = buildHttpClient();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status >= 400) {
            throw new RuntimeException("HTTP " + status + ": " + response.body());
        }
        Map<String, Object> parsed = Json.parseMap(response.body());
        Object choicesObj = parsed.get("choices");
        if (choicesObj instanceof List<?> choices && !choices.isEmpty()) {
            Object first = choices.get(0);
            if (first instanceof Map<?, ?> choice) {
                Object message = choice.get("message");
                if (message instanceof Map<?, ?> msg) {
                    Object content = msg.get("content");
                    return content == null ? "" : String.valueOf(content);
                }
            }
        }
        return "";
    }

    // ------------------------------------------------------------------
    // Tool registration
    // ------------------------------------------------------------------

    /**
     * Return audio tools for agent registration.
     *
     * @return list of registered tools
     */
    public List<Object> getTools() {
        return new ArrayList<>(List.of(
                makeTool(
                        "audio_question_answering",
                        "Answer questions based on audio content. Use this tool when the user provides "
                                + "an audio file and asks questions about the audio content, such as 'what is "
                                + "discussed in this audio', 'how many speakers', or any analysis requiring "
                                + "understanding of the audio.",
                        buildAqaInputParams(),
                        inputs -> {
                            String audio = asStr(inputs.get("audio_path_or_url"));
                            String q = asStr(inputs.get("question"));
                            return audioQuestionAnswering(audio, q);
                        }),
                makeTool(
                        "audio_metadata",
                        "Identify the metadata (name, author, year) of the given audio file using the ACRCloud API.",
                        buildMetadataInputParams(),
                        inputs -> {
                            String audio = asStr(inputs.get("audio_path_or_url"));
                            return audioMetadata(audio);
                        })
        ));
    }

    private static Tool makeTool(
            String name, String description,
            Map<String, Object> inputParams,
            Function<Map<String, Object>, Object> func) {
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .build();
        return new LocalFunction(card, func);
    }

    private static Map<String, Object> buildAqaInputParams() {
        Map<String, Object> audioProp = mapOf(
                "type", "string",
                "description", "Audio file path or URL.");
        Map<String, Object> questionProp = mapOf(
                "type", "string",
                "description", "Question about the audio content.");
        return mapOf(
                "type", "object",
                "properties", mapOf(
                        "audio_path_or_url", audioProp,
                        "question", questionProp),
                "required", List.of("audio_path_or_url", "question"));
    }

    private static Map<String, Object> buildMetadataInputParams() {
        Map<String, Object> audioProp = mapOf(
                "type", "string",
                "description", "Audio file path or URL.");
        return mapOf(
                "type", "object",
                "properties", mapOf("audio_path_or_url", audioProp),
                "required", List.of("audio_path_or_url"));
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static String asStr(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String asStr(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value);
        return s.isEmpty() ? fallback : s;
    }

    /**
     * Build a {@link LinkedHashMap} from alternating key/value arguments.
     */
    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }
}
