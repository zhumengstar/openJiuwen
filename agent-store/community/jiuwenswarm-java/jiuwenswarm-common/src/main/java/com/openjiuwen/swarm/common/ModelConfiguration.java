/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common;

import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.swarm.common.security.CryptoProvider;
import com.openjiuwen.swarm.common.security.CryptoProviders;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Shared model configuration used by Gateway and AgentServer. */
public final class ModelConfiguration {
    /** Value exposed to the browser instead of a configured API key. */
    public static final String MASKED_SECRET = "********";

    private static final int MAX_MODELS = 32;
    private static final int MAX_TEXT_LENGTH = 4096;

    private ModelConfiguration() {
    }

    /** One resolved model profile. Secrets are retained only inside the Java process. */
    public record ModelProfile(String modelName, String apiBase, String apiKey, String provider,
            double temperature, double topP, Duration timeout, boolean verifySsl, String alias,
            String reasoningLevel, boolean defaultModel, int originIndex) {

        /** @return true when the profile has every field required by the current runtime */
        public boolean configured() {
            return !modelName.isBlank() && !apiBase.isBlank() && !apiKey.isBlank() && !provider.isBlank();
        }

        /** Return a frontend-compatible representation without exposing the API key. */
        public Map<String, Object> toPublicMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("model_name", modelName);
            result.put("api_base", apiBase);
            result.put("api_key", apiKey.isBlank() ? "" : MASKED_SECRET);
            result.put("api_key_configured", !apiKey.isBlank());
            result.put("model_provider", provider);
            result.put("timeout", timeout.toSeconds());
            result.put("temperature", temperature);
            result.put("reasoning_level", reasoningLevel);
            result.put("is_default", defaultModel);
            if (!alias.isBlank()) {
                result.put("alias", alias);
            }
            result.put("origin_index", originIndex);
            result.put("context_window_tokens", ModelConfiguration.contextWindowTokens(modelName));
            return result;
        }
    }

    /** Load all meaningful model profiles from config, environment variables, or dotenv. */
    public static List<ModelProfile> profiles() {
        return resolveProfiles(Config.getConfigRaw(), RuntimeEnvironment::get);
    }

    /** Select the first configured default profile, then the first configured profile. */
    public static Optional<ModelProfile> active() {
        List<ModelProfile> profiles = profiles();
        return profiles.stream().filter(ModelProfile::configured).filter(ModelProfile::defaultModel).findFirst()
                .or(() -> profiles.stream().filter(ModelProfile::configured).findFirst());
    }

    /**
     * Resolve a configured model by canonical name or alias.
     *
     * <p>Duplicate canonical names follow the Python 0.2.5 convention: the
     * entry marked as the group default wins, followed by the first configured
     * entry. A blank selector resolves the global active model.
     */
    public static Optional<ModelProfile> resolve(String selector) {
        String normalized = text(selector);
        if (normalized.isEmpty()) {
            return active();
        }
        List<ModelProfile> matches = profiles().stream()
                .filter(ModelProfile::configured)
                .filter(profile -> normalized.equals(profile.modelName()) || normalized.equals(profile.alias()))
                .toList();
        return matches.stream().filter(ModelProfile::defaultModel).findFirst().or(() -> matches.stream().findFirst());
    }

    /**
     * Return a non-reversible behavior revision for one resolved profile.
     *
     * <p>The API key participates so credential rotation cannot reuse an old
     * runtime, but only the SHA-256 digest leaves this method.
     */
    public static String revision(ModelProfile profile) {
        if (profile == null) {
            return "unconfigured";
        }
        String material = String.join("\u001f", profile.modelName(), profile.apiBase(), profile.apiKey(),
                profile.provider(), Double.toString(profile.temperature()), Double.toString(profile.topP()),
                Long.toString(profile.timeout().toMillis()), Boolean.toString(profile.verifySsl()),
                profile.reasoningLevel());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    /** @return whether an active model can be created */
    public static boolean isConfigured() {
        return active().isPresent();
    }

    /** Resolve the context-window size from explicit configuration and the core model table. */
    public static int contextWindowTokens(String modelName) {
        Integer configured = configuredContextWindowTokens();
        return configured != null ? configured
                : ContextUtils.MODEL_DEFAULT_CONTEXT_WINDOW_TOKENS.getOrDefault(modelName == null ? "" : modelName, 0);
    }

    /** Build a validation profile, resolving a masked key against the persisted profile. */
    public static ModelProfile validationProfile(Map<?, ?> request) {
        String modelName = text(first(request, "model", "model_name"));
        String apiBase = text(request.get("api_base"));
        String provider = text(request.get("model_provider"));
        String apiKey = text(request.get("api_key"));
        Optional<ModelProfile> existing = profiles().stream()
                .filter(profile -> modelName.equals(profile.modelName()))
                .filter(profile -> apiBase.isBlank() || apiBase.equals(profile.apiBase()))
                .filter(profile -> provider.isBlank() || provider.equalsIgnoreCase(profile.provider()))
                .findFirst();
        if (apiKey.isBlank() || MASKED_SECRET.equals(apiKey)) {
            apiKey = existing.map(ModelProfile::apiKey).orElse("");
        }
        ModelProfile fallback = existing.orElse(null);
        ModelProfile profile = new ModelProfile(
                require(modelName, "model"),
                require(apiBase, "api_base"),
                require(apiKey, "api_key"),
                require(provider, "model_provider"),
                number(request.get("temperature"), fallback == null ? 0.95D : fallback.temperature()),
                number(request.get("top_p"), fallback == null ? 0.1D : fallback.topP()),
                Duration.ofSeconds(positiveLong(request.get("timeout"),
                        fallback == null ? 25L : fallback.timeout().toSeconds())),
                bool(request.get("verify_ssl"), fallback == null || fallback.verifySsl()),
                text(request.get("alias")), text(request.get("reasoning_level")), true,
                fallback == null ? -1 : fallback.originIndex());
        validateProfile(profile);
        return profile;
    }

    /** Validate and atomically replace {@code models.defaults}. */
    public static int replaceAll(Object modelsValue) {
        if (!(modelsValue instanceof List<?> input)) {
            throw new IllegalArgumentException("models must be an array");
        }
        if (input.isEmpty()) {
            throw new IllegalArgumentException("at least one model is required");
        }
        if (input.size() > MAX_MODELS) {
            throw new IllegalArgumentException("too many models; maximum is " + MAX_MODELS);
        }

        List<Map<String, Object>> rawEntries = rawDefaultEntries(Config.getConfigRaw());
        List<ModelProfile> existingProfiles = profiles();
        List<Map<String, Object>> output = new ArrayList<>();
        boolean hasDefault = false;
        for (int index = 0; index < input.size(); index++) {
            if (!(input.get(index) instanceof Map<?, ?> incoming)) {
                throw new IllegalArgumentException("models[" + index + "] must be an object");
            }
            int originIndex = integer(incoming.get("origin_index"), -1);
            Map<String, Object> entry = originIndex >= 0 && originIndex < rawEntries.size()
                    ? deepCopyMap(rawEntries.get(originIndex)) : new LinkedHashMap<>();
            ModelProfile existing = existingProfiles.stream()
                    .filter(profile -> profile.originIndex() == originIndex).findFirst()
                    .orElseGet(() -> findMatching(existingProfiles, incoming).orElse(null));

            Map<String, Object> client = mutableMap(entry.get("model_client_config"));
            Map<String, Object> request = mutableMap(entry.get("model_config_obj"));
            String modelName = require(text(incoming.get("model_name")), "model_name");
            String apiBase = require(text(incoming.get("api_base")), "api_base");
            String provider = require(text(incoming.get("model_provider")), "model_provider");
            String suppliedKey = text(incoming.get("api_key"));
            boolean preserveKey = suppliedKey.isBlank() || MASKED_SECRET.equals(suppliedKey);
            String effectiveKey = preserveKey && existing != null ? existing.apiKey() : suppliedKey;
            require(effectiveKey, "api_key");

            client.put("model_name", modelName);
            client.put("api_base", apiBase);
            client.put("client_provider", provider);
            if (!preserveKey || !client.containsKey("api_key")) {
                client.put("api_key", encryptIfAvailable(effectiveKey));
            }
            if (incoming.containsKey("timeout")) {
                client.put("timeout", positiveLong(incoming.get("timeout"), 360L));
            }
            if (incoming.containsKey("verify_ssl")) {
                client.put("verify_ssl", bool(incoming.get("verify_ssl"), true));
            }
            if (incoming.containsKey("temperature")) {
                request.put("temperature", number(incoming.get("temperature"), 0.95D));
            }
            if (incoming.containsKey("reasoning_level")) {
                putOrRemove(request, "reasoning_level", text(incoming.get("reasoning_level")));
            }

            boolean defaultModel = bool(incoming.get("is_default"), index == 0);
            hasDefault |= defaultModel;
            entry.put("model_client_config", client);
            entry.put("model_config_obj", request);
            entry.put("is_default", defaultModel);
            putOrRemove(entry, "alias", text(incoming.get("alias")));
            validateProfile(toProfile(entry, index, RuntimeEnvironment::get));
            output.add(entry);
        }
        if (!hasDefault) {
            output.get(0).put("is_default", true);
        }
        Config.updateDefaultModelsInConfig(output);
        restrictConfigPermissions();
        return output.size();
    }

    static List<ModelProfile> resolveProfiles(Map<String, Object> config, Function<String, String> environment) {
        List<Map<String, Object>> entries = rawDefaultEntries(config);
        List<ModelProfile> profiles = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            ModelProfile profile = toProfile(entries.get(i), i, environment);
            if (meaningful(profile)) {
                profiles.add(profile);
            }
        }
        if (profiles.isEmpty()) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("model_client_config", Map.of(
                    "api_base", firstEnvironment(environment, "LLM_API_BASE", "API_BASE"),
                    "api_key", firstEnvironment(environment, "LLM_API_KEY", "API_KEY"),
                    "model_name", firstEnvironment(environment, "LLM_MODEL_NAME", "MODEL_NAME"),
                    "client_provider", firstEnvironment(environment, "LLM_PROVIDER", "MODEL_PROVIDER")));
            fallback.put("model_config_obj", Map.of("temperature", 0.95D));
            fallback.put("is_default", true);
            ModelProfile profile = toProfile(fallback, 0, environment);
            if (meaningful(profile)) {
                profiles.add(profile);
            }
        }
        return List.copyOf(profiles);
    }

    private static ModelProfile toProfile(Map<String, Object> entry, int index,
            Function<String, String> environment) {
        Map<String, Object> client = mutableMap(entry.get("model_client_config"));
        Map<String, Object> request = mutableMap(entry.get("model_config_obj"));
        String apiBase = resolved(client.get("api_base"), environment);
        String apiKey = decryptIfAvailable(resolved(client.get("api_key"), environment));
        String modelName = resolved(client.get("model_name"), environment);
        String provider = resolved(client.get("client_provider"), environment);
        if (apiBase.isBlank() || ModelConfigValidation.isPlaceholderApiBase(apiBase)) {
            apiBase = firstEnvironment(environment, ModelConfiguration::isUsableApiBase,
                    "LLM_API_BASE", "API_BASE");
        }
        if (apiKey.isBlank() || ModelConfigValidation.PLACEHOLDER_API_KEYS.contains(apiKey)) {
            apiKey = firstEnvironment(environment, ModelConfiguration::isUsableApiKey,
                    "LLM_API_KEY", "API_KEY");
        }
        if (modelName.isBlank() || ModelConfigValidation.PLACEHOLDER_MODEL_NAMES.contains(modelName)) {
            modelName = firstEnvironment(environment, ModelConfiguration::isUsableModelName,
                    "LLM_MODEL_NAME", "MODEL_NAME");
        }
        if (provider.isBlank()) {
            provider = firstEnvironment(environment, "LLM_PROVIDER", "MODEL_PROVIDER");
        }
        if (provider.isBlank() && (!modelName.isBlank() || !apiKey.isBlank() || !apiBase.isBlank())) {
            provider = "OpenAI";
        }
        return new ModelProfile(modelName, apiBase, apiKey, provider,
                number(request.get("temperature"), 0.95D), number(request.get("top_p"), 0.1D),
                Duration.ofSeconds(positiveLong(client.get("timeout"), 360L)),
                bool(client.get("verify_ssl"), true), resolved(entry.get("alias"), environment),
                resolved(request.get("reasoning_level"), environment),
                bool(entry.get("is_default"), index == 0), index);
    }

    private static void validateProfile(ModelProfile profile) {
        require(profile.modelName(), "model_name");
        require(profile.apiKey(), "api_key");
        require(profile.provider(), "model_provider");
        String apiBase = require(profile.apiBase(), "api_base");
        if (apiBase.length() > MAX_TEXT_LENGTH || profile.apiKey().length() > MAX_TEXT_LENGTH
                || profile.modelName().length() > 512 || profile.provider().length() > 128
                || profile.alias().length() > 256) {
            throw new IllegalArgumentException("model configuration value is too long");
        }
        try {
            URI uri = new URI(apiBase);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IllegalArgumentException("api_base must be an HTTP(S) URL without user info");
            }
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("api_base must be a valid HTTP(S) URL", error);
        }
        if (!Double.isFinite(profile.temperature()) || profile.temperature() < 0 || profile.temperature() > 2) {
            throw new IllegalArgumentException("temperature must be between 0 and 2");
        }
        if (!Double.isFinite(profile.topP()) || profile.topP() < 0 || profile.topP() > 1) {
            throw new IllegalArgumentException("top_p must be between 0 and 1");
        }
        if (profile.timeout().isZero() || profile.timeout().isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
    }

    private static List<Map<String, Object>> rawDefaultEntries(Map<String, Object> config) {
        Map<String, Object> models = mutableMap(config == null ? null : config.get("models"));
        Object defaults = models.get("defaults");
        List<Map<String, Object>> result = new ArrayList<>();
        if (defaults instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    result.add(mutableMap(map));
                }
            }
        } else if (models.get("default") instanceof Map<?, ?> single) {
            result.add(mutableMap(single));
        }
        return result;
    }

    private static Integer configuredContextWindowTokens() {
        Object reactValue = Config.getConfig().get("react");
        if (!(reactValue instanceof Map<?, ?> react)) {
            return null;
        }
        Object engineValue = react.get("context_engine_config");
        if (!(engineValue instanceof Map<?, ?> engine)) {
            return null;
        }
        Object configured = engine.get("context_window_tokens");
        if (configured instanceof Number number && number.intValue() > 0) {
            return number.intValue();
        }
        try {
            int parsed = Integer.parseInt(text(configured));
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Optional<ModelProfile> findMatching(List<ModelProfile> profiles, Map<?, ?> incoming) {
        String modelName = text(incoming.get("model_name"));
        String apiBase = text(incoming.get("api_base"));
        String provider = text(incoming.get("model_provider"));
        return profiles.stream().filter(profile -> profile.modelName().equals(modelName))
                .filter(profile -> profile.apiBase().equals(apiBase))
                .filter(profile -> profile.provider().equalsIgnoreCase(provider)).findFirst();
    }

    private static boolean meaningful(ModelProfile profile) {
        // A default provider alone is not a model. Returning that empty card makes
        // the first WebUI import resubmit an invalid model alongside the new one.
        return !profile.modelName().isBlank() || !profile.apiBase().isBlank()
                || !profile.apiKey().isBlank();
    }

    private static String firstEnvironment(Function<String, String> environment, String... names) {
        return firstEnvironment(environment, value -> true, names);
    }

    private static String firstEnvironment(Function<String, String> environment,
            java.util.function.Predicate<String> usable, String... names) {
        for (String name : names) {
            String value = environment.apply(name);
            if (value != null && !value.isBlank() && usable.test(value.strip())) {
                return value.strip();
            }
        }
        return "";
    }

    private static boolean isUsableApiBase(String value) {
        return !ModelConfigValidation.isPlaceholderApiBase(value);
    }

    private static boolean isUsableApiKey(String value) {
        return !ModelConfigValidation.PLACEHOLDER_API_KEYS.contains(value);
    }

    private static boolean isUsableModelName(String value) {
        return !ModelConfigValidation.PLACEHOLDER_MODEL_NAMES.contains(value);
    }

    private static String resolved(Object value, Function<String, String> environment) {
        return RuntimeEnvironment.resolve(text(value), environment).strip();
    }

    private static String decryptIfAvailable(String value) {
        if (value.isBlank()) {
            return value;
        }
        CryptoProvider provider = CryptoProviders.getCryptoProvider();
        if (provider == null || value.startsWith("${")) {
            return value;
        }
        try {
            return provider.decrypt(value);
        } catch (RuntimeException ignored) {
            return value;
        }
    }

    private static String encryptIfAvailable(String value) {
        CryptoProvider provider = CryptoProviders.getCryptoProvider();
        return provider == null ? value : provider.encrypt(value);
    }

    private static void restrictConfigPermissions() {
        try {
            Files.setPosixFilePermissions(Paths.getConfigFile(),
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            // POSIX permissions are unavailable on some later target platforms.
        }
    }

    private static Object first(Map<?, ?> map, String first, String second) {
        Object value = map.get(first);
        return value == null ? map.get(second) : value;
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.strip();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long positiveLong(Object value, long fallback) {
        long parsed;
        if (value instanceof Number number) {
            parsed = number.longValue();
        } else {
            try {
                parsed = Long.parseLong(text(value));
            } catch (NumberFormatException ignored) {
                parsed = fallback;
            }
        }
        return parsed > 0 ? parsed : fallback;
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(text(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean bool(Object value, boolean fallback) {
        if (value instanceof Boolean result) {
            return result;
        }
        String text = text(value);
        if ("true".equalsIgnoreCase(text) || "1".equals(text) || "yes".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text) || "0".equals(text) || "no".equalsIgnoreCase(text)) {
            return false;
        }
        return fallback;
    }

    private static void putOrRemove(Map<String, Object> map, String key, String value) {
        if (value.isBlank()) {
            map.remove(key);
        } else {
            map.put(key, value);
        }
    }

    private static Map<String, Object> mutableMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), deepCopy(item)));
        }
        return result;
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> value) {
        return mutableMap(value);
    }

    private static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> map) {
            return mutableMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            list.forEach(item -> result.add(deepCopy(item)));
            return result;
        }
        return value;
    }
}
