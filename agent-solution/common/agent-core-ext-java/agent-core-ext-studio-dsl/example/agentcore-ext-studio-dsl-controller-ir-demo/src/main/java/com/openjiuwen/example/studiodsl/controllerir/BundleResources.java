/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;

/**
 * 把 classpath 上的 {@code bundle/}（离线 IR bundle：manifest.json + model-mapping.json + ir/*.json）
 * 解析为真实目录，供 {@code ControllerIrSource.BundleControllerIrSource(Path)} 使用。
 *
 * <p>开发/测试（资源在目录中）直接返回 classpath 目录；打成 Spring Boot fat jar 后 classpath
 * 资源不是文件路径，按 manifest 的 {@code irPathToLocal} 条目物化到临时目录（条目驱动，不硬编码 IR id；
 * 目标路径经词法 containment 校验，恶意 {@code ../} 条目不得写出物化根）。</p>
 *
 * @since 0.1.1
 */
public final class BundleResources {
    private static final String BUNDLE_ROOT = "bundle";
    private static final String MANIFEST = "manifest.json";
    private static final String ENV_BUNDLE_DIR = "CONTROLLER_IR_BUNDLE_DIR";
    private static final String PROPERTY_BUNDLE_DIR = "controller.ir.bundle.dir";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BundleResources() {
    }

    /**
     * bundle 根目录。
     *
     * @return 可读的真实目录路径
     */
    public static Path bundleDir() {
        String override = System.getenv(ENV_BUNDLE_DIR);
        if (override == null || override.isBlank()) {
            override = System.getProperty(PROPERTY_BUNDLE_DIR);
        }
        Path resolved;
        if (override != null && !override.isBlank()) {
            Path dir = Path.of(override).toAbsolutePath().normalize();
            if (!Files.isDirectory(dir)) {
                throw new IllegalStateException(
                        ENV_BUNDLE_DIR + " points to a non-directory: " + dir);
            }
            resolved = dir;
        } else {
            URL url = BundleResources.class.getClassLoader().getResource(BUNDLE_ROOT);
            if (url == null) {
                throw new IllegalStateException("classpath 缺少 bundle/ 目录（离线 IR 示例资源）");
            }
            if ("file".equals(url.getProtocol())) {
                try {
                    resolved = Path.of(url.toURI());
                } catch (URISyntaxException e) {
                    throw new UncheckedIOException(new IOException("bundle URL 不可解析: " + url, e));
                }
            } else {
                resolved = materialize();
            }
        }
        return DemoSandboxSupport.effectiveBundleDir(resolved);
    }

    private static Path materialize() {
        try {
            Path target = Files.createTempDirectory("studio-dsl-controller-ir-bundle");
            Path manifest = copyEntry(MANIFEST, resolveUnderRoot(target, MANIFEST));
            JsonNode root = MAPPER.readTree(manifest.toFile());
            JsonNode pathMap = root.path("irPathToLocal");
            if (pathMap.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = pathMap.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    String relative = e.getValue().asText();
                    copyEntry(relative, resolveUnderRoot(target, relative));
                }
            }
            String modelMapping = root.path("modelMapping").asText("model-mapping.json");
            if (!modelMapping.isBlank()) {
                copyEntry(modelMapping, resolveUnderRoot(target, modelMapping));
            }
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException("bundle 物化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解析 manifest 相对路径到物化根内：词法 normalize + startsWith containment，
     * 恶意 {@code ../} 或绝对路径条目不得写出临时目录（与 {@code ControllerIrSource.resolveUnderBundle}
     * 同语义；物化场景目标文件尚不存在，仅做词法校验）。
     *
     * @param root 物化根目录（临时目录）
     * @param relative manifest 声明的相对路径
     * @return 校验通过的物化目标路径
     * @throws IOException 条目逃逸物化根
     */
    static Path resolveUnderRoot(Path root, String relative) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(relative).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IOException("bundle 条目逃逸物化根: " + relative);
        }
        return resolved;
    }

    private static Path copyEntry(String classpathRelative, Path targetFile) throws IOException {
        Path parent = targetFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (InputStream in = BundleResources.class.getClassLoader()
                .getResourceAsStream(BUNDLE_ROOT + "/" + classpathRelative)) {
            if (in == null) {
                throw new IOException("classpath 缺少 bundle/" + classpathRelative);
            }
            Files.copy(in, targetFile);
        }
        return targetFile;
    }
}
