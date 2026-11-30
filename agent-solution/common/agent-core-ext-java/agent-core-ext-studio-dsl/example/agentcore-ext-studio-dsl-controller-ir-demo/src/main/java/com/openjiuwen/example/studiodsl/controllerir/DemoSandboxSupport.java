/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.studio.dsl.python.SandboxPythonCodeExecutors;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Optional sandbox path for the controller-IR demo ({@code DEMO_CODE_EXEC_ENV=local|sandbox}).
 *
 * <p>When sandbox mode is enabled the demo installs the studio-dsl sandbox executor from
 * {@code SECURITY_SANDBOX_*} and rewrites a copy of the offline bundle so every
 * {@code jiuwen.code} component runs with {@code exec_env=sandbox}. The default {@code local}
 * path keeps the existing behavior and e2e expectations.</p>
 *
 * @since 0.1.3
 */
public final class DemoSandboxSupport {
    /** Env/property selecting the demo code execution environment. */
    public static final String ENV_CODE_EXEC_ENV = "DEMO_CODE_EXEC_ENV";

    /** System-property alternative for {@link #ENV_CODE_EXEC_ENV}. */
    public static final String PROPERTY_CODE_EXEC_ENV = "demo.code.exec-env";

    private static final Logger LOG = Logger.getLogger(DemoSandboxSupport.class.getName());
    private static final String SANDBOX = "sandbox";
    private static final String LOCAL = "local";
    private static final String CODE_TYPE = "jiuwen.code";
    private static final String EXEC_ENV = "exec_env";
    private static final String SANDBOX_SERVER = "SECURITY_SANDBOX_SERVER";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<Path, Path> REWRITTEN = new ConcurrentHashMap<>();

    private DemoSandboxSupport() {
    }

    /**
     * codeExecEnv.
     *
     * @return {@code local} or {@code sandbox}
     */
    public static String codeExecEnv() {
        String value = System.getenv(ENV_CODE_EXEC_ENV);
        if (value == null || value.isBlank()) {
            value = System.getProperty(PROPERTY_CODE_EXEC_ENV);
        }
        if (value == null || value.isBlank()) {
            return LOCAL;
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * sandboxEnabled.
     *
     * @return true when the demo should run code nodes in the sandbox
     */
    public static boolean sandboxEnabled() {
        return SANDBOX.equals(codeExecEnv());
    }

    /**
     * Installs the sandbox executor when sandbox mode is enabled (fail fast otherwise).
     */
    public static void initialize() {
        String mode = codeExecEnv();
        if (!LOCAL.equals(mode) && !SANDBOX.equals(mode)) {
            throw new IllegalStateException(ENV_CODE_EXEC_ENV + " must be local or sandbox: " + mode);
        }
        if (LOCAL.equals(mode)) {
            return;
        }
        if (!SandboxPythonCodeExecutors.installFromEnvironment()) {
            throw new IllegalStateException(ENV_CODE_EXEC_ENV + "=sandbox requires "
                    + SANDBOX_SERVER + " (or -Dstudio.dsl.sandbox.server=...); no sandbox server is configured");
        }
        LOG.info(() -> "controller-ir demo sandbox mode enabled");
    }

    /**
     * Returns the effective bundle directory (a rewritten copy in sandbox mode).
     *
     * @param source original bundle directory
     * @return source unchanged in local mode, rewritten copy in sandbox mode
     */
    public static Path effectiveBundleDir(Path source) {
        if (!sandboxEnabled()) {
            return source;
        }
        Path normalized = source.toAbsolutePath().normalize();
        return REWRITTEN.computeIfAbsent(normalized, DemoSandboxSupport::rewrite);
    }

    static Path rewrite(Path source) {
        try {
            Path target = Files.createTempDirectory("studio-dsl-controller-ir-sandbox-bundle");
            target.toFile().deleteOnExit();
            List<Path> entries;
            try (Stream<Path> walk = Files.walk(source)) {
                entries = walk.sorted().toList();
            }
            for (Path path : entries) {
                copyEntry(source, target, path);
            }
            LOG.info(() -> "sandbox bundle rewritten: source=" + source + ", target=" + target);
            return target;
        } catch (IOException exception) {
            throw new UncheckedIOException("sandbox bundle rewrite failed: " + exception.getMessage(), exception);
        }
    }

    static boolean rewriteCodeNodes(JsonNode root) {
        JsonNode components = root.path("components");
        if (!components.isArray()) {
            return false;
        }
        boolean changed = false;
        for (JsonNode component : components) {
            if (!CODE_TYPE.equals(component.path("type").asText())) {
                continue;
            }
            JsonNode configs = component.path("configs");
            if (configs instanceof ObjectNode objectNode) {
                objectNode.put(EXEC_ENV, SANDBOX);
                changed = true;
            }
        }
        return changed;
    }

    private static void copyEntry(Path source, Path target, Path path) {
        try {
            Path destination = target.resolve(source.relativize(path).toString());
            if (Files.isDirectory(path)) {
                Files.createDirectories(destination);
                destination.toFile().deleteOnExit();
                return;
            }
            Files.createDirectories(destination.getParent());
            if (path.getFileName().toString().endsWith(".json")) {
                JsonNode root = MAPPER.readTree(path.toFile());
                if (rewriteCodeNodes(root)) {
                    MAPPER.writerWithDefaultPrettyPrinter().writeValue(destination.toFile(), root);
                    destination.toFile().deleteOnExit();
                    return;
                }
            }
            Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
            destination.toFile().deleteOnExit();
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "sandbox bundle copy failed for " + path + ": " + exception.getMessage(), exception);
        }
    }
}
