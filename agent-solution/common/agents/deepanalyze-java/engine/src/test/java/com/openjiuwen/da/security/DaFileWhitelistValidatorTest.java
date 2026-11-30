/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * DaFileWhitelistValidator 单测：白名单正/反例、空白名单不启用、无文件 part 放行。
 *
 * @since 0.1.1
 */
class DaFileWhitelistValidatorTest {
    private final DaFileWhitelistValidator validator = new DaFileWhitelistValidator(List.of("pdf", "md"));

    @Test
    void validate_whitelistedFileType_passes() {
        // Given
        ServeRequest request = requestWithFile("report.PDF");
        // When / Then
        assertThatCode(() -> validator.validate(request)).doesNotThrowAnyException();
        assertThat(validator.isActive()).isTrue();
    }

    @Test
    void validate_nonWhitelistedFileType_throwsBusinessError() {
        // Given
        ServeRequest request = requestWithFile("evil.exe");
        // When / Then
        assertThatThrownBy(() -> validator.validate(request)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DaFileWhitelistValidator.ERROR_CODE)
                .hasMessageContaining("exe");
    }

    @Test
    void validate_fileWithoutExtension_throwsBusinessError() {
        // Given
        ServeRequest request = requestWithFile("noextension");
        // When / Then
        assertThatThrownBy(() -> validator.validate(request)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DaFileWhitelistValidator.ERROR_CODE);
    }

    @Test
    void validate_textOnlyRequest_passes() {
        // Given
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(Map.of("role", "user", "parts", List.of(Map.of("text", "hello")))));
        // When / Then
        assertThatCode(() -> validator.validate(request)).doesNotThrowAnyException();
    }

    @Test
    void validate_emptyWhitelist_inactiveAndPassesEverything() {
        // Given
        DaFileWhitelistValidator inactive = new DaFileWhitelistValidator(List.of());
        ServeRequest request = requestWithFile("evil.exe");
        // When / Then
        assertThat(inactive.isActive()).isFalse();
        assertThatCode(() -> inactive.validate(request)).doesNotThrowAnyException();
    }

    @Test
    void validate_flatFileNameRawPart_nonWhitelistedThrows() {
        // Given：运行时适配层会将文件名平铺在 filename 字段，kind=raw
        ServeRequest request = requestWithFlatFileName("raw", "payload.exe");
        // When / Then
        assertThatThrownBy(() -> validator.validate(request)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DaFileWhitelistValidator.ERROR_CODE)
                .hasMessageContaining("exe");
    }

    @Test
    void validate_flatFileNameUrlPart_whitelistedPasses() {
        // Given
        ServeRequest request = requestWithFlatFileName("url", "notes.md");
        // When / Then
        assertThatCode(() -> validator.validate(request)).doesNotThrowAnyException();
    }

    @Test
    void validateFileName_directEntry_checksAndInactiveNoop() {
        // When / Then：启用时按扩展名判定
        assertThatThrownBy(() -> validator.validateFileName("evil.exe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DaFileWhitelistValidator.ERROR_CODE);
        assertThatCode(() -> validator.validateFileName("report.pdf")).doesNotThrowAnyException();
        // When / Then：未启用或文件名为空时空操作
        DaFileWhitelistValidator inactive = new DaFileWhitelistValidator(List.of());
        assertThatCode(() -> inactive.validateFileName("evil.exe")).doesNotThrowAnyException();
        assertThatCode(() -> validator.validateFileName(null)).doesNotThrowAnyException();
    }

    private static ServeRequest requestWithFile(String fileName) {
        ServeRequest request = new ServeRequest();
        Map<String, Object> filePart = Map.of("kind", "file", "file", Map.of("name", fileName));
        request.setMessages(List.of(Map.of("role", "user", "parts", List.of(filePart))));
        return request;
    }

    private static ServeRequest requestWithFlatFileName(String kind, String fileName) {
        ServeRequest request = new ServeRequest();
        Map<String, Object> part = Map.of("kind", kind, "filename", fileName, "bytesBase64", "eA==");
        request.setMessages(List.of(Map.of("role", "user", "parts", List.of(part))));
        return request;
    }
}
