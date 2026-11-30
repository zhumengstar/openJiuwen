package com.openjiuwen.swarm.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import com.openjiuwen.swarm.common.ResourceCatalog;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the resource catalog against the nested-library layout produced by
 * the Spring Boot repackage goal, i.e. the packaged-JAR startup mode.
 */
@Tag("integration")
class BootResourceJarIT {
    @TempDir
    Path temporaryDirectory;

    @Test
    void bootServerJarContainsResourceJarThatTheCatalogCanEnumerate() throws Exception {
        Path serverJar = Path.of("..", "jiuwenswarm-server", "target",
                "jiuwenswarm-server-0.2.5-SNAPSHOT-exec.jar").toAbsolutePath().normalize();
        assertThat(serverJar).isRegularFile();

        Path resourceJar = temporaryDirectory.resolve("jiuwenswarm-resources.jar");
        try (JarFile bootJar = new JarFile(serverJar.toFile())) {
            JarEntry nested = bootJar.stream()
                    .filter(entry -> entry.getName().startsWith("BOOT-INF/lib/jiuwenswarm-resources-"))
                    .filter(entry -> entry.getName().endsWith(".jar"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("resource JAR is absent from BOOT-INF/lib"));
            try (InputStream input = bootJar.getInputStream(nested)) {
                Files.copy(input, resourceJar);
            }
        }

        // Keep jar:// streams from caching the JarFile, so Windows can delete the fixture.
        java.net.URLConnection.setDefaultUseCaches("jar", false);
        URLClassLoader loader = new URLClassLoader(new URL[] {resourceJar.toUri().toURL()}, null);
        try (loader) {
            ResourceCatalog catalog = new ResourceCatalog(loader);

            List<String> paths = catalog.entries().stream().map(ResourceCatalog.Entry::path).toList();
            assertThat(paths).isSorted();
            assertThat(catalog.contains("config.yaml")).isTrue();
            assertThat(catalog.contains("builtin_rules.yaml")).isTrue();
            assertThat(paths).noneMatch(path -> path.startsWith("agent/workspace/skills/"));
            assertThat(paths).noneMatch(path -> path.startsWith("META-INF/MANIFEST"));
            try (InputStream input = catalog.open("config.yaml")) {
                assertThat(input.readAllBytes()).isNotEmpty();
            }
        }
    }
}
