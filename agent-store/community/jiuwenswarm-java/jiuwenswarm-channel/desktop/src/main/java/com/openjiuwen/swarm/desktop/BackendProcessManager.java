/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.desktop;

import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.openjiuwen.swarm.gateway.AppGateway;
import com.openjiuwen.swarm.server.SwarmAgentApplication;

import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Manages the lifecycle of the backend (AgentServer + Gateway) inside the
 * desktop shell's own JVM.
 *
 * <p>Both the AgentServer (Spring Boot, port 18093) and the Gateway
 * (WebChannel port 18999 / gateway port 19002) run as in-process components
 * of the desktop application — no external jar paths, no subprocess
 * orchestration. Everything needed is bundled in the single desktop fat jar,
 * so the packaged exe works regardless of where it is placed.
 *
 * @since 0.2.5
 */
public final class BackendProcessManager {

    /** How long to wait for each backend component to become ready (seconds). */
    private static final long STARTUP_TIMEOUT_SECONDS = 90;

    private final String host;
    private final int agentServerPort;
    private final int webPort;
    private final int gatewayPort;
    private final int frontendPort;
    private final boolean devMode;

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicReference<ConfigurableApplicationContext> serverContext =
            new AtomicReference<>();
    private final AtomicReference<AppGateway> gateway = new AtomicReference<>();

    private BackendProcessManager(Builder b) {
        this.host = b.host;
        this.agentServerPort = b.agentServerPort;
        this.webPort = b.webPort;
        this.gatewayPort = b.gatewayPort;
        this.frontendPort = b.frontendPort;
        this.devMode = b.devMode;
    }

    /**
     * Start the AgentServer (Spring Boot) in-process and wait for its port.
     *
     * @throws IllegalStateException if the server fails to start or its port
     *                               is not ready within the timeout
     */
    public void startAgentServer() {
        System.setProperty("server.port", String.valueOf(agentServerPort));
        Thread thread = new Thread(() -> {
            try {
                ConfigurableApplicationContext ctx =
                        SpringApplication.run(SwarmAgentApplication.class, new String[0]);
                serverContext.set(ctx);
            } catch (Throwable t) {
                System.err.println("[desktop] AgentServer startup failed: " + t);
                t.printStackTrace(System.err);
            }
        }, "agent-server-main");
        thread.setDaemon(false);
        thread.setUncaughtExceptionHandler((t, e) ->
                System.err.println("[desktop] AgentServer thread died: " + e));
        thread.start();

        try {
            PortProbe.waitForTcp(host, agentServerPort, STARTUP_TIMEOUT_SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("AgentServer not ready on port "
                    + agentServerPort + ": " + e.getMessage(), e);
        }
    }

    /**
     * Start the Gateway (AppGateway) in-process and wait for the WebChannel port.
     *
     * <p>If the bundled frontend ({@code webapp/} on the classpath) is present,
     * it is extracted to a temp directory and exposed to the gateway via the
     * {@code WEB_STATIC_DIR} environment variable so the WebChannel serves the
     * frontend on non-WebSocket paths.
     *
     * @throws IllegalStateException if the gateway fails to start or its port
     *                               is not ready within the timeout
     */
    public void startGateway() {
        extractBundledFrontend();
        String agentServerUrl = "ws://" + host + ":" + agentServerPort + "/ws";
        AppGateway app = new AppGateway(agentServerUrl, host, webPort, "/ws");
        Thread thread = new Thread(() -> {
            try {
                app.run();
            } catch (Throwable t) {
                System.err.println("[desktop] Gateway startup failed: " + t);
                t.printStackTrace(System.err);
            }
        }, "gateway-main");
        thread.setDaemon(false);
        thread.setUncaughtExceptionHandler((t, e) ->
                System.err.println("[desktop] Gateway thread died: " + e));
        thread.start();
        gateway.set(app);

        try {
            PortProbe.waitForTcp(host, webPort, STARTUP_TIMEOUT_SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Gateway not ready on port "
                    + webPort + ": " + e.getMessage(), e);
        }
    }

    /**
     * Terminate the gateway and the AgentServer gracefully. Safe to call
     * multiple times; also safe to call from a JVM shutdown hook.
     */
    public void shutdown() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return;
        }
        // Gateway first: it disconnects from the AgentServer cleanly.
        AppGateway app = gateway.getAndSet(null);
        if (app != null) {
            try {
                app.shutdown();
            } catch (Exception e) {
                System.err.println("[desktop] Gateway shutdown failed: " + e.getMessage());
            }
        }
        ConfigurableApplicationContext ctx = serverContext.getAndSet(null);
        if (ctx != null) {
            try {
                ctx.close();
                // Give Spring a moment to release ports before JVM exit.
                Thread.sleep(500);
            } catch (Exception e) {
                System.err.println("[desktop] AgentServer shutdown failed: " + e.getMessage());
            }
        }
    }

    /** The URL the WebView should load. */
    public String frontendUrl() {
        int port = devMode ? frontendPort : webPort;
        return "http://" + host + ":" + port;
    }

    /**
     * Extract the bundled frontend ({@code /webapp/} on the classpath) to a
     * per-launch temp directory and set {@code WEB_STATIC_DIR} so the gateway's
     * WebChannel serves it. Skips silently when the jar has no bundled frontend.
     */
    private static void extractBundledFrontend() {
        try {
            var classLoader = BackendProcessManager.class.getClassLoader();
            var rootUri = classLoader.getResource("webapp/index.html");
            if (rootUri == null) {
                System.out.println("[desktop] No bundled frontend (webapp/) on classpath; "
                        + "gateway will serve WebSocket only");
                return;
            }
            Path target = Files.createTempDirectory("workswarm-webapp");
            try (var fs = FileSystems.newFileSystem(rootUri.toURI(), Map.of())) {
                Path webappRoot = fs.getPath("webapp");
                try (var walk = Files.walk(webappRoot)) {
                    for (Path source : walk.toList()) {
                        Path relative = webappRoot.relativize(source);
                        Path dest = target.resolve(relative.toString());
                        if (Files.isDirectory(source)) {
                            Files.createDirectories(dest);
                        } else {
                            Files.createDirectories(dest.getParent());
                            Files.copy(source, dest,
                                    StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
            System.setProperty("web.static.dir", target.toString());
            System.out.println("[desktop] Frontend extracted to " + target);
        } catch (Exception e) {
            System.err.println("[desktop] Frontend extraction failed: " + e.getMessage());
        }
    }

    /** Whether the desktop is running in development mode (Vite dev server). */
    public boolean isDevMode() {
        return devMode;
    }

    /**
     * Builder for {@link BackendProcessManager}.
     */
    public static final class Builder {
        private String host = "127.0.0.1";
        private int agentServerPort = 18093;
        private int webPort = 18999;
        private int gatewayPort = 19002;
        private int frontendPort = 5174;
        private boolean devMode = false;

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder agentServerPort(int port) {
            this.agentServerPort = port;
            return this;
        }

        public Builder webPort(int port) {
            this.webPort = port;
            return this;
        }

        public Builder gatewayPort(int port) {
            this.gatewayPort = port;
            return this;
        }

        public Builder frontendPort(int port) {
            this.frontendPort = port;
            return this;
        }

        public Builder devMode(boolean devMode) {
            this.devMode = devMode;
            return this;
        }

        public BackendProcessManager build() {
            return new BackendProcessManager(this);
        }
    }
}
