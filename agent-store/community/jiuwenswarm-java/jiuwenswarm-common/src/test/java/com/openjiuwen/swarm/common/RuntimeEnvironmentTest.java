/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeEnvironmentTest {
    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void clearDotenvProperty() {
        System.clearProperty(RuntimeEnvironment.DOTENV_PATH_PROPERTY);
    }

    @Test
    void readsQuotedDotenvValuesAndResolvesPlaceholders() throws Exception {
        Path dotenv = temporaryDirectory.resolve("runtime.env");
        Files.writeString(dotenv, """
                # comment
                export JIUWENSWARM_TEST_MODEL='test-model'
                JIUWENSWARM_TEST_BASE="https://example.test/v1"
                JIUWENSWARM_TEST_EMPTY=
                """);
        System.setProperty(RuntimeEnvironment.DOTENV_PATH_PROPERTY, dotenv.toString());

        assertThat(RuntimeEnvironment.get("JIUWENSWARM_TEST_MODEL")).isEqualTo("test-model");
        assertThat(RuntimeEnvironment.resolve("${JIUWENSWARM_TEST_BASE}/chat"))
                .isEqualTo("https://example.test/v1/chat");
        assertThat(RuntimeEnvironment.resolve("${JIUWENSWARM_TEST_MISSING:-fallback}"))
                .isEqualTo("fallback");
    }
}
