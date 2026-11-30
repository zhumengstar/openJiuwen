package com.openjiuwen.swarm.common;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.Set;

/**
 * Shared validation helpers for model configuration values.
 *
 * <p>Mirrors {@code jiuwenswarm/common/model_config_validation.py}.
 */
public final class ModelConfigValidation {

    public static final Set<String> PLACEHOLDER_API_BASES = Set.of(
            "https://example.com/compatible-mode/v1"
    );

    public static final Set<String> EXAMPLE_DOMAINS = Set.of(
            "example.com", "example.org", "example.net"
    );

    public static final Set<String> PLACEHOLDER_MODEL_NAMES = Set.of("your-model-name");
    public static final Set<String> PLACEHOLDER_API_KEYS = Set.of("sk-xxxxxxxxx");

    private ModelConfigValidation() {
    }

    /**
     * Return {@code true} when {@code apiBase} is a documentation placeholder URL.
     *
     * @param apiBase the api base URL to check
     * @return {@code true} when the URL matches a known placeholder
     */
    public static boolean isPlaceholderApiBase(String apiBase) {
        String value = apiBase == null ? "" : apiBase.strip();
        if (value.isEmpty()) {
            return false;
        }
        if (PLACEHOLDER_API_BASES.contains(value)) {
            return true;
        }
        String host;
        try {
            host = URI.create(value).getHost();
            if (host == null) {
                host = "";
            }
        } catch (Exception e) {
            return false;
        }
        if (host.isEmpty()) {
            return false;
        }
        for (String domain : EXAMPLE_DOMAINS) {
            if (host.equals(domain) || host.endsWith("." + domain)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Return {@code true} when {@code mcc} still carries first-run placeholder credentials.
     *
     * <p>Only recognizes explicit placeholder values (template URL / placeholder
     * model_name / placeholder api_key) — does not flag legitimate no-auth local
     * deployments (real api_base, empty key).
     *
     * @param mcc the model client config map (may be {@code null})
     * @return {@code true} when any field carries a placeholder value
     */
    public static boolean isPlaceholderModelEntry(Map<String, ?> mcc) {
        if (mcc == null) {
            return false;
        }
        String apiBase = stringOrEmpty(mcc.get("api_base"));
        if (isPlaceholderApiBase(apiBase)) {
            return true;
        }
        String modelName = stringOrEmpty(mcc.get("model_name"));
        if (PLACEHOLDER_MODEL_NAMES.contains(modelName)) {
            return true;
        }
        String apiKey = stringOrEmpty(mcc.get("api_key"));
        return PLACEHOLDER_API_KEYS.contains(apiKey);
    }

    /**
     * Normalize an openjiuwen {@code ModelClientConfig} (or a plain map) for the checks above.
     *
     * @param mcc a map-like object with {@code api_base}, {@code api_key}, {@code model_name}
     * @return a normalized three-field map
     */
    @SuppressWarnings("unchecked")
    public static Map<String, String> modelClientConfigView(Object mcc) {
        if (mcc instanceof Map<?, ?> map) {
            return Map.of(
                    "api_base", stringOrEmpty(map.get("api_base")),
                    "api_key", stringOrEmpty(map.get("api_key")),
                    "model_name", stringOrEmpty(map.get("model_name"))
            );
        }
        String apiBase = getAttribute(mcc, "api_base");
        String apiKey = getAttribute(mcc, "api_key");
        String modelName = getAttribute(mcc, "model_name");
        return Map.of("api_base", apiBase, "api_key", apiKey, "model_name", modelName);
    }

    private static String stringOrEmpty(Object value) {
        if (value == null) {
            return "";
        }
        String s = String.valueOf(value).strip();
        return s;
    }

    private static String getAttribute(Object obj, String field) {
        if (obj == null) {
            return "";
        }
        try {
            Object val = obj.getClass().getField(field).get(obj);
            return val == null ? "" : String.valueOf(val);
        } catch (Exception e) {
            try {
                Object val = obj.getClass().getMethod("get" + Character.toUpperCase(field.charAt(0)) + field.substring(1)).invoke(obj);
                return val == null ? "" : String.valueOf(val);
            } catch (Exception ex) {
                return "";
            }
        }
    }
}
