package com.openjiuwen.swarm.common.extensions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import example.plugin.TestPluginProvider;
import java.io.InputStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class ExternalExtensionLoaderTest {
    @TempDir Path temporary;

    @Test
    void loadsRealJarValidatesConfigAndReleasesClassLoader() throws Exception {
        Path search = Files.createDirectories(temporary.resolve("extensions"));
        Path plugin = plugin(search, "test-plugin", "1.2.3", "", "");
        Map<String, Object> root = Map.of("extensions", Map.of(
                "extension_dirs", search.toString(),
                "config", Map.of("test-plugin", Map.of("enabled", true))));
        var registry = new DefaultExtensionRegistry(new ExtensionConfig(root, LoggerFactory.getLogger(getClass())));
        var manager = new DefaultExtensionManager(registry, getClass().getClassLoader(), java.util.List.of());

        manager.loadAllExtensions().join();

        assertThat(manager.getLoadReport().byStatus(ExtensionLoadStatus.LOADED))
                .extracting(ExtensionLoadResult::extensionId).containsExactly("test-plugin");
        assertThat(registry.getExtensions()).hasSize(1);
        ClassLoader loader = registry.getExtensions().getFirst().getClass().getClassLoader();
        assertThat(loader).isNotSameAs(getClass().getClassLoader());
        manager.shutdownAllExtensions().join();
        assertThat(registry.getExtensions()).isEmpty();
        assertThat(plugin.resolve("lib/test-plugin.jar")).exists();
    }

    @Test
    void isolatesInvalidConfigAndUnsupportedVersion() throws Exception {
        Path search = Files.createDirectories(temporary.resolve("invalid"));
        plugin(search, "test-plugin", "1.2.3", "9.0.0", "");
        var registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of("extensions", Map.of("extension_dirs", search.toString())),
                LoggerFactory.getLogger(getClass())));
        var manager = new DefaultExtensionManager(registry, getClass().getClassLoader(), java.util.List.of());

        manager.loadAllExtensions().join();

        assertThat(manager.getLoadReport().hasFailures()).isTrue();
        assertThat(registry.getExtensions()).isEmpty();
    }

    @Test
    void rejectsJarSymlinkEscape() throws Exception {
        Path search = Files.createDirectories(temporary.resolve("escape"));
        Path plugin = Files.createDirectories(search.resolve("test-plugin"));
        Path lib = Files.createDirectories(plugin.resolve("lib"));
        Files.writeString(plugin.resolve("extension.yaml"), manifest("test-plugin", "1.2.3", "", ""));
        Path outside = temporary.resolve("outside.jar");
        writeJar(outside);
        try {
            Files.createSymbolicLink(lib.resolve("escaped.jar"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }

        ExtensionLoader loader = new ExtensionLoader(getClass().getClassLoader(), "0.2.5");
        assertThatThrownBy(() -> loader.open(plugin)).isInstanceOf(SecurityException.class);
    }

    @Test
    void enforcesVersionGrammarAndConfigSchema() {
        assertThat(ExtensionLoader.isVersionSatisfied("1.2.3", "1.2.3")).isTrue();
        assertThat(ExtensionLoader.isVersionSatisfied("1.3.0", ">=1.2.3")).isTrue();
        assertThatThrownBy(() -> ExtensionLoader.isVersionSatisfied("1.3.0", "^1.2"))
                .isInstanceOf(IllegalArgumentException.class);
        ExtensionMetadata metadata = new ExtensionMetadata("p", "p", "1", "", "", "",
                Map.of(), Map.of("type", "object", "required", java.util.List.of("enabled"),
                        "properties", Map.of("enabled", Map.of("type", "boolean"))));
        assertThatThrownBy(() -> ExtensionLoader.validateConfig(metadata, Map.of("enabled", "yes")))
                .hasMessageContaining("must be boolean");
    }

    private Path plugin(Path search, String id, String version, String minimum, String dependencies) throws Exception {
        Path root = Files.createDirectories(search.resolve(id));
        Files.createDirectories(root.resolve("lib"));
        Files.writeString(root.resolve("extension.yaml"), manifest(id, version, minimum, dependencies));
        writeJar(root.resolve("lib/test-plugin.jar"));
        return root;
    }

    private static String manifest(String id, String version, String minimum, String dependencies) {
        return "id: " + id + "\nname: Test Plugin\nversion: " + version
                + "\ndescription: test\nauthor: test\nmin_jiuwenswarm_version: " + minimum
                + "\ndependencies: " + (dependencies.isBlank() ? "{}" : dependencies)
                + "\nconfig_schema:\n  type: object\n  required: [enabled]\n"
                + "  properties:\n    enabled:\n      type: boolean\n  additionalProperties: false\n";
    }

    private static void writeJar(Path target) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(target))) {
            addClass(jar, TestPluginProvider.class);
            addClass(jar, TestPluginProvider.TestPluginExtension.class);
            jar.putNextEntry(new JarEntry("META-INF/services/" + ExtensionProvider.class.getName()));
            jar.write(TestPluginProvider.class.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }

    private static void addClass(JarOutputStream jar, Class<?> type) throws Exception {
        String resource = type.getName().replace('.', '/') + ".class";
        jar.putNextEntry(new JarEntry(resource));
        try (InputStream input = type.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) throw new IllegalStateException("missing test class resource " + resource);
            input.transferTo(jar);
        }
        jar.closeEntry();
    }
}
