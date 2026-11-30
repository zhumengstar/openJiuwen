/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.plugin;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.swarm.plugin.host.PluginHost;
import com.openjiuwen.swarm.server.runtime.agent.ReloadableAgentHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginReloadServiceTest {

    @TempDir
    Path tmp;

    private static ReloadableAgentHandler freshHandler() {
        ReloadableAgentHandler handler = ReloadableAgentHandler.wrap(NoopHandler::new);
        handler.start();
        return handler;
    }

    @Test
    void rejectsBlankAndMalformedJarFileNames() {
        PluginReloadService service = new PluginReloadService(
                PluginHost.create(tmp.resolve("data")), freshHandler());
        assertThatThrownBy(() -> service.reload(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jar_file_name is required");
        assertThatThrownBy(() -> service.reload("  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jar_file_name is required");
        for (String bad : new String[]{"../evil.jar", "a/b.jar", "a\\b.jar", "..\\evil.jar",
                ".hidden.jar", "not-a-jar.txt"}) {
            assertThatThrownBy(() -> service.reload(bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("jar_file_name");
        }
    }

    @Test
    void rejectsNewJarThatDoesNotExist() {
        PluginHost host = PluginHost.create(tmp.resolve("data")).start(tmp.resolve("data"),
                PluginHost.defaultHostFactoryProvider());
        try {
            PluginReloadService service = new PluginReloadService(host, freshHandler());
            assertThatThrownBy(() -> service.reload("missing.jar"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("new JAR not found");
        } finally {
            host.stop();
        }
    }

    @Test
    void invalidNewJarYieldsRejectedStatusWithoutAgentRebuild() throws Exception {
        Path dataDir = tmp.resolve("data");
        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            Path dropDir = host.pluginsDir().resolve(PluginReloadService.NEW_JAR_SUBDIR);
            Files.createDirectories(dropDir);
            Path staged = dropDir.resolve("broken.jar");
            try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(staged))) {
                // empty JAR: no plugin.yaml
            }

            Map<String, Object> result = new PluginReloadService(host, handler).reload("broken.jar");

            assertThat(result.get("status")).isEqualTo("REJECTED");
            assertThat(String.valueOf(result.get("diagnostic"))).contains("plugin.yaml");
            assertThat(result).doesNotContainKey("agent_generation");
            assertThat(handler.currentGeneration()).isEqualTo(1);
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void bundledJarWithDifferentNameReplacesWithoutOverwritingOldJar() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);
        // The currently-loaded plugin came from the bundled area (as on a
        // real install) with a versioned file name; the replacement uses a
        // DIFFERENT file name — replacement is keyed by manifest id.
        Path oldBundled = bundledDir.resolve("model-openai-1.0.0.jar");
        writeJar(oldBundled, "model-openai", "1.0.0");
        Path newJar = bundledDir.resolve("model-openai-2.0.0.jar");
        writeJar(newJar, "model-openai", "2.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            assertThat(host.report().orElseThrow()
                    .byStatus(com.openjiuwen.swarm.plugin.spi.PluginLoadReport.Status.LOADED))
                    .hasSize(1);

            Map<String, Object> result = new PluginReloadService(host, handler)
                    .reload(newJar.getFileName().toString());

            assertThat(result.get("status")).isEqualTo("REPLACED");
            assertThat(result.get("old_version")).isEqualTo("1.0.0");
            assertThat(result.get("new_version")).isEqualTo("2.0.0");
            assertThat(result).containsKey("agent_generation");
            // The old bundled JAR must still be on disk, untouched.
            assertThat(Files.isRegularFile(oldBundled)).isTrue();
            // The new JAR was moved into the user plugins area under its own name.
            assertThat(Files.isRegularFile(pluginsDir.resolve("model-openai-2.0.0.jar"))).isTrue();
        } finally {
            host.stop();
            handler.stop();
        }
    }

    // ------------------------------------------------------------------
    // First-time install: PluginReloadService.install(String) and the
    // applyDrop(String) auto-route used by the drop watcher.
    // ------------------------------------------------------------------

    @Test
    void installInstallsNewPluginAndRebuildsAgent() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);
        // No prior plugin loaded — the host started with 0 plugins.
        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            assertThat(host.report().orElseThrow()
                    .byStatus(com.openjiuwen.swarm.plugin.spi.PluginLoadReport.Status.LOADED))
                    .isEmpty();

            Path newJar = bundledDir.resolve("model-openai-1.0.0.jar");
            writeJar(newJar, "model-openai", "1.0.0");

            Map<String, Object> result = new PluginReloadService(host, handler)
                    .install(newJar.getFileName().toString());

            assertThat(result.get("status")).isEqualTo("INSTALLED");
            assertThat(result.get("plugin_id")).isEqualTo("model-openai");
            assertThat(result.get("new_version")).isEqualTo("1.0.0");
            // Install does not populate old_version — there was no prior plugin.
            assertThat(result).doesNotContainKey("old_version");
            assertThat(result.get("provides")).asList().contains("model/TestReload");
            assertThat(result).containsKey("agent_generation");
            assertThat(handler.currentGeneration()).isEqualTo(2);
            // The new JAR was moved into the user plugins area.
            assertThat(Files.isRegularFile(pluginsDir.resolve("model-openai-1.0.0.jar"))).isTrue();
            assertThat(Files.isRegularFile(bundledDir.resolve("model-openai-1.0.0.jar"))).isFalse();
            // The slot is now live.
            assertThat(host.context().orElseThrow().get("model/TestReload", false)).isNotNull();
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void installRejectsAlreadyLoadedId() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);
        Path oldBundled = bundledDir.resolve("model-openai-1.0.0.jar");
        writeJar(oldBundled, "model-openai", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            assertThat(host.report().orElseThrow()
                    .byStatus(com.openjiuwen.swarm.plugin.spi.PluginLoadReport.Status.LOADED))
                    .hasSize(1);

            Path v2 = bundledDir.resolve("model-openai-2.0.0.jar");
            writeJar(v2, "model-openai", "2.0.0");

            Map<String, Object> result = new PluginReloadService(host, handler)
                    .install(v2.getFileName().toString());

            assertThat(result.get("status")).isEqualTo("REJECTED");
            assertThat(result.get("plugin_id")).isEqualTo("model-openai");
            assertThat(String.valueOf(result.get("diagnostic"))).contains("already loaded");
            assertThat(result).doesNotContainKey("agent_generation");
            assertThat(handler.currentGeneration()).isEqualTo(1);
            // v2 was not moved to the user area; the operator can retry with reload.
            assertThat(Files.isRegularFile(pluginsDir.resolve("model-openai-2.0.0.jar"))).isFalse();
            assertThat(Files.isRegularFile(bundledDir.resolve("model-openai-2.0.0.jar"))).isTrue();
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void applyDropInstallsWhenIdNotLoaded() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            Path newJar = bundledDir.resolve("model-openai-1.0.0.jar");
            writeJar(newJar, "model-openai", "1.0.0");

            Map<String, Object> result = new PluginReloadService(host, handler)
                    .applyDrop(newJar.getFileName().toString());

            assertThat(result.get("status")).isEqualTo("INSTALLED");
            assertThat(result.get("plugin_id")).isEqualTo("model-openai");
            assertThat(result).containsKey("agent_generation");
            assertThat(handler.currentGeneration()).isEqualTo(2);
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void applyDropReplacesWhenIdAlreadyLoaded() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);
        Path oldBundled = bundledDir.resolve("model-openai-1.0.0.jar");
        writeJar(oldBundled, "model-openai", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            Path v2 = bundledDir.resolve("model-openai-2.0.0.jar");
            writeJar(v2, "model-openai", "2.0.0");

            Map<String, Object> result = new PluginReloadService(host, handler)
                    .applyDrop(v2.getFileName().toString());

            // Auto-route fell back to reload.
            assertThat(result.get("status")).isEqualTo("REPLACED");
            assertThat(result.get("old_version")).isEqualTo("1.0.0");
            assertThat(result.get("new_version")).isEqualTo("2.0.0");
            assertThat(result).containsKey("agent_generation");
            assertThat(handler.currentGeneration()).isEqualTo(2);
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void installRejectsBlankAndMalformedJarFileNames() {
        PluginHost host = PluginHost.create(tmp.resolve("data")).start(tmp.resolve("data"),
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        try {
            PluginReloadService service = new PluginReloadService(host, handler);
            assertThatThrownBy(() -> service.install(null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("jar_file_name is required");
            for (String bad : new String[]{"../evil.jar", "a/b.jar", "not-a-jar.txt"}) {
                assertThatThrownBy(() -> service.install(bad))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("jar_file_name");
            }
        } finally {
            host.stop();
            handler.stop();
        }
    }

    private static final class NoopHandler implements AgentHandler {
        @Override
        public Optional<Object> prepareTask(ServeRequest request) {
            return Optional.empty();
        }

        @Override
        public void completeTask(Optional<Object> taskToken) {
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse(Map.of(), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }
    }

    /**
     * Minimal compile-and-package fixture: builds a real loadable plugin
     * JAR (entry class implementing {@code Plugin} + {@code plugin.yaml})
     * with the given manifest id and version.
     */
    private void writeJar(Path target, String id, String version) throws Exception {
        String source = """
                package test.plugin;

                public class ReloadablePlugin implements
                        com.openjiuwen.swarm.plugin.cordis.core.Plugin {
                    @Override
                    public void apply(
                            com.openjiuwen.swarm.plugin.cordis.core.Context ctx,
                            Object config) {
                        ctx.reflect().provide("model/TestReload", new Object(), () -> true, ctx);
                    }

                    @Override
                    public String name() {
                        return "%s";
                    }

                    @Override
                    public String[] provide() {
                        return new String[]{"model/TestReload"};
                    }
                }
                """.formatted(id);
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        Path classes = Files.createTempDirectory(tmp, "classes");
        javax.tools.JavaFileObject file = new javax.tools.SimpleJavaFileObject(
                java.net.URI.create("string:///test/plugin/ReloadablePlugin.java"),
                javax.tools.JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreErrors) {
                return source;
            }
        };
        if (!compiler.getTask(null, null, null,
                java.util.List.of("-d", classes.toString()), null, java.util.List.of(file)).call()) {
            throw new IOException("fixture plugin compilation failed");
        }
        String yaml = "id: " + id + "\n"
                + "name: " + id + "\n"
                + "version: \"" + version + "\"\n"
                + "api-version: \"1\"\n"
                + "entry: test.plugin.ReloadablePlugin\n"
                + "provides:\n"
                + "  - model/TestReload\n";
        try (java.util.jar.JarOutputStream jos =
                new java.util.jar.JarOutputStream(Files.newOutputStream(target));
                var walk = Files.walk(classes)) {
            jos.putNextEntry(new java.util.zip.ZipEntry("plugin.yaml"));
            jos.write(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
            for (Path classFile : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                jos.putNextEntry(new java.util.zip.ZipEntry(
                        classes.relativize(classFile).toString().replace('\\', '/')));
                jos.write(Files.readAllBytes(classFile));
                jos.closeEntry();
            }
        }
    }
}
