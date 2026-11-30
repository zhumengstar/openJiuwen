/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

/**
 * Mask sensitive data in log messages, mirroring the {@code SensitiveDataFilter}
 * in {@code jiuwenswarm/common/utils.py}.
 *
 * <p>Python attaches a {@code logging.Filter} that mutates {@code record.msg}
 * before formatting. The Logback equivalent is a custom {@link MessageConverter}
 * ({@link SanitizingMessageConverter}) registered to override the {@code %msg}
 * pattern token; {@link LoggingSetup} wires it programmatically. Masking never
 * blocks logging: on any failure the original message is preserved.
 *
 * <p>Sensitive values are masked with a SHA-256 fingerprint suffix
 * ({@code ******(fp:xxxxxxxx)}) so the same key produces a stable, correlatable
 * identifier across log lines without revealing the original value.
 *
 * @since 0.2.0
 */
public final class SensitiveDataFilter {
    private SensitiveDataFilter() {
    }

    private static final String MASK = "******";
    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(?i).*(password|passwd|pwd|secret|token|api[_-]?key|authorization|credential|private[_-]?key).*"
    );

    private static final Pattern KV_SENSITIVE_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])"
                    + "(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?token|"
                    + "refresh[_-]?token|authorization|user[_-]?id|userid)"
                    + "(?![A-Za-z0-9])(\\s*[:=]\\s*)([\"']?)([^,\\s\"'\\]}]+)([\"']?)"
    );

    private static final Pattern NAMED_SENSITIVE_KV_PATTERN = Pattern.compile(
            "(?i)([\"']?[A-Za-z0-9_.-]*"
                    + "(?:token|secret|password|passwd|pwd|api[_-]?key|authorization|"
                    + "credential|private[_-]?key|user[_-]?id|userid)"
                    + "[A-Za-z0-9_.-]*[\"']?\\s*[:=]\\s*)([\"'])(.*?)(\\2)"
    );

    private static final Pattern BEARER_PATTERN = Pattern.compile(
            "(?i)\\b(Bearer\\s+)([A-Za-z0-9\\-._~+/]+=*)"
    );

    private static final Pattern DATA_IMAGE_PATTERN = Pattern.compile(
            "data:image/[^;]+;base64,[A-Za-z0-9+/=]+"
    );

    private static final List<Pattern> SENSITIVE_CREDENTIAL_PATTERNS = List.of(
            // JWT (eyJ prefix)
            Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b"),
            // OpenAI key (sk-)
            Pattern.compile("\\bsk-[A-Za-z0-9]{8,}\\b"),
            // GitHub PAT (ghp_)
            Pattern.compile("\\bghp_[A-Za-z0-9]{20,}\\b"),
            // GitLab PAT (glpat-)
            Pattern.compile("\\bglpat-[A-Za-z0-9_-]{20,}\\b")
    );

    private static final List<Pattern> SENSITIVE_PII_PATTERNS = List.of(
            // email
            Pattern.compile("\\b[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[A-Za-z]{2,}\\b"),
            // China mobile
            Pattern.compile("(?<!\\d)(?:\\+?86[-\\s]?)?1[3-9]\\d{9}(?!\\d)"),
            // China ID (18 digits, last may be X)
            Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)")
    );

    /** Matches already-masked values: pure {@code ******} or {@code ******(fp:xxxxxxxx)}. */
    private static final Pattern ALREADY_MASKED_PATTERN = Pattern.compile(
            "^" + Pattern.quote(MASK) + "(\\(fp:[0-9a-f]{8}\\))?$"
    );

    /**
     * Return the SHA-256 fingerprint (first 8 hex chars) of {@code value}.
     *
     * <p>Irreversible: {@code fp:7f3a2c19} cannot be reversed to the original.
     * The same key always produces the same fingerprint, allowing log correlation
     * across requests; key rotation changes the fingerprint naturally.
     */
    static String fingerprint(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    /**
     * Determine whether {@code value} is already a masked product (pure mask or
     * mask with fingerprint), to avoid re-masking and producing a "fingerprint of
     * a fingerprint" that would break cross-log correlation.
     */
    static boolean isAlreadyMasked(Object value) {
        if (value == null) {
            return false;
        }
        String v;
        try {
            v = String.valueOf(value);
        } catch (Exception e) {
            return false;
        }
        return !v.isEmpty() && ALREADY_MASKED_PATTERN.matcher(v).matches();
    }

    /**
     * Mask a value and attach a fingerprint: {@code ******(fp:xxxxxxxx)}.
     *
     * <p>If the value is already masked, it is returned as-is to avoid
     * re-fingerprinting. When the value is empty or fingerprinting fails, a
     * plain mask is returned.
     */
    static String maskedWithFp(Object value) {
        String v;
        try {
            v = value == null ? "" : String.valueOf(value);
        } catch (Exception e) {
            return MASK;
        }
        if (isAlreadyMasked(v)) {
            return v;
        }
        String fp = fingerprint(v);
        if (fp.isEmpty()) {
            return MASK;
        }
        return MASK + "(fp:" + fp + ")";
    }

    /**
     * Sanitize a single message, masking every known sensitive pattern with
     * fingerprints for credentials and plain masks for PII.
     *
     * @param text the raw log message; {@code null}/empty returned as-is
     * @return the masked message
     */
    public static String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return sanitizeLogText(text);
    }

    /** Recursively sanitize a JSON-compatible value before it crosses the wire or is persisted. */
    public static Object sanitizeValue(Object value) {
        return sanitizeValue(value, 0);
    }

    private static Object sanitizeValue(Object value, int depth) {
        if (value == null || depth > 20) {
            return value == null ? null : "[truncated]";
        }
        if (value instanceof String text) {
            return sanitize(text);
        }
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> sanitized = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                if (count++ >= 1000) {
                    sanitized.put("_truncated", true);
                    break;
                }
                String key = String.valueOf(entry.getKey());
                Object item = entry.getValue();
                sanitized.put(key, SENSITIVE_KEY_PATTERN.matcher(key).matches()
                        ? maskedWithFp(item) : sanitizeValue(item, depth + 1));
            }
            return sanitized;
        }
        if (value instanceof Iterable<?> source) {
            List<Object> sanitized = new ArrayList<>();
            int count = 0;
            for (Object item : source) {
                if (count++ >= 1000) {
                    sanitized.add("[truncated]");
                    break;
                }
                sanitized.add(sanitizeValue(item, depth + 1));
            }
            return sanitized;
        }
        if (value.getClass().isArray()) {
            List<Object> sanitized = new ArrayList<>();
            int length = Math.min(java.lang.reflect.Array.getLength(value), 1000);
            for (int i = 0; i < length; i++) {
                sanitized.add(sanitizeValue(java.lang.reflect.Array.get(value, i), depth + 1));
            }
            return sanitized;
        }
        return value instanceof Number || value instanceof Boolean ? value : sanitize(String.valueOf(value));
    }

    /**
     * Core sanitization logic mirroring Python {@code _sanitize_log_text}.
     *
     * <p>Apply patterns in order: data-image base64, KV sensitive pairs, named
     * sensitive KV, Bearer tokens, credential prefixes (with fingerprint), then
     * PII (plain mask, no fingerprint).
     */
    static String sanitizeLogText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String masked = text;

        // Data image base64 → plain mask
        masked = DATA_IMAGE_PATTERN.matcher(masked).replaceAll("data:image/*;base64," + MASK);

        // KV sensitive: group 1=key, group 2=separator, group 3=opening quote, group 4=value, group 5=closing quote
        java.util.regex.Matcher kvMatcher = KV_SENSITIVE_PATTERN.matcher(masked);
        StringBuilder sb = new StringBuilder();
        while (kvMatcher.find()) {
            String replacement = kvMatcher.group(1) + kvMatcher.group(2) + kvMatcher.group(3)
                    + maskedWithFp(kvMatcher.group(4)) + kvMatcher.group(5);
            kvMatcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        kvMatcher.appendTail(sb);
        masked = sb.toString();

        // Named sensitive KV: group 1=key+sep, group 2=opening quote, group 3=value, group 4=closing quote
        java.util.regex.Matcher namedMatcher = NAMED_SENSITIVE_KV_PATTERN.matcher(masked);
        sb = new StringBuilder();
        while (namedMatcher.find()) {
            String replacement = namedMatcher.group(1) + namedMatcher.group(2)
                    + maskedWithFp(namedMatcher.group(3)) + namedMatcher.group(4);
            namedMatcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        namedMatcher.appendTail(sb);
        masked = sb.toString();

        // Bearer tokens: group 1=Bearer prefix, group 2=token value
        java.util.regex.Matcher bearerMatcher = BEARER_PATTERN.matcher(masked);
        sb = new StringBuilder();
        while (bearerMatcher.find()) {
            String replacement = bearerMatcher.group(1) + maskedWithFp(bearerMatcher.group(2));
            bearerMatcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        bearerMatcher.appendTail(sb);
        masked = sb.toString();

        // Credential patterns → mask with fingerprint
        for (Pattern pattern : SENSITIVE_CREDENTIAL_PATTERNS) {
            java.util.regex.Matcher m = pattern.matcher(masked);
            sb = new StringBuilder();
            while (m.find()) {
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(maskedWithFp(m.group(0))));
            }
            m.appendTail(sb);
            masked = sb.toString();
        }

        // PII patterns → plain mask (no fingerprint)
        for (Pattern pattern : SENSITIVE_PII_PATTERNS) {
            masked = pattern.matcher(masked).replaceAll(MASK);
        }

        return masked;
    }

    /**
     * Logback {@code %msg} converter that sanitizes the formatted message before
     * it is emitted. Register via
     * {@code patternLayoutEncoder.setInstanceConverterMap(Map.of("msg", ...))}.
     */
    public static final class SanitizingMessageConverter extends MessageConverter {
        @Override
        public String convert(ILoggingEvent event) {
            return sanitize(event.getFormattedMessage());
        }
    }
}
