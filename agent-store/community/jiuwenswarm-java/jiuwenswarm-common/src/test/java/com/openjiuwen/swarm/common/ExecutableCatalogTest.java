/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class ExecutableCatalogTest {
    @Test
    void descriptor_whenNoCatalogIsPackaged_theAllowListIsEmpty() {
        ExecutableCatalog catalog = new ExecutableCatalog();

        assertThat(catalog.descriptors()).isEmpty();
        assertThatThrownBy(() -> catalog.descriptor("jiuwenbox-service"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown executable id");
    }

    @Test
    void resolve_whenIdIsUnknown_rejectsIt() {
        ExecutableCatalog catalog = new ExecutableCatalog();

        assertThatThrownBy(() -> catalog.resolve("jiuwenbox-service", "config.yaml"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown executable id");
    }

    @Test
    void catalog_whenDeclaredYamlIsPresent_parsesDescriptors() {
        String yaml = "version: 1\n"
                + "executables:\n"
                + "  - id: synthetic-python-script\n"
                + "    runtime: python\n"
                + "    dependency_group: test\n"
                + "    timeout: long\n"
                + "    java_priority: high\n"
                + "    entries: [agent/runtime/jiuwenbox_server.py]\n";
        ExecutableCatalog catalog = new ExecutableCatalog(classLoaderServing(yaml));

        assertThat(catalog.descriptors()).hasSize(1);
        assertThat(catalog.descriptor("synthetic-python-script").entries())
                .containsExactly("agent/runtime/jiuwenbox_server.py");
    }

    @Test
    void catalog_whenDeclaredYamlIsMalformed_rejectsIt() {
        assertThatThrownBy(() -> new ExecutableCatalog(classLoaderServing("not-a-catalog")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid executable catalog root");
    }

    private static ClassLoader classLoaderServing(String yaml) {
        return new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                if (ExecutableCatalog.CATALOG_RESOURCE.equals(name)) {
                    return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            }
        };
    }
}
