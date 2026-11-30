/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.parity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * golden 比对器自测——记录态首跑立 golden、比对态漂移即红、重录开关生效。
 */
class GoldenParityTest {
    private static final String BODY_1 = """
            {"model":"m","stream":false,"tools":[{"type":"function","function":{"name":"kb_search"}}],
            "messages":[{"role":"user","content":"q"}]}""";

    private static final String BODY_2 = """
            {"model":"m","stream":false,
            "messages":[{"role":"user","content":"q"},{"role":"assistant","content":null},
            {"role":"tool","content":"result"}]}""";

    @TempDir
    Path tempDir;

    @Test
    void firstRunRecordsThenSecondPasses() throws IOException {
        String digest = GoldenParity.structuralDigest(List.of("/v1/chat/completions"),
                List.of(BODY_1, BODY_2));
        GoldenParity.assertMatches(tempDir, "scenario-x", digest);
        assertThat(Files.exists(tempDir.resolve("scenario-x.json"))).isTrue();
        GoldenParity.assertMatches(tempDir, "scenario-x", digest);
    }

    @Test
    void driftTurnsRed() throws IOException {
        GoldenParity.assertMatches(tempDir, "scenario-y",
                GoldenParity.structuralDigest(List.of("/p"), List.of(BODY_1)));
        String drifted = GoldenParity.structuralDigest(List.of("/p"), List.of(BODY_1, BODY_2));
        assertThatThrownBy(() -> GoldenParity.assertMatches(tempDir, "scenario-y", drifted))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("golden");
    }
}
