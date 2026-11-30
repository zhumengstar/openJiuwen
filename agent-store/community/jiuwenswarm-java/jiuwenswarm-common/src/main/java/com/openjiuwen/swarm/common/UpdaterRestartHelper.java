package com.openjiuwen.swarm.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone restart helper — waits for the parent process to exit, then
 * relaunches the application (and optionally the web process).
 *
 * <p>Mirrors {@code jiuwenswarm/common/updater_restart_helper.py}.
 *
 * <p>In Python, this module uses {@code subprocess.Popen} with
 * {@code DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW}
 * creation flags on Windows, and {@code start_new_session=True} on Unix.
 * In Java, {@link ProcessBuilder} does not expose Windows creation flags directly.
 * We use {@link ProcessBuilder#redirectOutput} and {@link ProcessBuilder#redirectError}
 * to {@code DISCARD} to suppress the child's output, and on Windows we set the
 * {@code JIUWENSWARM_DETACHED} environment variable so a potential native launcher
 * can pick it up. The actual process detachment relies on the JVM's default
 * behavior (the child process inherits the console but output is discarded).
 */
public final class UpdaterRestartHelper {

    private static final Logger log = LoggerFactory.getLogger(UpdaterRestartHelper.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    private UpdaterRestartHelper() {
    }

    // ────────────────────────── TCP port helpers ──────────────────────────

    /**
     * Wait for a TCP port to be connectable.
     *
     * @param host    the host to probe
     * @param port    the port to probe
     * @param timeout the timeout in seconds
     * @return {@code true} when the port becomes connectable
     */
    public static boolean waitForPort(String host, int port, double timeout) {
        long deadline = System.currentTimeMillis() + (long) (timeout * 1000);
        while (System.currentTimeMillis() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1000);
                return true;
            } catch (IOException e) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Wait for a TCP port to be released (no longer connectable).
     *
     * @param host    the host to probe
     * @param port    the port to probe
     * @param timeout the timeout in seconds
     * @return {@code true} when the port is released
     */
    public static boolean waitForPortRelease(String host, int port, double timeout) {
        long deadline = System.currentTimeMillis() + (long) (timeout * 1000);
        while (System.currentTimeMillis() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 500);
                // Still connectable — wait and retry
                Thread.sleep(500);
            } catch (IOException e) {
                // Not connectable — port is released
                return true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * Wait for a process (by PID) to exit.
     *
     * @param pid     the process ID
     * @param timeout the timeout in seconds
     * @return {@code true} when the process exits within the timeout
     */
    public static boolean waitForPidExit(long pid, double timeout) {
        long deadline = System.currentTimeMillis() + (long) (timeout * 1000);
        while (System.currentTimeMillis() < deadline) {
            if (!ProcessHandle.of(pid).isPresent()) {
                return true;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    // ────────────────────────── Main entry point ──────────────────────────

    /**
     * Main entry point for the restart helper.
     *
     * @param args command-line arguments: {@code --restart-json <path> --parent-pid <pid>}
     */
    public static void main(String[] args) {
        String restartJsonPath = null;
        long parentPid = 0;

        for (int i = 0; i < args.length; i++) {
            if ("--restart-json".equals(args[i]) && i + 1 < args.length) {
                restartJsonPath = args[++i];
            } else if ("--parent-pid".equals(args[i]) && i + 1 < args.length) {
                parentPid = Long.parseLong(args[++i]);
            }
        }

        if (restartJsonPath == null || restartJsonPath.isBlank()) {
            log.error("Missing --restart-json argument");
            System.exit(1);
        }
        if (parentPid <= 0) {
            log.error("Missing --parent-pid argument");
            System.exit(1);
        }

        // Wait for parent process to exit
        if (!waitForPidExit(parentPid, 60.0)) {
            log.error("Parent process {} did not exit within 60s", parentPid);
            System.exit(1);
        }

        Path jsonPath = Path.of(restartJsonPath);
        if (!Files.isRegularFile(jsonPath)) {
            log.error("Restart JSON not found: {}", jsonPath);
            System.exit(1);
        }

        Map<String, Object> data;
        try {
            data = mapper.readValue(Files.readString(jsonPath, StandardCharsets.UTF_8), Map.class);
        } catch (Exception e) {
            log.error("Failed to read restart JSON: {}", e.getMessage());
            System.exit(1);
            return;
        }

        @SuppressWarnings("unchecked")
        List<String> argv = (List<String>) data.getOrDefault("argv", List.of());
        @SuppressWarnings("unchecked")
        Map<String, String> envData = (Map<String, String>) data.get("env");
        String cwd = data.get("cwd") != null ? String.valueOf(data.get("cwd")) : null;
        @SuppressWarnings("unchecked")
        List<String> webArgv = (List<String>) data.get("web_argv");
        Object webPidObj = data.get("web_pid");
        long webPid = webPidObj instanceof Number n ? n.longValue() : 0;
        int gatewayPort = data.get("gateway_port") instanceof Number gn ? gn.intValue() : 18999;
        int frontendPort = data.get("frontend_port") instanceof Number fn ? fn.intValue() : 5174;

        if (argv.isEmpty()) {
            log.error("No argv in restart JSON");
            System.exit(1);
        }

        // Kill the old web process if present
        if (webPid > 0) {
            ProcessHandle.of(webPid).ifPresent(handle -> {
                try {
                    handle.destroyForcibly();
                    log.info("Killed web process {}", webPid);
                } catch (Exception e) {
                    log.warn("Failed to kill web process {}: {}", webPid, e.getMessage());
                }
            });
        }

        // Wait for ports to be released
        waitForPortRelease("127.0.0.1", gatewayPort, 15.0);
        if (frontendPort != gatewayPort) {
            waitForPortRelease("127.0.0.1", frontendPort, 15.0);
        }

        // Launch the main process
        launchProcess(argv, envData, cwd);

        // If there's a separate web process, wait for gateway port then launch it
        if (webArgv != null && !webArgv.isEmpty()) {
            waitForPort("127.0.0.1", gatewayPort, 30.0);
            launchProcess(webArgv, envData, cwd);
        }

        // Clean up the restart JSON
        try {
            Files.deleteIfExists(jsonPath);
        } catch (IOException e) {
            // best-effort
        }
    }

    /**
     * Launch a process in the background with output discarded.
     *
     * @param argv    the command and arguments
     * @param envData optional environment variables
     * @param cwd     optional working directory
     */
    private static void launchProcess(List<String> argv, Map<String, String> envData, String cwd) {
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.redirectInput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);

        if (envData != null) {
            // Preserve Java system properties, then overlay the restart env
            pb.environment().putAll(envData);
        }
        // Signal to potential native launchers that this should be detached
        pb.environment().put("JIUWENSWARM_DETACHED", "1");

        if (cwd != null && !cwd.isBlank()) {
            pb.directory(Path.of(cwd).toFile());
        }

        try {
            Process process = pb.start();
            log.info("Launched process: pid={} cmd={}", process.pid(), String.join(" ", argv));
        } catch (IOException e) {
            log.error("Failed to launch process: {}", e.getMessage());
        }
    }

    /**
     * Return the Windows process creation flags for a detached background process.
     * Combines {@code DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW}.
     * Mirrors Python {@code _background_flags}.
     *
     * <p>Java's {@link ProcessBuilder} does not expose these flags directly; the
     * value is provided for callers that shell out to a native process (e.g. via
     * {@code cmd /c start}) and need to pass the numeric flags.
     *
     * @return the combined process creation flags bitmask (Windows-only; on
     *         other platforms returns {@code 0})
     */
    public static int backgroundFlags() {
        String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (!osName.contains("win")) {
            return 0;
        }
        // DETACHED_PROCESS = 0x00000008
        // CREATE_NEW_PROCESS_GROUP = 0x00000200
        // CREATE_NO_WINDOW = 0x08000000
        return 0x00000008 | 0x00000200 | 0x08000000;
    }
}
