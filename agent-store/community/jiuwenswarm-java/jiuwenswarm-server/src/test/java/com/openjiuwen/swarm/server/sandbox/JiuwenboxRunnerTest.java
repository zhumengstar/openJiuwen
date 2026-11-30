/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.common.ExecutableCatalog;
import com.openjiuwen.swarm.common.ExternalRuntimeProbe;
import com.openjiuwen.swarm.common.ExternalScriptRunner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

class JiuwenboxRunnerTest {
    @TempDir
    Path runtime;

    @Test
    void managedFakeServiceStartsBecomesHealthyAndStopsItsProcessTree() throws IOException {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")),
                "/usr/bin/python3 is not executable in this environment; the managed fixture needs it");
        int port = freePort();
        writeFakeService();
        ExternalScriptRunner scripts = new ExternalScriptRunner(syntheticJiuwenboxCatalog(),
                new ExternalRuntimeProbe(Map.of("JIUWENSWARM_PYTHON", "/usr/bin/python3")));
        JiuwenboxRunner runner = new JiuwenboxRunner(runtime, scripts, HttpClient.newHttpClient());
        try {
            JiuwenboxRunner.Status started = runner.ensureRunning(new JiuwenboxRunner.StartRequest(
                    "127.0.0.1", port, JiuwenboxRunner.StartupMode.INTERNAL, null, Duration.ofSeconds(5)));

            assertThat(started.state()).isEqualTo(JiuwenboxRunner.State.READY);
            assertThat(started.owned()).isTrue();
            assertThat(started.pid()).isPositive();
            runner.stop();
            assertThat(runner.status().state()).isEqualTo(JiuwenboxRunner.State.STOPPED);
        } finally {
            runner.close();
        }
    }

    @Test
    void internalModeRejectsNonLoopbackAndUnsafePolicy() throws IOException {
        JiuwenboxRunner runner = new JiuwenboxRunner(runtime);
        Path policyTarget = Files.writeString(runtime.resolve("policy.yaml"), "allow: []\n");
        Path link = runtime.resolve("policy-link.yaml");
        try {
            Files.createSymbolicLink(link, policyTarget);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }
        try {
            assertThatThrownBy(() -> runner.ensureRunning(new JiuwenboxRunner.StartRequest(
                    "0.0.0.0", 8321, JiuwenboxRunner.StartupMode.INTERNAL, null, Duration.ofMillis(10))))
                    .isInstanceOf(JiuwenboxRunner.JiuwenboxException.class)
                    .hasMessageContaining("loopback");
            assertThatThrownBy(() -> runner.ensureRunning(new JiuwenboxRunner.StartRequest(
                    "127.0.0.1", 8321, JiuwenboxRunner.StartupMode.INTERNAL, link, Duration.ofMillis(10))))
                    .isInstanceOf(JiuwenboxRunner.JiuwenboxException.class)
                    .hasMessageContaining("policy");
        } finally {
            runner.close();
        }
    }

    private void writeFakeService() throws IOException {
        Path script = runtime.resolve(JiuwenboxRunner.ENTRY_PATH);
        Files.createDirectories(script.getParent());
        Files.writeString(script, """
                import argparse
                from http.server import BaseHTTPRequestHandler, HTTPServer
                parser = argparse.ArgumentParser()
                parser.add_argument('--host')
                parser.add_argument('--port', type=int)
                args = parser.parse_args()
                class Handler(BaseHTTPRequestHandler):
                    def do_GET(self):
                        self.send_response(200 if self.path == '/health' else 404)
                        self.end_headers()
                    def log_message(self, fmt, *args):
                        return
                HTTPServer((args.host, args.port), Handler).serve_forever()
                """);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (SocketException exception) {
            Assumptions.assumeTrue(false, "Loopback sockets are unavailable: " + exception.getMessage());
            return -1;
        }
    }

    /**
     * Build a catalog declaring the Jiuwenbox entry so the managed-service contract stays
     * covered now that the packaged distribution no longer ships the runtime script.
     */
    private static ExecutableCatalog syntheticJiuwenboxCatalog() {
        String yaml = "version: 1\n"
                + "executables:\n"
                + "  - id: " + JiuwenboxRunner.EXECUTABLE_ID + "\n"
                + "    runtime: python\n"
                + "    dependency_group: test\n"
                + "    timeout: long\n"
                + "    java_priority: retain-external\n"
                + "    entries: [" + JiuwenboxRunner.ENTRY_PATH + "]\n";
        ClassLoader loader = new ClassLoader(null) {
            @Override
            public java.io.InputStream getResourceAsStream(String name) {
                if (ExecutableCatalog.CATALOG_RESOURCE.equals(name)) {
                    return new java.io.ByteArrayInputStream(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                return null;
            }
        };
        return new ExecutableCatalog(loader);
    }
}
