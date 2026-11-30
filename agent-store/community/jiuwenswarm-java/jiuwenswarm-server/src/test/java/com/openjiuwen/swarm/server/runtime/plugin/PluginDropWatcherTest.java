/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.plugin;

import com.openjiuwen.swarm.plugin.host.PluginHost;
import com.openjiuwen.swarm.plugin.spi.PluginLoadReport;
import com.openjiuwen.swarm.server.runtime.agent.ReloadableAgentHandler;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end tests for {@link PluginDropWatcher}: dropping a new plugin
 * JAR into the bundled directory triggers an automatic replacement — no
 * E2A call needed.
 */
class PluginDropWatcherTest {

    @TempDir
    Path tmp;

    private static ReloadableAgentHandler freshHandler() {
        ReloadableAgentHandler handler = ReloadableAgentHandler.wrap(NoopHandler::new);
        handler.start();
        return handler;
    }

    @Test
    void droppedJarAutoReplacesAfterQuietPeriod() throws Exception {
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);
        writeJar(bundledDir.resolve("model-openai-1.0.0.jar"), "model-openai", "1.0.0");

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        PluginReloadService service = new PluginReloadService(host, handler);
        try {
            assertThat(host.report().orElseThrow()
                    .byStatus(PluginLoadReport.Status.LOADED)).hasSize(1);
            assertThat(host.context().orElseThrow()
                    .get("model/TestReload", false)).isNotNull();

            service.startDropWatcher();
            try {
                // Drop a v2 JAR with a different file name — simulating an
                // operator copy — and wait for the watcher to pick it up.
                writeJar(bundledDir.resolve("model-openai-2.0.0.jar"), "model-openai", "2.0.0");

                await("v2 slot goes live via watcher")
                        .atMost(30, TimeUnit.SECONDS)
                        .pollInterval(500, TimeUnit.MILLISECONDS)
                        .untilAsserted(() -> {
                            Object slot = host.context().orElseThrow()
                                    .get("model/TestReload", false);
                            assertThat(String.valueOf(slot)).contains("2.0.0");
                        });

                // The old bundled JAR stays in place; the new JAR was moved
                // into the user plugins area under its own name.
                assertThat(Files.isRegularFile(
                        bundledDir.resolve("model-openai-1.0.0.jar"))).isTrue();
                assertThat(Files.isRegularFile(
                        pluginsDir.resolve("model-openai-2.0.0.jar"))).isTrue();
            } finally {
                service.stopDropWatcher();
            }
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void droppedJarInstallsNewPluginWhenIdNotLoaded() throws Exception {
        // The scenario that the operator hits in production: a host started
        // with zero plugins loaded, then a JAR is dropped into
        // plugins/bundled/ for the first time. The drop watcher must
        // install it (not reject it as "new-plugin install is not
        // supported").
        Path dataDir = tmp.resolve("data");
        Path pluginsDir = dataDir.resolve("plugins");
        Path bundledDir = pluginsDir.resolve(PluginReloadService.NEW_JAR_SUBDIR);
        Files.createDirectories(bundledDir);

        PluginHost host = PluginHost.create(dataDir).start(dataDir,
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        PluginReloadService service = new PluginReloadService(host, handler);
        try {
            assertThat(host.report().orElseThrow()
                    .byStatus(PluginLoadReport.Status.LOADED)).isEmpty();
            assertThat(host.context().orElseThrow().get("model/TestReload", false)).isNull();

            service.startDropWatcher();
            try {
                Path newJar = bundledDir.resolve("model-openai-1.0.0.jar");
                writeJar(newJar, "model-openai", "1.0.0");

                await("first-time install via watcher")
                        .atMost(30, TimeUnit.SECONDS)
                        .pollInterval(500, TimeUnit.MILLISECONDS)
                        .untilAsserted(() -> {
                            Object slot = host.context().orElseThrow()
                                    .get("model/TestReload", false);
                            assertThat(slot).isNotNull();
                            assertThat(handler.currentGeneration()).isEqualTo(2);
                        });

                // The new JAR was moved into the user plugins area.
                assertThat(Files.isRegularFile(
                        pluginsDir.resolve("model-openai-1.0.0.jar"))).isTrue();
                assertThat(Files.isRegularFile(
                        bundledDir.resolve("model-openai-1.0.0.jar"))).isFalse();
            } finally {
                service.stopDropWatcher();
            }
        } finally {
            host.stop();
            handler.stop();
        }
    }

    @Test
    void stopIsIdempotentAndSafeBeforeStart() {
        PluginHost host = PluginHost.create(tmp.resolve("data")).start(tmp.resolve("data"),
                PluginHost.defaultHostFactoryProvider());
        ReloadableAgentHandler handler = freshHandler();
        PluginReloadService service = new PluginReloadService(host, handler);
        try {
            service.stopDropWatcher();
            service.startDropWatcher();
            service.startDropWatcher();
            service.stopDropWatcher();
            service.stopDropWatcher();
        } finally {
            host.stop();
            handler.stop();
        }
    }

    // ------------------------------------------------------------------
    // Fixture: same compile-and-package approach as PluginReloadServiceTest.
    // ------------------------------------------------------------------

    private void writeJar(Path target, String id, String version) throws Exception {
        String source = """
                package test.plugin;

                public class WatchedPlugin implements
                        com.openjiuwen.swarm.plugin.cordis.core.Plugin {
                    private final String version = "%s";
                    @Override
                    public String toString() {
                        return "WatchedPlugin:" + version;
                    }

                    @Override
                    public void apply(
                            com.openjiuwen.swarm.plugin.cordis.core.Context ctx,
                            Object config) {
                        ctx.reflect().provide("model/TestReload", this, () -> true, ctx);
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
                """.formatted(version, id);
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        Path classes = Files.createTempDirectory(tmp, "classes");
        javax.tools.JavaFileObject file = new javax.tools.SimpleJavaFileObject(
                URI.create("string:///test/plugin/WatchedPlugin.java"),
                javax.tools.JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreErrors) {
                return source;
            }
        };
        if (!compiler.getTask(null, null, null,
                List.of("-d", classes.toString()), null, List.of(file)).call()) {
            throw new IOException("fixture plugin compilation failed");
        }
        String yaml = "id: " + id + "\n"
                + "name: " + id + "\n"
                + "version: \"" + version + "\"\n"
                + "api-version: \"1\"\n"
                + "entry: test.plugin.WatchedPlugin\n"
                + "provides:\n"
                + "  - model/TestReload\n";
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(target));
                var walk = Files.walk(classes)) {
            jos.putNextEntry(new ZipEntry("plugin.yaml"));
            jos.write(yaml.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            for (Path classFile : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
                jos.putNextEntry(new ZipEntry(
                        classes.relativize(classFile).toString().replace('\\', '/')));
                jos.write(Files.readAllBytes(classFile));
                jos.closeEntry();
            }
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
}
