/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.common.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TokenMasker 单测（逐字对齐 Python admin_model.py / admin_mcp.py _to_dict 的打码：
 * ("*" * min(len(token), 8)) if token else ""）。
 */
class TokenMaskerTest {
    @Test
    void nullAndEmptyMaskToEmptyString() {
        assertThat(TokenMasker.mask(null)).isEmpty();
        assertThat(TokenMasker.mask("")).isEmpty();
    }

    @Test
    void shortTokenMasksPerCharacter() {
        assertThat(TokenMasker.mask("a")).isEqualTo("*");
        assertThat(TokenMasker.mask("abc")).isEqualTo("***");
        assertThat(TokenMasker.mask("abcdefg")).isEqualTo("*******");
    }

    @Test
    void maskCapsAtEightStars() {
        assertThat(TokenMasker.mask("abcdefgh")).isEqualTo("********");
        assertThat(TokenMasker.mask("abcdefghi")).isEqualTo("********");
        assertThat(TokenMasker.mask("sk-synthetic-fixture-abcdef")).isEqualTo("********");
    }

    @Test
    void whitespaceOnlyTokenIsTruthyLikePython() {
        // Python " " 为 truthy → 照常打码
        assertThat(TokenMasker.mask(" ")).isEqualTo("*");
        assertThat(TokenMasker.mask("   ")).isEqualTo("***");
    }
}
