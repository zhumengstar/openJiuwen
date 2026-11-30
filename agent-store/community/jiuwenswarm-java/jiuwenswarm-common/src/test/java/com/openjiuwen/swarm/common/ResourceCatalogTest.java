/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResourceCatalogTest {
    @Test
    void constructor_whenResourcesOnClasspath_enumeratesPackagedTree() {
        ResourceCatalog catalog = new ResourceCatalog();

        assertThat(catalog.entries()).hasSize(18);
        assertThat(catalog.contains("config.yaml")).isTrue();
        assertThat(catalog.contains("builtin_rules.yaml")).isTrue();
        assertThat(catalog.entries())
                .noneMatch(entry -> entry.path().startsWith("agent/workspace/skills/"));
    }

    @Test
    void entriesUnder_whenDirectoryPrefixProvided_returnsDescendants() {
        ResourceCatalog catalog = new ResourceCatalog();

        assertThat(catalog.entriesUnder("agent/workspace"))
                .isNotEmpty()
                .allMatch(entry -> entry.path().startsWith("agent/workspace/"));
    }

    @Test
    void open_whenResourceIsPackaged_returnsClasspathContent() throws IOException {
        ResourceCatalog catalog = new ResourceCatalog();

        try (InputStream input = catalog.open("config.yaml")) {
            assertThat(input.readAllBytes()).isNotEmpty();
        }
    }

    @Test
    void entry_whenResourceIsNotPackaged_rejectsIt() {
        ResourceCatalog catalog = new ResourceCatalog();

        assertThatThrownBy(() -> catalog.entry("missing.txt"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not part of the packaged resources");
    }

    @Test
    void constructor_whenResourcesAreAbsent_rejectsIt() {
        assertThatThrownBy(() -> new ResourceCatalog(new ClassLoader(null) {
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jiuwenswarm-resources artifact is missing");
    }

    @Test
    void constructor_whenResourcesArePackagedInAJar_enumeratesJarEntriesSkippingBuildMetadata(@TempDir
            Path temporaryDirectory) throws IOException {
        Path jar = temporaryDirectory.resolve("resources.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            // JarOutputStream also writes META-INF/MANIFEST.MF automatically.
            putEntry(output, "config.yaml", "preferred_language: zh\n");
            putEntry(output, "agent/workspace/AGENT.md", "agent\n");
            putEntry(output, "META-INF/jiuwenswarm/executables.yaml", "executables: []\n");
            putEntry(output, "agent/workspace/skills/legacy/SKILL.md", "removed skill\n");
        }

        URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);
        // Keep jar:// streams from caching the JarFile, so Windows can delete the fixture.
        java.net.URLConnection.setDefaultUseCaches("jar", false);
        try (loader) {
            ResourceCatalog catalog = new ResourceCatalog(loader);

            assertThat(catalog.contains("config.yaml")).isTrue();
            assertThat(catalog.contains("agent/workspace/AGENT.md")).isTrue();
            assertThat(catalog.contains("META-INF/jiuwenswarm/executables.yaml")).isTrue();
            assertThat(catalog.contains("META-INF/MANIFEST.MF")).isFalse();
            assertThat(catalog.entriesUnder("agent/workspace")).hasSize(2);
            try (InputStream input = catalog.open("config.yaml")) {
                assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("preferred_language: zh\n");
            }
        }
    }

    @Test
    void forMap_servesDeclaredContentOnly() throws IOException {
        ResourceCatalog catalog = ResourceCatalog.forMap(Map.of(
                "config.yaml", "preferred_language: zh\n".getBytes(StandardCharsets.UTF_8),
                "notes/a.md", "note\n".getBytes(StandardCharsets.UTF_8)));

        assertThat(catalog.contains("config.yaml")).isTrue();
        assertThat(catalog.entries()).hasSize(2);
        try (InputStream input = catalog.open("notes/a.md")) {
            assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("note\n");
        }
        assertThatThrownBy(() -> catalog.open("missing.txt"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalize_whenPathIsUnsafe_rejectsIt() {
        Stream.of("", "/absolute", "../escape", "a/../escape", "a//b", "a/./b", "a/")
                .forEach(path -> assertThatThrownBy(() -> ResourceCatalog.normalize(path))
                        .isInstanceOf(IllegalArgumentException.class));
    }

    private static void putEntry(JarOutputStream output, String name, String content) throws IOException {
        output.putNextEntry(new JarEntry(name));
        output.write(content.getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }
}
