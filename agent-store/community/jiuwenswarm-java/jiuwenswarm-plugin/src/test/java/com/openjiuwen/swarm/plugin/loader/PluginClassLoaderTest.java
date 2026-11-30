/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginClassLoaderTest {

    @Test
    void parentForcedPackagesResolveFromParentClassLoader() throws Exception {
        URL[] empty = new URL[0];
        ClassLoader parent = PluginClassLoaderTest.class.getClassLoader();
        try (PluginClassLoader loader = new PluginClassLoader("test", empty, parent)) {
            // PluginClassLoader is itself in com.openjiuwen.swarm.plugin.loader.* — not
            // parent-forced, so this exercises the child-first path. The lookup should
            // still succeed via the parent fallback for host classes that are not in the
            // (empty) plugin URL set.
            Class<?> host = loader.loadClass("com.openjiuwen.swarm.plugin.loader.PluginClassLoader");
            assertThat(host).isNotNull();
            assertThat(host.getClassLoader()).isSameAs(parent);
        }
    }

    @Test
    void cordisPackageMustResolveFromParentEvenWhenPluginProvidesNoClasses() throws Exception {
        URL[] empty = new URL[0];
        ClassLoader parent = PluginClassLoaderTest.class.getClassLoader();
        try (PluginClassLoader loader = new PluginClassLoader("test", empty, parent)) {
            Class<?> cordisCtx = loader.loadClass("com.openjiuwen.swarm.plugin.cordis.core.Context");
            assertThat(cordisCtx).isNotNull();
            assertThat(cordisCtx.getClassLoader()).isSameAs(parent);
        }
    }

    @Test
    void pluginClassLoaderWithNoUrlsCannotLoadHostClassesOutsideParent() throws Exception {
        URLClassLoader isolated = new URLClassLoader(new URL[0], null);
        try (PluginClassLoader loader = new PluginClassLoader("test", new URL[0], isolated)) {
            assertThatThrownBy(() -> loader.loadClass("com.example.does.not.exist.X"))
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void forbiddenEmbeddedPackagesReportsTheTriad() {
        assertThat(PluginClassLoader.forbiddenEmbeddedPackages())
                .contains("com.openjiuwen.swarm.plugin.cordis.",
                        "com.openjiuwen.swarm.plugin.spi.",
                        "com.openjiuwen.core.foundation.llm.");
    }
}