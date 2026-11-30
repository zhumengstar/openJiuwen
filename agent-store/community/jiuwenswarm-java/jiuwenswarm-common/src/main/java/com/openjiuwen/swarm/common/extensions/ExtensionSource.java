/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

/** Open external extension source and its isolated class loader. */
public final class ExtensionSource implements AutoCloseable {
    private final Path root;
    private final List<Path> jars;
    private final ExtensionMetadata manifest;
    private final URLClassLoader classLoader;
    private final List<ExtensionProvider> providers;

    ExtensionSource(Path root, List<Path> jars, ExtensionMetadata manifest, URLClassLoader classLoader,
            List<ExtensionProvider> providers) {
        this.root = root;
        this.jars = List.copyOf(jars);
        this.manifest = manifest;
        this.classLoader = classLoader;
        this.providers = List.copyOf(providers);
    }

    public Path root() {
        return root;
    }

    public List<Path> jars() {
        return jars;
    }

    public ExtensionMetadata manifest() {
        return manifest;
    }

    public ClassLoader classLoader() {
        return classLoader;
    }

    List<ExtensionProvider> providers() {
        return providers;
    }

    public String origin() {
        Path name = root.getFileName();
        return name == null ? "external" : "external:" + name;
    }

    @Override
    public void close() throws IOException {
        classLoader.close();
    }
}
