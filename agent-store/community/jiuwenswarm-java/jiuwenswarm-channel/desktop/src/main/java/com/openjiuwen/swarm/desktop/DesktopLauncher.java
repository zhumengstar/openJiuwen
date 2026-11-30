/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.desktop;

import javafx.application.Application;

/**
 * Entry point for the desktop window shell.
 *
 * <p>Orchestrates the full startup sequence (all in-process, no external
 * jar paths — the packaged exe works wherever it is placed):
 * <ol>
 *   <li>Start the AgentServer (Spring Boot, port 18093) in-process</li>
 *   <li>Wait for port 18093 to accept connections</li>
 *   <li>Start the Gateway (WebChannel port 18999) in-process</li>
 *   <li>Wait for port 18999 to accept connections</li>
 *   <li>Dev mode: start the Vite dev server (port 5174) and wait for it</li>
 *   <li>Launch the JavaFX Application, loading the frontend URL in a WebView</li>
 *   <li>On window close: terminate the backend components</li>
 * </ol>
 *
 * <p>Usage:
 * <pre>{@code
 * java -jar jiuwenswarm-desktop.jar [--dev] [--host=H] [--web-port=P] ...
 * }</pre>
 *
 * @since 0.2.5
 */
public final class DesktopLauncher {

    private DesktopLauncher() {
    }

    public static void main(String[] args) {
        Options opts = Options.parse(args);

        BackendProcessManager manager = new BackendProcessManager.Builder()
                .host(opts.host)
                .agentServerPort(opts.agentServerPort)
                .webPort(opts.webPort)
                .gatewayPort(opts.gatewayPort)
                .frontendPort(opts.frontendPort)
                .devMode(opts.devMode)
                .build();

        // Ensure the backend is cleaned up even on JVM abnormal exit.
        Runtime.getRuntime().addShutdownHook(new Thread(manager::shutdown,
                "desktop-shutdown"));

        try {
            System.out.println("[desktop] Starting AgentServer (port " + opts.agentServerPort + ")...");
            manager.startAgentServer();

            System.out.println("[desktop] Starting Gateway (port " + opts.webPort + ")...");
            manager.startGateway();

            String frontendUrl = manager.frontendUrl();
            System.out.println("[desktop] Launching JavaFX WebView → " + frontendUrl);

            DesktopApp.bindProcessManager(manager);
            Application.launch(DesktopApp.class, "--url=" + frontendUrl);
        } catch (Exception e) {
            System.err.println("[desktop] Startup failed: " + e.getMessage());
            e.printStackTrace(System.err);
            writeErrorLog(e);
            manager.shutdown();
            System.exit(1);
        }
    }

    /**
     * Write the startup failure to a log file in the user workspace, because
     * a jpackage GUI exe has no console and stderr is silently discarded when
     * launched by double-clicking.
     */
    private static void writeErrorLog(Exception e) {
        try {
            java.nio.file.Path dir = errorLogDir();
            if (dir == null) {
                return;
            }
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Path log = dir.resolve("desktop-error.log");
            String entry = "==== " + java.time.LocalDateTime.now() + " ====\n"
                    + "Startup failed: " + e + '\n';
            java.nio.file.Files.writeString(log, entry,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            System.err.println("[desktop] Error details written to " + log);
        } catch (Exception ignored) {
            // Logging must never mask the original failure.
        }
    }

    private static java.nio.file.Path errorLogDir() {
        String dataDir = System.getenv("JIUWENSWARM_JAVA_DATA_DIR");
        if (dataDir != null && !dataDir.isBlank()) {
            return java.nio.file.Path.of(dataDir, "logs");
        }
        String home = System.getProperty("user.home");
        if (home != null) {
            return java.nio.file.Path.of(home, ".jiuwenswarm-java", "logs");
        }
        return null;
    }

    /**
     * Parsed command-line options.
     */
    private static final class Options {
        String host = "127.0.0.1";
        int agentServerPort = 18093;
        int webPort = 18999;
        int gatewayPort = 19002;
        int frontendPort = 5174;
        boolean devMode = false;

        static Options parse(String[] args) {
            Options opts = new Options();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--dev" -> opts.devMode = true;
                    case "--packaged" -> opts.devMode = false;
                    case "--host" -> {
                        if (i + 1 < args.length) {
                            opts.host = args[++i];
                        }
                    }
                    case "--agent-server-port" -> {
                        if (i + 1 < args.length) {
                            opts.agentServerPort = Integer.parseInt(args[++i]);
                        }
                    }
                    case "--web-port" -> {
                        if (i + 1 < args.length) {
                            opts.webPort = Integer.parseInt(args[++i]);
                        }
                    }
                    case "--gateway-port" -> {
                        if (i + 1 < args.length) {
                            opts.gatewayPort = Integer.parseInt(args[++i]);
                        }
                    }
                    case "--frontend-port" -> {
                        if (i + 1 < args.length) {
                            opts.frontendPort = Integer.parseInt(args[++i]);
                        }
                    }
                    case "--help", "-h" -> {
                        printUsage();
                        System.exit(0);
                    }
                    default -> {
                        if (arg.startsWith("--host=")) {
                            opts.host = arg.substring("--host=".length());
                        } else if (arg.startsWith("--agent-server-port=")) {
                            opts.agentServerPort = Integer.parseInt(arg.substring("--agent-server-port=".length()));
                        } else if (arg.startsWith("--web-port=")) {
                            opts.webPort = Integer.parseInt(arg.substring("--web-port=".length()));
                        } else if (arg.startsWith("--gateway-port=")) {
                            opts.gatewayPort = Integer.parseInt(arg.substring("--gateway-port=".length()));
                        } else if (arg.startsWith("--frontend-port=")) {
                            opts.frontendPort = Integer.parseInt(arg.substring("--frontend-port=".length()));
                        } else {
                            System.err.println("[desktop] Unknown argument: " + arg);
                        }
                    }
                }
            }
            return opts;
        }

        private static void printUsage() {
            System.out.println("""
                    jiuwenswarm-desktop — JavaFX WebView window shell

                    Usage: java -jar jiuwenswarm-desktop.jar [options]

                    Options:
                      --dev                    Dev mode (load Vite :5174 instead of gateway :18999)
                      --packaged               Packaged mode (default)
                      --host <HOST>            Bind host (default: 127.0.0.1)
                      --agent-server-port <P>  AgentServer port (default: 18093)
                      --web-port <P>           Gateway WebChannel port (default: 18999)
                      --gateway-port <P>       Gateway server port (default: 19002)
                      --frontend-port <P>      Vite dev server port (default: 5174)
                      -h, --help               Show this help
                    """);
        }
    }
}
