package com.openjiuwen.swarm.extensions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManifestExtensionTest {
    @TempDir Path temporary;

    @Test
    void loadsAndCachesManifestAndOptionalConfig() throws Exception {
        Files.writeString(temporary.resolve("extension.yaml"), """
                id: example
                name: Example
                version: 1.2.3
                description: demo
                author: test
                min_jiuwenswarm_version: 0.2.5
                dependencies:
                  base: ">=1.0.0"
                config_schema:
                  type: object
                """);
        Files.writeString(temporary.resolve("config.yaml"), """
                enabled: true
                nested:
                  value: 1
                """);
        TestExtension extension = new TestExtension(temporary);

        assertThat(extension.getMetadata()).isSameAs(extension.getMetadata());
        assertThat(extension.getMetadata().getId()).isEqualTo("example");
        assertThat(extension.getMetadata().getDependencies()).containsEntry("base", ">=1.0.0");
        assertThat(extension.config()).containsEntry("enabled", true).containsKey("nested");

        Path second = Files.createDirectory(temporary.resolve("second"));
        Files.writeString(second.resolve("extension.yaml"), "id: second\nname: Second\nversion: 1\n");
        extension.setExtensionDirectory(second);
        assertThat(extension.getMetadata().getId()).isEqualTo("second");
        assertThat(extension.config()).isEmpty();
    }

    @Test
    void rejectsMissingOrNonMappingManifest() throws Exception {
        TestExtension unset = new TestExtension();
        assertThatThrownBy(unset::getMetadata).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has not been set");

        Path missing = Files.createDirectory(temporary.resolve("missing"));
        unset.setExtensionDirectory(missing);
        assertThatThrownBy(unset::getMetadata).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("manifest not found");

        Path invalid = Files.createDirectory(temporary.resolve("invalid"));
        Files.writeString(invalid.resolve("extension.yaml"), "- item\n");
        unset.setExtensionDirectory(invalid);
        assertThatThrownBy(unset::getMetadata).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be a mapping");
    }

    private static final class TestExtension extends ManifestExtension {
        private TestExtension() { }
        private TestExtension(Path directory) { super(directory); }
        private java.util.Map<String, Object> config() { return loadExtensionConfig(); }
    }
}
