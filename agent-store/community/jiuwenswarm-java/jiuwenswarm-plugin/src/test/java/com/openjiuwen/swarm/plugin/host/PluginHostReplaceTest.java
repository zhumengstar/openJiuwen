/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.host;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Plugin;
import com.openjiuwen.swarm.plugin.loader.JarPluginLoader;
import com.openjiuwen.swarm.plugin.spi.PluginLoadReport;
import com.openjiuwen.swarm.plugin.spi.PluginReplaceReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end tests for runtime plugin JAR replacement
 * ({@link PluginHost#replacePlugin(Path)}): a real plugin class is compiled
 * in-test, packaged into two JAR versions, and swapped on a live host.
 */
class PluginHostReplaceTest {

    /** Marker service slot claimed by the test plugin. */
    private static final String SLOT = "model/TestProvider";

    @TempDir
    Path tmp;

    // ------------------------------------------------------------------
    // Fixture: compile a real Plugin class and package it into a JAR.
    // ------------------------------------------------------------------

    /** A Java source that claims the {@code model/TestProvider} slot. */
    private static String pluginSource(String version) {
        return """
                package test.plugin;

                public class VersionedPlugin implements
                        com.openjiuwen.swarm.plugin.cordis.core.Plugin {
                    public static String VERSION = "%s";

                    @Override
                    public void apply(
                            com.openjiuwen.swarm.plugin.cordis.core.Context ctx,
                            Object config) {
                        Object factory = new TestFactory("%s");
                        ctx.reflect().provide("%s", factory, () -> true, ctx);
                    }

                    @Override
                    public String name() {
                        return "versioned-plugin";
                    }

                    @Override
                    public String[] provide() {
                        return new String[]{"%s"};
                    }

                    public static final class TestFactory {
                        private final String version;
                        public TestFactory(String v) { this.version = v; }
                        @Override public String toString() { return "TestFactory:" + version; }
                    }
                }
                """.formatted(version, version, SLOT, SLOT);
    }

    private static final class SourceFile extends SimpleJavaFileObject {
        private final String content;

        SourceFile(String className, String content) {
            super(URI.create("string:///" + className.replace('.', '/') + ".java"), Kind.SOURCE);
            this.content = content;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return content;
        }
    }

    /** Compile {@code source} into a temp dir and return that dir. */
    private Path compileToDir(String className, String source) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Path classes = Files.createTempDirectory(tmp, "plugin-classes");
        var task = compiler.getTask(null, null, null,
                List.of("-d", classes.toString()), null, List.of(new SourceFile(className, source)));
        if (!task.call()) {
            throw new IOException("test plugin compilation failed");
        }
        return classes;
    }

    private static String manifestYaml(String id, String version) {
        return "id: " + id + "\n"
                + "name: versioned-test-plugin\n"
                + "version: \"" + version + "\"\n"
                + "api-version: \"1\"\n"
                + "entry: test.plugin.VersionedPlugin\n"
                + "provides:\n"
                + "  - " + SLOT + "\n";
    }

    /**
     * Write a plugin JAR with the given manifest and every class file the
     * compiler produced. The plugin's {@code apply} instantiates a nested
     * class, so shipping only the entry class would fail apply at runtime
     * with {@code NoClassDefFoundError} (which the Fiber swallows and logs,
     * leaving the service slot null).
     */
    private Path writePluginJar(Path dir, String fileName, String version) throws IOException {
        Path classes = compileToDir("test.plugin.VersionedPlugin", pluginSource(version));
        Path jar = dir.resolve(fileName);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar));
                var walk = Files.walk(classes)) {
            JarEntry manifest = new JarEntry("plugin.yaml");
            jos.putNextEntry(manifest);
            jos.write(manifestYaml("versioned-plugin", version).getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            for (Path classFile : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                String entryName = classes.relativize(classFile).toString().replace('\\', '/');
                jos.putNextEntry(new JarEntry(entryName));
                jos.write(Files.readAllBytes(classFile));
                jos.closeEntry();
            }
        }
        return jar;
    }

    // ------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------

    @Test
    void replaceSwapsSlotImplToNewVersion() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            Context ctx = host.context().orElseThrow();
            Object v1 = ctx.get(SLOT, false);
            assertThat(v1).isNotNull();
            assertThat(String.valueOf(v1)).contains("1.0.0");

            // Drop v2 into the bundled directory (the unified drop zone) and replace.
            Path incoming = pluginsDir.resolve("bundled");
            Files.createDirectories(incoming);
            Path v2 = writePluginJar(incoming, "versioned-plugin-2.0.0.jar", "2.0.0");

            PluginReplaceReport report = host.replacePlugin(v2);

            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REPLACED);
            assertThat(report.pluginId()).isEqualTo("versioned-plugin");
            assertThat(report.oldVersion()).isEqualTo("1.0.0");
            assertThat(report.newVersion()).isEqualTo("2.0.0");

            Object v2Impl = ctx.get(SLOT, false);
            assertThat(v2Impl).isNotNull();
            assertThat(String.valueOf(v2Impl)).contains("2.0.0");

            // The user-area JAR now exists and the bundled v1 is still on disk
            // but superseded (shadowed) for the next start.
            assertThat(Files.isRegularFile(pluginsDir.resolve("versioned-plugin-2.0.0.jar"))).isTrue();
        } finally {
            host.stop();
        }
    }

    @Test
    void replacementPersistsAcrossRestartViaShadowing() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");

        PluginHost first = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        Path incoming = pluginsDir.resolve("bundled");
        Files.createDirectories(incoming);
        Path v2 = writePluginJar(incoming, "versioned-plugin-2.0.0.jar", "2.0.0");
        assertThat(first.replacePlugin(v2).status()).isEqualTo(PluginReplaceReport.Status.REPLACED);
        first.stop();

        // Second start: bundled v1 is re-extracted (not in this test — no
        // bundled resource on test classpath), but the user-area v2 JAR with
        // the same manifest id must keep precedence when both are present.
        writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");
        PluginHost second = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            Object impl = second.context().orElseThrow().get(SLOT, false);
            assertThat(impl).isNotNull();
            assertThat(String.valueOf(impl)).contains("2.0.0");
        } finally {
            second.stop();
        }
    }

    @Test
    void replaceRejectsUnknownPluginId() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Files.createDirectories(pluginsDir);

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            Path incoming = pluginsDir.resolve("bundled");
            Files.createDirectories(incoming);
            Path newJar = writePluginJar(incoming, "brand-new-plugin-1.0.0.jar", "1.0.0");
            PluginReplaceReport report = host.replacePlugin(newJar);
            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REJECTED);
            assertThat(report.diagnostic()).contains("not supported");
        } finally {
            host.stop();
        }
    }

    @Test
    void replaceRejectsInvalidJarWithoutStateChange() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            // A JAR with no manifest at all.
            Path incoming = pluginsDir.resolve("bundled");
            Files.createDirectories(incoming);
            Path bad = incoming.resolve("not-a-plugin.jar");
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(bad))) {
                // empty
            }
            PluginReplaceReport report = host.replacePlugin(bad);
            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REJECTED);

            // The old plugin is untouched.
            Object impl = host.context().orElseThrow().get(SLOT, false);
            assertThat(impl).isNotNull();
            assertThat(String.valueOf(impl)).contains("1.0.0");
        } finally {
            host.stop();
        }
    }

    @Test
    void replaceWhenHostStoppedIsRejected() throws Exception {
        Path dataDir = tmp.resolve("data");
        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        host.stop();
        Path anyJar = tmp.resolve("whatever.jar");
        Files.writeString(anyJar, "not really a jar");
        PluginReplaceReport report = host.replacePlugin(anyJar);
        assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REJECTED);
        assertThat(report.diagnostic()).contains("not started");
    }

    @Test
    void stopDisposesPluginFibers() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        Context ctx = host.context().orElseThrow();
        assertThat(ctx.get(SLOT, false)).isNotNull();
        host.stop();

        // After stop the host context is discarded; the assertion here is
        // structural: stop() must not throw, and a fresh context on the same
        // loader must not double-provide (regression guard for dispose order).
        PluginHost second = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            assertThat(second.context().orElseThrow().get(SLOT, false)).isNotNull();
        } finally {
            second.stop();
        }
    }

    @Test
    void duplicateIdAcrossUserAndBundledPrefersUser() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        writePluginJar(bundled, "aaa-bundled.jar", "1.0.0");
        writePluginJar(pluginsDir, "zzz-user.jar", "2.0.0");

        Context ctx = new Context();
        try (JarPluginLoader loader = new JarPluginLoader(ctx, pluginsDir)) {
            PluginLoadReport report = loader.loadAll();
            assertThat(report.byStatus(PluginLoadReport.Status.LOADED)).hasSize(1);
            assertThat(report.byStatus(PluginLoadReport.Status.FAILED)).isEmpty();
            // Loading only registers classes; the slot is provided at
            // activation. Activate the winning (user) plugin like PluginHost
            // does and assert its version is the one served.
            JarPluginLoader.LoadedPlugin winner = loader.loadedPlugins().iterator().next();
            assertThat(winner.manifest().version()).isEqualTo("2.0.0");
            Object entry = winner.entryClass().getDeclaredConstructor().newInstance();
            assertThat(entry).isInstanceOf(Plugin.class);
            ctx.registry().plugin(entry, null, ctx);
            // User JAR wins despite sorted-later filename.
            assertThat(String.valueOf(ctx.get(SLOT, false))).contains("2.0.0");
        }
    }

    @Test
    void duplicateUserIdsFailSecondJar() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        writePluginJar(pluginsDir, "aaa.jar", "1.0.0");
        writePluginJar(pluginsDir, "zzz.jar", "2.0.0");

        Context ctx = new Context();
        try (JarPluginLoader loader = new JarPluginLoader(ctx, pluginsDir)) {
            PluginLoadReport report = loader.loadAll();
            assertThat(report.byStatus(PluginLoadReport.Status.LOADED)).hasSize(1);
            assertThat(report.byStatus(PluginLoadReport.Status.FAILED)).hasSize(1);
            assertThat(report.entries().stream()
                    .filter(e -> e.status() == PluginLoadReport.Status.FAILED)
                    .findFirst().orElseThrow().diagnostic()).contains("duplicate plugin id");
        }
    }

    // ------------------------------------------------------------------
    // First-time install: PluginHost.installPlugin(Path) — covers the
    // operator-drop contract for plugins with a previously-unknown id.
    // ------------------------------------------------------------------

    @Test
    void installActivatesSlotForPreviouslyUnknownId() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        // No prior plugin loaded — mirrors the real-world "first install"
        // scenario that the drop watcher hits when a fresh JAR lands in
        // plugins/bundled/ on a host that started with zero plugins.
        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            Context ctx = host.context().orElseThrow();
            assertThat(ctx.get(SLOT, false)).isNull();

            Path newJar = writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");

            PluginReplaceReport report = host.installPlugin(newJar);

            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.INSTALLED);
            assertThat(report.pluginId()).isEqualTo("versioned-plugin");
            assertThat(report.oldVersion()).isNull();
            assertThat(report.newVersion()).isEqualTo("1.0.0");
            assertThat(report.provides()).contains(SLOT);

            Object impl = ctx.get(SLOT, false);
            assertThat(impl).isNotNull();
            assertThat(String.valueOf(impl)).contains("1.0.0");

            // The new JAR was moved into the user plugins area under its own name.
            assertThat(Files.isRegularFile(pluginsDir.resolve("versioned-plugin-1.0.0.jar"))).isTrue();
            // The original bundled copy was moved out.
            assertThat(Files.isRegularFile(bundled.resolve("versioned-plugin-1.0.0.jar"))).isFalse();
        } finally {
            host.stop();
        }
    }

    @Test
    void installRejectsAlreadyLoadedId() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);
        writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            // Drop a v2 with the same id and try to install — must reject
            // because the id is already loaded; the operator must use
            // replacePlugin to swap it.
            Path v2 = writePluginJar(bundled, "versioned-plugin-2.0.0.jar", "2.0.0");

            PluginReplaceReport report = host.installPlugin(v2);

            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REJECTED);
            assertThat(report.pluginId()).isEqualTo("versioned-plugin");
            assertThat(report.diagnostic()).contains("already loaded");
            assertThat(report.diagnostic()).contains("use replace");

            // v1 must still be serving.
            Object impl = host.context().orElseThrow().get(SLOT, false);
            assertThat(impl).isNotNull();
            assertThat(String.valueOf(impl)).contains("1.0.0");
            // v2 must NOT have been moved to the user area (rejection happens
            // before the move); it stays in bundled/ for the operator to retry
            // via reload.
            assertThat(Files.isRegularFile(pluginsDir.resolve("versioned-plugin-2.0.0.jar"))).isFalse();
            assertThat(Files.isRegularFile(bundled.resolve("versioned-plugin-2.0.0.jar"))).isTrue();
        } finally {
            host.stop();
        }
    }

    @Test
    void installWhenHostStoppedIsRejected() throws Exception {
        Path dataDir = tmp.resolve("data");
        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        host.stop();
        Path anyJar = tmp.resolve("whatever.jar");
        Files.writeString(anyJar, "not really a jar");
        PluginReplaceReport report = host.installPlugin(anyJar);
        assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REJECTED);
        assertThat(report.diagnostic()).contains("not started");
    }

    @Test
    void installJarWithoutManifestYieldsRejectedWithoutStateChange() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            Path bad = bundled.resolve("not-a-plugin.jar");
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(bad))) {
                // empty JAR: no plugin.yaml
            }
            PluginReplaceReport report = host.installPlugin(bad);
            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.REJECTED);
            assertThat(report.diagnostic()).contains("plugin.yaml");
            // Validation happens before any state change; the JAR stays put.
            assertThat(Files.isRegularFile(bundled.resolve("not-a-plugin.jar"))).isTrue();
            assertThat(Files.isRegularFile(pluginsDir.resolve("not-a-plugin.jar"))).isFalse();
        } finally {
            host.stop();
        }
    }

    @Test
    void installMissingEntryClassYieldsFailedUnrecoverable() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            // Manifest is valid but the entry class doesn't exist in the JAR:
            // probeManifest succeeds, the JAR is moved to the user area, then
            // jarLoader.load fails with ClassNotFoundException → rollback.
            Path broken = bundled.resolve("broken-entry.jar");
            String yaml = "id: broken-entry\n"
                    + "name: broken-entry\n"
                    + "version: \"1.0.0\"\n"
                    + "api-version: \"1\"\n"
                    + "entry: nonexistent.Class\n"
                    + "provides:\n  - model/BrokenEntry\n";
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(broken))) {
                jos.putNextEntry(new JarEntry("plugin.yaml"));
                jos.write(yaml.getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
            PluginReplaceReport report = host.installPlugin(broken);
            assertThat(report.status()).isEqualTo(PluginReplaceReport.Status.FAILED_UNRECOVERABLE);
            assertThat(report.diagnostic()).contains("load failed");
            assertThat(report.diagnostic()).contains("Entry class not found");
            // No slot was provided — the primary contract.
            assertThat(host.context().orElseThrow().get("model/BrokenEntry", false)).isNull();
            // The staged-file rollback is best-effort: on Windows the
            // URLClassLoader briefly holds the JAR open even after load
            // throws, so the staged file may still exist on disk until
            // the classloader is GC-closed. The contract is the status +
            // diagnostic above; the operator can re-drop a corrected JAR
            // (replace by id) once the lock is released.
        } finally {
            host.stop();
        }
    }

    @Test
    void installPersistsAcrossRestartViaShadowing() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundled = pluginsDir.resolve("bundled");
        Files.createDirectories(bundled);

        PluginHost first = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        Path newJar = writePluginJar(bundled, "versioned-plugin-1.0.0.jar", "1.0.0");
        assertThat(first.installPlugin(newJar).status())
                .isEqualTo(PluginReplaceReport.Status.INSTALLED);
        first.stop();

        // Restart: the user-area JAR (left by installPlugin's move) is loaded.
        PluginHost second = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        try {
            Object impl = second.context().orElseThrow().get(SLOT, false);
            assertThat(impl).isNotNull();
            assertThat(String.valueOf(impl)).contains("1.0.0");
        } finally {
            second.stop();
        }
    }
}
