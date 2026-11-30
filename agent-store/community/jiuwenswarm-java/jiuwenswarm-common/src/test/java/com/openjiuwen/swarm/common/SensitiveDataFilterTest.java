/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Unit tests for {@link SensitiveDataFilter}, mirroring the Python
 * {@code _sanitize_log_text} behavior.
 *
 * <p>Credential values are masked with a SHA-256 fingerprint suffix
 * ({@code ******(fp:xxxxxxxx)}); PII values use a plain mask ({@code ******}).
 *
 * @since 0.2.0
 */
class SensitiveDataFilterTest {

    @Test
    void masksKvPasswordAssignment() {
        String input = "config password=abc123 loaded";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("config password=******(fp:6ca13d52) loaded", out);
    }

    @Test
    void masksKvApiKeyColon() {
        String input = "api_key: sk-abc123";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("api_key: ******(fp:0a2f6ba7)", out);
    }

    @Test
    void masksBearerToken() {
        String input = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig";
        String out = SensitiveDataFilter.sanitize(input);
        // KV pattern masks "Bearer" (value stops at whitespace); the residual JWT
        // is then caught by the JWT credential pattern. Both carry fingerprints.
        assertTrue(out.startsWith("Authorization: ******(fp:"), "got: " + out);
        assertTrue(out.contains(" ******(fp:"), "residual JWT should be masked: " + out);
    }

    @Test
    void masksJwt() {
        String input = "token=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.signature";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("token=******(fp:499c2415)", out);
    }

    @Test
    void masksOpenAiKey() {
        String input = "using key sk-abcdef0123456789abcdef0123456789 for openai";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("using key ******(fp:43920999) for openai", out);
    }

    @Test
    void masksGitHubPat() {
        String input = "deploy token ghp_0123456789abcdef0123456789abcdef";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("deploy token ******(fp:17cf535e)", out);
    }

    @Test
    void masksEmail() {
        String input = "contact me at user@example.com please";
        String out = SensitiveDataFilter.sanitize(input);
        // PII uses plain mask (no fingerprint)
        assertEquals("contact me at ****** please", out);
    }

    @Test
    void masksChinaMobile() {
        String input = "phone: 13800138000 done";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("phone: ****** done", out);
    }

    @Test
    void masksChinaId() {
        String input = "id=110101199001011234 verified";
        String out = SensitiveDataFilter.sanitize(input);
        assertEquals("id=****** verified", out);
    }

    @Test
    void preservesNullAndEmpty() {
        assertEquals(null, SensitiveDataFilter.sanitize(null));
        assertEquals("", SensitiveDataFilter.sanitize(""));
    }

    @Test
    void leavesNonSensitiveTextAlone() {
        String input = "gateway started on port 8080";
        assertEquals(input, SensitiveDataFilter.sanitize(input));
    }

    @Test
    void fingerprintIsStableAndShort() {
        String fp1 = SensitiveDataFilter.fingerprint("secret-value");
        String fp2 = SensitiveDataFilter.fingerprint("secret-value");
        assertEquals(8, fp1.length(), "fingerprint should be 8 hex chars");
        assertEquals(fp1, fp2, "same input → same fingerprint");
    }

    @Test
    void isAlreadyMaskedDetectsMaskedValues() {
        assertTrue(SensitiveDataFilter.isAlreadyMasked("******"));
        assertTrue(SensitiveDataFilter.isAlreadyMasked("******(fp:abcd1234)"));
        assertTrue(!SensitiveDataFilter.isAlreadyMasked("not-masked"));
        assertTrue(!SensitiveDataFilter.isAlreadyMasked(""));
        assertTrue(!SensitiveDataFilter.isAlreadyMasked(null));
    }

    @Test
    void maskedWithFpDoesNotReFingerprint() {
        String masked = SensitiveDataFilter.maskedWithFp("my-secret-key");
        assertTrue(masked.startsWith("******(fp:"), "got: " + masked);
        // Passing an already-masked value should return it as-is
        String remasked = SensitiveDataFilter.maskedWithFp(masked);
        assertEquals(masked, remasked, "already-masked value should not be re-fingerprinted");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recursivelySanitizesToolArgumentsAndResults() {
        Map<String, Object> sanitized = (Map<String, Object>) SensitiveDataFilter.sanitizeValue(Map.of(
                "api_key", "sk-abcdef0123456789",
                "nested", List.of(Map.of("message", "contact user@example.com"))));

        assertTrue(String.valueOf(sanitized.get("api_key")).startsWith("******(fp:"));
        Map<String, Object> nested = (Map<String, Object>) ((List<?>) sanitized.get("nested")).get(0);
        assertEquals("contact ******", nested.get("message"));
    }
}
