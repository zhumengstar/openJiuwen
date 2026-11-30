/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

import com.openjiuwen.swarm.plugin.spi.PluginManifest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginManifestLoaderTest {

    @Test
    void parsesWellFormedManifest() {
        String yaml = ""
                + "id: model-jiuwen-openai\n"
                + "name: JiuwenSwarm OpenAI-Compatible Model Provider\n"
                + "version: 1.0.0\n"
                + "api-version: \"1\"\n"
                + "entry: com.example.MyPlugin\n"
                + "provides:\n"
                + "  - model/JiuwenSwarmOpenAI\n";
        PluginManifest m = PluginManifestLoader.load(yaml);
        assertThat(m.id()).isEqualTo("model-jiuwen-openai");
        assertThat(m.entry()).isEqualTo("com.example.MyPlugin");
        assertThat(m.apiVersion()).isEqualTo("1");
        assertThat(m.provides()).containsExactly("model/JiuwenSwarmOpenAI");
    }

    @Test
    void rejectsUnknownApiVersion() {
        String yaml = ""
                + "id: foo\n"
                + "name: foo\n"
                + "api-version: \"2\"\n"
                + "entry: com.example.Foo\n"
                + "provides:\n"
                + "  - foo/bar\n";
        assertThatThrownBy(() -> PluginManifestLoader.load(yaml))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("api-version");
    }

    @Test
    void rejectsMissingEntry() {
        // name present so we don't trip the name-field check first; entry is the missing piece.
        String yaml = ""
                + "id: foo\n"
                + "name: foo\n"
                + "api-version: \"1\"\n"
                + "provides:\n"
                + "  - foo/bar\n";
        assertThatThrownBy(() -> PluginManifestLoader.load(yaml))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("entry");
    }

    @Test
    void rejectsEmptyProvides() {
        String yaml = ""
                + "id: foo\n"
                + "name: foo\n"
                + "api-version: \"1\"\n"
                + "entry: com.example.Foo\n"
                + "provides: []\n";
        assertThatThrownBy(() -> PluginManifestLoader.load(yaml))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("provides");
    }

    @Test
    void rejectsNonStringProvide() {
        String yaml = ""
                + "id: foo\n"
                + "name: foo\n"
                + "api-version: \"1\"\n"
                + "entry: com.example.Foo\n"
                + "provides:\n"
                + "  - 42\n";
        assertThatThrownBy(() -> PluginManifestLoader.load(yaml))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("provides");
    }

    @Test
    void manifestProvidesIsImmutable() {
        PluginManifest m = PluginManifestLoader.load("""
                id: foo
                name: foo
                api-version: "1"
                entry: com.example.Foo
                provides:
                  - model/foo
                """);
        assertThatThrownBy(() -> m.provides().add("model/bar"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}