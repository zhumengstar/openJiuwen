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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Image-oriented agent tools: visual question answering and image generation.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.image_tools}.
 *
 * <p>Two tools are exposed:
 * <ul>
 *   <li>{@code visual_question_answering} — OCR + VQA over a local image file or
 *       HTTP URL via an OpenAI-compatible Chat Completions vision endpoint
 *       (the Gemini path is stubbed until the Google genai client is available).</li>
 *   <li>{@code generate_image} — text-to-image via the internal {@code Model}
 *       abstraction (DashScope, etc.); the backend {@code generate_image} call
 *       is stubbed until {@code openjiuwen.core.foundation.llm.Model} is translated.</li>
 * </ul>
 *
 * <p>All {@code async} Python coroutines are translated to synchronous Java methods.
 * Retries use blocking {@link Thread#sleep} waits mirroring the Python back-off
 * schedule.
 *
 * @since 0.2.5
 */
public final class ImageTools {

    private static final Logger LOG = LoggerFactory.getLogger(ImageTools.class);

    private static final String SANDBOX_MARKER = "home/user";

    private static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36";

    private ImageTools() {
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Path helper mirroring Python {@code _PathHelper}.
     */
    private static final class PathHelper {
        private PathHelper() {
        }

        static boolean isSandbox(String p) {
            return p != null && p.contains(SANDBOX_MARKER);
        }

        static String toHttps(String u) {
            if (u == null) {
                return u;
            }
            if (u.startsWith("http://")) {
                return "https://" + u.substring("http://".length());
            }
            if (!u.startsWith("https://")) {
                return "https://" + u;
            }
            return u;
        }
    }

    /**
     * MIME resolver mirroring Python {@code _MimeResolver}.
     */
    private static final class MimeResolver {
        private static final Map<String, String> EXT_MAP = Map.of(
                ".jpg", "image/jpeg",
                ".jpeg", "image/jpeg",
                ".png", "image/png",
                ".gif", "image/gif",
                ".webp", "image/webp");

        static String fromPath(String path) {
            if (path == null) {
                return "image/jpeg";
            }
            int dot = path.lastIndexOf('.');
            String ext = dot >= 0 ? path.substring(dot).toLowerCase() : "";
            return EXT_MAP.getOrDefault(ext, "image/jpeg");
        }
    }

    /**
     * Retry executor mirroring Python {@code _RetryExecutor.with_backoff}.
     *
     * <p>Runs {@code supplier} up to {@code maxTries} times, sleeping
     * {@code baseDelay^attempt} seconds between failures. On the final failure,
     * the {@code onFailure} callback (if any) is invoked; otherwise the last
     * exception is rethrown.
     */
    private static <T> T withBackoff(
            Supplier<T> supplier, int maxTries, int baseDelay,
            FailureHandler<T> onFailure) throws Exception {
        Exception lastErr = null;
        for (int i = 1; i <= maxTries; i++) {
            try {
                return supplier.get();
            } catch (Exception e) {
                lastErr = e;
                if (i == maxTries) {
                    if (onFailure != null) {
                        return onFailure.handle(maxTries, e);
                    }
                    throw e;
                }
                long sleepSec = (long) Math.pow(baseDelay, i);
                try {
                    TimeUnit.SECONDS.sleep(sleepSec);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (onFailure != null && lastErr != null) {
            return onFailure.handle(maxTries, lastErr);
        }
        throw new RuntimeException("Retry exhausted");
    }

    @FunctionalInterface
    private interface Supplier<T> {
        T get() throws Exception;
    }

    @FunctionalInterface
    private interface FailureHandler<T> {
        T handle(int tries, Exception exc);
    }

    // ------------------------------------------------------------------
    // Credentials
    // ------------------------------------------------------------------

    /**
     * Read vision API credentials from the environment, mirroring Python
     * {@code _get_vision_api_credentials}.
     *
     * @return {@code [apiKey, apiBase, model]}
     */
    private static String[] getVisionApiCredentials() {
        String k = envOr("VISION_API_KEY", envOr("API_KEY", ""));
        String b = envOr("VISION_API_BASE", envOr("API_BASE", ""));
        String m = envOr("VISION_MODEL_NAME", "gpt-4o");
        return new String[]{k, b, m};
    }

    /**
     * Read image-generation API credentials from the environment, mirroring
     * Python {@code _get_image_gen_api_credentials}.
     *
     * @return {@code [apiKey, apiBase, model, provider]}
     */
    private static String[] getImageGenApiCredentials() {
        String k = envOr("IMAGE_GEN_API_KEY", envOr("API_KEY", ""));
        String b = envOr("IMAGE_GEN_API_BASE", envOr("API_BASE", "https://dashscope.aliyuncs.com/api/v1"));
        String m = envOr("IMAGE_GEN_MODEL_NAME", "wanx-v1");
        String p = envOr("IMAGE_GEN_PROVIDER", "DashScope");
        return new String[]{k, b, m, p};
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? fallback : v;
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null ? fallback : v;
    }

    private static String makeSandboxErrorMsg() {
        return "The visual_question_answering tool cannot access to sandbox file, "
                + "please use the local path provided by original instruction";
    }

    private static String makeMissingKeyError() {
        return "[ERROR]: VISION_API_KEY or API_KEY is not configured "
                + "for vision question answering.";
    }

    // ------------------------------------------------------------------
    // OpenAI-compatible vision call
    // ------------------------------------------------------------------

    /**
     * Invoke an OpenAI-compatible Chat Completions vision endpoint, mirroring
     * Python {@code _invoke_openai_vision}.
     *
     * <p>Local files are base64-encoded into a {@code data:} URL; HTTP URLs are
     * passed through; sandbox paths (containing {@code home/user}) are rejected.
     *
     * @param src image file path or HTTP URL
     * @param q   prompt/question
     * @return the model response text (or an error string)
     */
    @SuppressWarnings("unchecked")
    private static String invokeOpenaiVision(String src, String q) {
        String[] creds = getVisionApiCredentials();
        String apiKey = creds[0];
        String apiBase = creds[1];
        String model = creds[2];
        if (apiKey.isEmpty()) {
            return makeMissingKeyError();
        }

        try {
            Map<String, Object> imgBlock;
            Path localPath = Paths.get(src);
            if (Files.exists(localPath)) {
                byte[] imgBytes = Files.readAllBytes(localPath);
                String b64 = Base64.getEncoder().encodeToString(imgBytes);
                String mime = MimeResolver.fromPath(src);
                imgBlock = new LinkedHashMap<>();
                imgBlock.put("type", "image_url");
                Map<String, Object> urlBlock = new LinkedHashMap<>();
                urlBlock.put("url", "data:" + mime + ";base64," + b64);
                imgBlock.put("image_url", urlBlock);
            } else if (PathHelper.isSandbox(src)) {
                return makeSandboxErrorMsg();
            } else {
                imgBlock = new LinkedHashMap<>();
                imgBlock.put("type", "image_url");
                Map<String, Object> urlBlock = new LinkedHashMap<>();
                urlBlock.put("url", src);
                imgBlock.put("image_url", urlBlock);
            }

            Map<String, Object> textBlock = new LinkedHashMap<>();
            textBlock.put("type", "text");
            textBlock.put("text", q);
            List<Map<String, Object>> content = new ArrayList<>();
            content.add(textBlock);
            content.add(imgBlock);

            Map<String, Object> userMsg = new LinkedHashMap<>();
            userMsg.put("role", "user");
            userMsg.put("content", content);

            List<Map<String, Object>> msgs = new ArrayList<>();
            msgs.add(userMsg);

            // Resolve the OpenAI Chat Completions endpoint URL.
            String endpoint = apiBase;
            if (endpoint.isEmpty()) {
                endpoint = "https://api.openai.com/v1";
            }
            if (!endpoint.endsWith("/chat/completions")) {
                endpoint = endpoint.replaceAll("/+$", "");
                if (endpoint.endsWith("/v1")) {
                    endpoint = endpoint + "/chat/completions";
                } else {
                    endpoint = endpoint + "/v1/chat/completions";
                }
            }

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("messages", msgs);

            final String finalEndpoint = endpoint;
            final String finalApiKey = apiKey;

            String response = withBackoff(() -> callChatCompletions(finalEndpoint, finalApiKey, payload),
                    3, 4, (tries, exc) ->
                            "Visual Question Answering (Client) failed after " + tries
                                    + " retries: " + exc + "\n");
            return response;
        } catch (Exception ex) {
            return "[ERROR]: OpenAI Error: " + ex;
        }
    }

    /**
     * POST to an OpenAI Chat Completions endpoint and return the first choice's
     * message content, raising when the response text is empty.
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
                    String text = content == null ? "" : String.valueOf(content).trim();
                    if (text.isEmpty()) {
                        throw new RuntimeException("Response text is empty or None");
                    }
                    return text;
                }
            }
        }
        throw new RuntimeException("Response text is empty or None");
    }

    /**
     * Invoke Gemini vision, mirroring Python {@code _invoke_gemini_vision}.
     *
     * <p><b>STUB:</b> The Google {@code genai} client has no Java counterpart wired
     * up here. Until it is available, this logs a warning and returns an error
     * string so the {@code visual_question_answering} tool still works via the
     * OpenAI-compatible path.
     *
     * @param src image file path or URL
     * @param q   question
     * @return error string (stubbed)
     */
    private static String invokeGeminiVision(String src, String q) {
        String geminiKey = env("GEMINI_API_KEY", "");
        if (geminiKey.isEmpty()) {
            return "[ERROR]: GEMINI_API_KEY is not configured for Gemini vision.";
        }
        LOG.warn("invokeGeminiVision: Google genai client not yet translated; returning stub error");
        return "[ERROR]: Gemini Error: genai client not available in Java build";
    }

    // ------------------------------------------------------------------
    // Prompts
    // ------------------------------------------------------------------

    private static final String OCR_INSTRUCTIONS =
            "You are an expert OCR engine. Examine the provided image thoroughly and "
                    + "transcribe every piece of visible text with high fidelity.\n\n"
                    + "GUIDELINES:\n"
                    + "- Perform a full sweep of the image — check every region including margins, "
                    + "corners, and overlapping areas.\n"
                    + "- Capture everything: titles, subtitles, annotations, footnotes, stamps, "
                    + "logos with text, watermarks, and any other textual elements.\n"
                    + "- Keep the original layout: respect paragraph breaks, indentation, and "
                    + "visual hierarchy.\n"
                    + "- Do not skip digits, punctuation marks, or special symbols.\n"
                    + "- After the first pass, re-examine the image to catch anything overlooked.\n"
                    + "- For illegible or partially hidden text, provide your best interpretation "
                    + "rather than omitting it. Note the uncertainty when applicable.\n\n"
                    + "The output will be consumed by a downstream system that has no visual "
                    + "access to this image. Therefore, err on the side of inclusion — report "
                    + "even tentative readings so that no information is silently dropped.\n\n"
                    + "Output the transcribed text only, preserving the original structure. "
                    + "Reply 'No text found' when the image contains no text whatsoever. "
                    + "For regions that might contain text but cannot be reliably read, "
                    + "include a brief description of what you observe.";

    /**
     * Build the VQA prompt, mirroring Python {@code _build_vqa_prompt}.
     *
     * @param ocrResult OCR transcript
     * @param question  user question
     * @return the assembled prompt
     */
    private static String buildVqaPrompt(String ocrResult, String question) {
        return "You are a detail-oriented visual analyst. Study the image carefully "
                + "and compose a well-reasoned answer to the user's question.\n\n"
                + "ANALYSIS GUIDELINES:\n"
                + "- Inspect the image repeatedly to notice subtle details — objects, "
                + "spatial layout, colors, text, and any faint or partially visible elements.\n"
                + "- Cross-validate your visual observations against the OCR transcript "
                + "provided below to ensure factual consistency.\n"
                + "- Reason through the question incrementally before giving a final answer; "
                + "this is especially important for questions involving multiple objects.\n"
                + "- Consider alternative interpretations of ambiguous regions before "
                + "committing to a single conclusion.\n"
                + "- Revisit specific areas of the image to confirm or revise your "
                + "initial impressions.\n"
                + "- Favor concrete, specific descriptions over vague generalizations.\n"
                + "- When you encounter blurry, occluded, or uncertain content, describe "
                + "what you observe in words instead of skipping it. It is better to "
                + "include a tentative observation than to omit potentially relevant information.\n\n"
                + "CONTEXT — OCR transcript (may be partial or contain errors):\n"
                + ocrResult + "\n\n"
                + "QUESTION:\n"
                + question + "\n\n"
                + "Deliver a thorough response grounded in careful observation. "
                + "Highlight any elements you are uncertain about.\n"
                + "If the subject is an animal, apply the following naming conventions:\n\n"
                + "ANIMAL NAMING RULES:\n"
                + "- Use only the simplest common name. Omit species or regional qualifiers "
                + "unless the user specifically asks for them. For example, say 'puffin' "
                + "instead of 'Atlantic puffin'.\n"
                + "- When multiple species are plausible, prefer the broader category.\n"
                + "- If you cannot determine the exact species, give the generic name and "
                + "only mention uncertainty when species-level identification is requested.\n";
    }

    // ------------------------------------------------------------------
    // Tools: visual_question_answering
    // ------------------------------------------------------------------

    /**
     * Analyze and understand image content.
     *
     * <p>Mirrors Python {@code visual_question_answering}. Runs OCR then VQA over
     * the image via the OpenAI-compatible vision endpoint, and returns both
     * transcripts.
     *
     * @param imagePathOrUrl image file path or URL
     * @param question       question about the image
     * @return OCR + VQA results
     */
    @ToolDefinition(
            name = "visual_question_answering",
            description = "Analyze and understand image content. Use this tool when the user provides "
                    + "an image file path (e.g., .jpg, .png, .gif) or image URL and asks questions "
                    + "about the image content, such as describing objects, scenes, text (OCR), "
                    + "or people in the image."
    )
    public static String visualQuestionAnswering(String imagePathOrUrl, String question) {
        try {
            MultimodalConfig.applyVisionModelConfigFromYaml(Config.getConfig());
        } catch (Exception e) {
            LOG.debug("Failed to apply vision model config from yaml", e);
        }

        String[] creds = getVisionApiCredentials();
        String visionModel = creds[2];
        String visionApiBase = creds[1];
        LOG.info("[visual_question_answering] using model: {} (api_base: {})", visionModel, visionApiBase);

        String ocrOut = invokeOpenaiVision(imagePathOrUrl, OCR_INSTRUCTIONS);
        String vqaOut = invokeOpenaiVision(imagePathOrUrl, buildVqaPrompt(ocrOut, question));
        LOG.info("Visual Question Answering tool called via OpenRouter (Gemini model)");
        LOG.info("OCR results: {}", ocrOut);
        LOG.info("VQA results: {}", vqaOut);
        return "OCR results:\n" + ocrOut + "\n\nVQA result:\n" + vqaOut;
    }

    // ------------------------------------------------------------------
    // Tools: generate_image
    // ------------------------------------------------------------------

    /**
     * Generate an image via the internal {@code Model} abstraction.
     *
     * <p>Mirrors Python {@code _invoke_model_image_generation}. Reads the
     * {@code models.image_gen.model_config} from {@code config.yaml} (falling back
     * to environment variables), then calls {@code Model.generate_image}.
     *
     * <p><b>STUB:</b> {@code openjiuwen.core.foundation.llm.Model} is not yet
     * translated to Java, so the actual generation call logs a warning and returns
     * an error map. The credential resolution and output-path logic is translated
     * faithfully so it activates as soon as the {@code Model} backend lands.
     *
     * @param prompt  text description for image generation
     * @param size    image size (e.g. {@code 1024x1024})
     * @param quality image quality ({@code standard} or {@code hd})
     * @return map with {@code image_path} or {@code error}
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeModelImageGeneration(
            String prompt, String size, String quality) {
        Map<String, Object> mc = MultimodalConfig.getModelConfig(Config.getConfig() != null
                ? Config.getConfig() : new LinkedHashMap<>(), "image_gen");

        String apiKey = strOr(mc.get("api_key"),
                envOr("IMAGE_GEN_API_KEY", envOr("API_KEY", ""))).trim();
        String apiBase = strOr(mc.get("api_base"),
                envOr("IMAGE_GEN_API_BASE", envOr("API_BASE", "https://dashscope.aliyuncs.com/api/v1"))).trim();
        if (apiKey.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "[ERROR]: IMAGE_GEN_API_KEY or API_KEY is not configured for image generation.");
            return err;
        }

        String model = strOr(strOr(mc.get("model_name"), String.valueOf(mc.get("model"))),
                envOr("IMAGE_GEN_MODEL_NAME", "wanx-v1")).trim();
        String provider = strOr(strOr(mc.get("client_provider"), String.valueOf(mc.get("model_provider"))),
                envOr("IMAGE_GEN_PROVIDER", "DashScope")).trim();

        try {
            // TODO: translate openjiuwen.core.foundation.llm.Model / ModelClientConfig /
            // ModelRequestConfig / UserMessage and invoke model.generate_image(...).
            LOG.warn("invokeModelImageGeneration: openjiuwen.core.foundation.llm.Model not yet "
                    + "translated; returning stub error (model={}, provider={})", model, provider);
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "[ERROR]: Image generation backend (Model.generate_image) not available in Java build");
            return err;
        } catch (Exception ex) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "[ERROR]: Image generation failed: " + ex);
            return err;
        }
    }

    /**
     * Generate an image from a text description.
     *
     * <p>Mirrors Python {@code generate_image}.
     *
     * @param prompt  text description of the image to generate
     * @param size    image size (e.g. {@code 1024x1024})
     * @param quality image quality ({@code standard} or {@code hd})
     * @param saveDir optional directory to save the image (may be {@code null})
     * @return path to the generated image file or an error message
     */
    @ToolDefinition(
            name = "generate_image",
            description = "Generate an image from a text description using AI image generation models. "
                    + "Use this tool when the user wants to create an image based on a text prompt. "
                    + "Returns the path to the saved generated image file."
    )
    public static String generateImage(String prompt, String size, String quality, String saveDir) {
        try {
            MultimodalConfig.applyImageGenModelConfigFromYaml(Config.getConfig());
        } catch (Exception e) {
            LOG.debug("Failed to apply image_gen model config from yaml", e);
        }

        String[] creds = getImageGenApiCredentials();
        String model = creds[2];
        String provider = creds[3];
        LOG.info("[generate_image] using model: {}, provider: {}, size: {}, quality: {}",
                model, provider, size, quality);

        Map<String, Object> result = invokeModelImageGeneration(prompt, size, quality);

        if (result.containsKey("error")) {
            return String.valueOf(result.get("error"));
        }

        String imagePath = strOr(result.get("image_path"), "");

        // Move to a custom save directory when requested.
        if (saveDir != null && !saveDir.isEmpty()) {
            try {
                Path savePath = Paths.get(saveDir);
                Files.createDirectories(savePath);
                Path source = Paths.get(imagePath);
                Path newPath = savePath.resolve(source.getFileName().toString());
                Files.move(source, newPath,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                imagePath = newPath.toAbsolutePath().toString();
            } catch (Exception e) {
                LOG.warn("Failed to relocate generated image to {}: {}", saveDir, e.getMessage());
            }
        }

        Object revisedPromptObj = result.get("revised_prompt");
        String revisedPrompt = revisedPromptObj == null ? prompt : String.valueOf(revisedPromptObj);
        Object originalUrlObj = result.get("original_url");
        String originalUrl = originalUrlObj == null ? "" : String.valueOf(originalUrlObj);

        List<String> responseParts = new ArrayList<>();
        responseParts.add("Image generated successfully!");
        responseParts.add("Saved to: " + imagePath);
        responseParts.add("Prompt: " + prompt);
        if (!revisedPrompt.equals(prompt)) {
            responseParts.add("Revised prompt: " + revisedPrompt);
        }
        if (!originalUrl.isEmpty()) {
            responseParts.add("Original URL: " + originalUrl);
        }
        return String.join("\n", responseParts);
    }

    // ------------------------------------------------------------------
    // HTTP client + download helper
    // ------------------------------------------------------------------

    /**
     * Build an {@link HttpClient} that honors the shared SSL verification
     * setting (see {@link SslConfig}).
     *
     * @return a new HTTP client
     */
    private static HttpClient buildHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30));
        if (!SslConfig.getRequestsVerify()) {
            builder.sslContext(SslConfig.getInsecureSslContext());
        }
        return builder.build();
    }

    /**
     * Download a binary resource (e.g. a generated image URL) into a byte array,
     * mirroring the {@code requests.get(...).content} usage in Python.
     *
     * @param url URL to fetch
     * @return raw bytes
     */
    private static byte[] downloadBytes(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", DEFAULT_USER_AGENT)
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
        HttpClient client = buildHttpClient();
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + response.statusCode());
        }
        return response.body() == null ? new byte[0] : response.body();
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /**
     * Coerce a value to a non-null string, falling back when null/empty.
     *
     * @param value    value
     * @param fallback fallback when value is null/empty
     * @return the string
     */
    private static String strOr(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value);
        return s.isEmpty() ? fallback : s;
    }

    // ------------------------------------------------------------------
    // Tool registration
    // ------------------------------------------------------------------

    /**
     * Return image tools for agent registration.
     *
     * @return list of registered tools
     */
    public List<Object> getTools() {
        return new ArrayList<>(List.of(
                makeTool(
                        "visual_question_answering",
                        "Analyze and understand image content. Use this tool when the user provides "
                                + "an image file path (e.g., .jpg, .png, .gif) or image URL and asks questions "
                                + "about the image content, such as describing objects, scenes, text (OCR), "
                                + "or people in the image.",
                        buildVqaInputParams(),
                        inputs -> {
                            String image = asStr(inputs.get("image_path_or_url"));
                            String q = asStr(inputs.get("question"));
                            return visualQuestionAnswering(image, q);
                        }),
                makeTool(
                        "generate_image",
                        "Generate an image from a text description using AI image generation models. "
                                + "Use this tool when the user wants to create an image based on a text prompt. "
                                + "Returns the path to the saved generated image file.",
                        buildGenerateImageInputParams(),
                        inputs -> {
                            String prompt = asStr(inputs.get("prompt"));
                            String size = asStr(inputs.get("size"), "1024x1024");
                            String quality = asStr(inputs.get("quality"), "standard");
                            String saveDir = asStr(inputs.get("save_dir"), null);
                            return generateImage(prompt, size, quality, saveDir);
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

    private static Map<String, Object> buildVqaInputParams() {
        Map<String, Object> imageProp = mapOf(
                "type", "string",
                "description", "Image file path (e.g., .jpg, .png, .gif) or image URL.");
        Map<String, Object> questionProp = mapOf(
                "type", "string",
                "description", "Question about the image content.");
        return mapOf(
                "type", "object",
                "properties", mapOf(
                        "image_path_or_url", imageProp,
                        "question", questionProp),
                "required", List.of("image_path_or_url", "question"));
    }

    private static Map<String, Object> buildGenerateImageInputParams() {
        Map<String, Object> promptProp = mapOf(
                "type", "string",
                "description", "Text description of the image to generate.");
        Map<String, Object> sizeProp = mapOf(
                "type", "string",
                "description", "Image size, options: 256x256, 512x512, 1024x1024, 1792x1024, 1024x1792.",
                "default", "1024x1024");
        Map<String, Object> qualityProp = mapOf(
                "type", "string",
                "description", "Image quality, standard or hd.",
                "default", "standard");
        Map<String, Object> saveDirProp = mapOf(
                "type", "string",
                "description", "Optional directory to save the image (defaults to the agent workspace).");
        return mapOf(
                "type", "object",
                "properties", mapOf(
                        "prompt", promptProp,
                        "size", sizeProp,
                        "quality", qualityProp,
                        "save_dir", saveDirProp),
                "required", List.of("prompt"));
    }

    // ------------------------------------------------------------------
    // Small map/string helpers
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
     *
     * @param kv alternating key/value pairs
     * @return mutable map
     */
    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }
}
