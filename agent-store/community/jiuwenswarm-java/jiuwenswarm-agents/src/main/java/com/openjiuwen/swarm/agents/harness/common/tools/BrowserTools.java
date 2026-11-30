/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Result;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Browser MCP integration helpers for JiuWenSwarm.
 *
 * <p>Java port of {@code jiuwenswarm/agents/harness/common/tools/browser_tools.py}.
 *
 * <p>Per the translation contract, the {@code browser-move} Python runtime and the
 * Playwright client are <strong>not</strong> ported. Every helper that would spawn,
 * patch or otherwise drive that runtime is implemented as a <em>stub</em> that logs a
 * warning and returns a safe default (typically an error JSON map). The public,
 * runtime-independent helpers (env parsing, URL building, port probing, MCP config
 * construction, registration orchestration) are fully translated.
 *
 * @since 0.2.5
 */
public final class BrowserTools {

    private static final Logger LOGGER = LoggerFactory.getLogger(BrowserTools.class);

    private static final String BROWSER_MCP_DEFAULT_ID = "playwright_runtime_wrapper";
    private static final String BROWSER_MCP_DEFAULT_NAME = "playwright-runtime-wrapper";

    private static final Set<String> SUPPORTED_CLIENT_TYPES =
            Set.of("stdio", "sse", "streamable-http", "streamable_http", "http");

    private static final String AUTO_SSE_FALLBACK = "BROWSER_RUNTIME_MCP_AUTO_SSE_FALLBACK";
    private static final String AUTO_RUNTIME_HOST = "BROWSER_RUNTIME_MCP_HOST";
    private static final String AUTO_RUNTIME_PORT = "BROWSER_RUNTIME_MCP_PORT";
    private static final String AUTO_RUNTIME_PATH = "BROWSER_RUNTIME_MCP_PATH";
    private static final String AUTO_SSE_HOST = "BROWSER_RUNTIME_MCP_SSE_HOST";
    private static final String AUTO_SSE_PORT = "BROWSER_RUNTIME_MCP_SSE_PORT";
    private static final String AUTO_SSE_PATH = "BROWSER_RUNTIME_MCP_SSE_PATH";

    private static final Set<String> PROXY_BLOCKLIST =
            Set.of("http://127.0.0.1:9", "http://localhost:9");

    private static final String BROWSER_RUNTIME_STDOUT_LOG = "browser_runtime_stdout.log";
    private static final String BROWSER_RUNTIME_STDERR_LOG = "browser_runtime_stderr.log";

    /** Mirror of the Python module-level {@code _BROWSER_RUNTIME_PROCESS} handle (stub: not spawned). */
    private static volatile Process browserRuntimeProcess;
    /** Mirror of the Python module-level {@code _BROWSER_RUNTIME_SERVER_URL} value. */
    private static volatile String browserRuntimeServerUrl;
    /** Mirror of {@code _browser_runtime_stdout_handle} (stub: never opened). */
    private static volatile java.io.Writer browserRuntimeStdoutHandle;
    /** Mirror of {@code _browser_runtime_stderr_handle} (stub: never opened). */
    private static volatile java.io.Writer browserRuntimeStderrHandle;
    /** Mirror of {@code _BROWSER_MOVE_CLIENT_PATCHED}. */
    private static volatile boolean browserMoveClientPatched = false;

    private BrowserTools() {
    }

    // ------------------------------------------------------------------
    // Log path helpers
    // ------------------------------------------------------------------

    /**
     * Resolve the browser-runtime stdout/stderr log file paths under the logs dir,
     * creating the directory tree if needed.
     *
     * @return a two-element array {@code [stdoutPath, stderrPath]}
     */
    private static Path[] browserRuntimeLogPaths() {
        Path logsDir = Paths.getLogsDir();
        try {
            Files.createDirectories(logsDir);
        } catch (IOException e) {
            LOGGER.warn("Failed to create logs dir {}: {}", logsDir, e.getMessage());
        }
        return new Path[] {logsDir.resolve(BROWSER_RUNTIME_STDOUT_LOG),
                logsDir.resolve(BROWSER_RUNTIME_STDERR_LOG)};
    }

    /**
     * Close any lingering browser-runtime log writer handles, swallowing errors.
     */
    private static void closeBrowserRuntimeLogHandles() {
        java.io.Writer[] handles = new java.io.Writer[] {browserRuntimeStdoutHandle,
                browserRuntimeStderrHandle};
        for (java.io.Writer handle : handles) {
            if (handle == null) {
                continue;
            }
            try {
                handle.close();
            } catch (Exception e) {
                // best-effort close
            }
        }
        browserRuntimeStdoutHandle = null;
        browserRuntimeStderrHandle = null;
    }

    // ------------------------------------------------------------------
    // Env / parsing helpers
    // ------------------------------------------------------------------

    /**
     * Parse a truthy environment variable.
     *
     * @param name    env var name
     * @param defaultVal fallback when unset/blank
     * @return parsed boolean
     */
    private static boolean envBool(String name, boolean defaultVal) {
        String value = System.getenv(name);
        if (value == null) {
            return defaultVal;
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return defaultVal;
        }
        return Set.of("1", "true", "yes", "on").contains(trimmed);
    }

    /**
     * Parse a raw command-line argument string into a list.
     *
     * <p>Accepts JSON array literals; otherwise splits on whitespace (shlex-style
     * splitting is intentionally simplified for the Java port).
     *
     * @param raw raw argument string
     * @return parsed list (never {@code null})
     */
    private static List<String> parseArgs(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return new ArrayList<>();
        }
        if (value.startsWith("[")) {
            try {
                List<?> parsed = Json.MAPPER.readValue(value, List.class);
                List<String> result = new ArrayList<>(parsed.size());
                for (Object x : parsed) {
                    result.add(String.valueOf(x));
                }
                return result;
            } catch (Exception e) {
                // fall through to whitespace split
            }
        }
        // Simplified shlex replacement: tokenize on whitespace.
        String[] parts = value.split("\\s+");
        return new ArrayList<>(Arrays.asList(parts));
    }

    /**
     * Best-effort resolution of the repository root.
     *
     * <p>Python resolves this from {@code __file__}; in the Java port we anchor on
     * the JVM {@code user.dir} system property so it works from both IDE and CLI.
     *
     * @return the resolved repo root path
     */
    private static Path repoRoot() {
        String userDir = System.getProperty("user.dir");
        if (userDir != null && !userDir.isBlank()) {
            return java.nio.file.Paths.get(userDir).toAbsolutePath();
        }
        return java.nio.file.Paths.get(".").toAbsolutePath();
    }

    /**
     * Path to the browser-move runtime server script (Python; not ported).
     *
     * @return the script path under the repo root
     */
    private static Path browserMoveServerScript() {
        return repoRoot().resolve("jiuwenswarm").resolve("agentserver").resolve("tools")
                .resolve("browser-move").resolve("src").resolve("playwright_runtime_mcp_server.py");
    }

    /**
     * Path to the browser-move runtime source root (Python; not ported).
     *
     * @return the source root path under the repo root
     */
    private static Path browserMoveSrcRoot() {
        return repoRoot().resolve("jiuwenswarm").resolve("agentserver").resolve("tools")
                .resolve("browser-move").resolve("src");
    }

    /**
     * Normalize a client-type string.
     *
     * @param clientType raw client type
     * @return normalized client type ({@code http}/{@code streamable_http} -> {@code streamable-http})
     */
    private static String normalizeClientType(String clientType) {
        String value = clientType == null ? "" : clientType.trim().toLowerCase(Locale.ROOT);
        if ("http".equals(value) || "streamable_http".equals(value)) {
            return "streamable-http";
        }
        return value;
    }

    // ------------------------------------------------------------------
    // browser-move client patch (STUB: runtime not ported)
    // ------------------------------------------------------------------

    /**
     * Apply the browser-move client monkey-patch.
     *
     * <p>In Python this dynamically loads the browser-move stdio/sse/streamable-http
     * clients and patches {@code ToolMgr._create_client}. The browser-move runtime is
     * <strong>not</strong> ported to Java, so this is a no-op stub that records the
     * patched flag so callers behave as if patching succeeded without side effects.
     */
    private static void ensureBrowserMoveClientPatch() {
        // TODO: browser-move runtime is not translated to Java; patching is a no-op.
        if (browserMoveClientPatched) {
            return;
        }
        Path srcRoot = browserMoveSrcRoot();
        if (!Files.exists(srcRoot)) {
            LOGGER.warn("browser runtime src root not found (browser-move not ported): {}",
                    srcRoot);
        }
        browserMoveClientPatched = true;
    }

    // ------------------------------------------------------------------
    // Subprocess env construction
    // ------------------------------------------------------------------

    /**
     * Build the environment map for the browser-runtime child process.
     *
     * <p>Mirrors {@code _build_browser_runtime_subprocess_env}: keep the full system
     * env, pass through a known allow-list of keys, promote the project {@code API_*}
     * values into the openrouter/openai slots when applicable, and drop clearly
     * invalid deny-proxy values.
     *
     * @return the assembled environment map
     */
    private static Map<String, String> buildBrowserRuntimeSubprocessEnv() {
        Map<String, String> env = new LinkedHashMap<>(System.getenv());

        List<String> passthroughKeys = Arrays.asList(
                "MODEL_NAME", "MODEL_PROVIDER", "API_KEY", "API_BASE",
                "OPENROUTER_API_KEY", "OPENROUTER_BASE_URL",
                "OPENAI_API_KEY", "OPENAI_BASE_URL",
                "PLAYWRIGHT_MCP_COMMAND", "PLAYWRIGHT_MCP_ARGS",
                "PLAYWRIGHT_CDP_URL", "PLAYWRIGHT_CDP_HEADERS",
                "PLAYWRIGHT_MCP_CDP_ENDPOINT", "PLAYWRIGHT_MCP_CDP_TIMEOUT",
                "PLAYWRIGHT_MCP_BROWSER", "PLAYWRIGHT_MCP_DEVICE",
                "PLAYWRIGHT_BROWSERS_PATH", "PLAYWRIGHT_TOOL_TIMEOUT_S",
                "BROWSER_TIMEOUT_S", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY");
        for (String key : passthroughKeys) {
            String value = System.getenv(key);
            if (value != null && !value.isEmpty()) {
                env.put(key, value);
            }
        }

        String apiKey = System.getenv("API_KEY");
        apiKey = apiKey == null ? "" : apiKey.trim();
        String apiBase = System.getenv("API_BASE");
        apiBase = apiBase == null ? "" : apiBase.trim();
        String modelProvider = System.getenv("MODEL_PROVIDER");
        modelProvider = modelProvider == null ? "" : modelProvider.trim().toLowerCase(Locale.ROOT);

        // Pass this project's API_* to the browser runtime.
        if (!apiKey.isEmpty() && !env.containsKey("OPENROUTER_API_KEY") && apiBase.contains("openrouter.ai")) {
            env.put("OPENROUTER_API_KEY", apiKey);
        }
        if (!apiBase.isEmpty() && !env.containsKey("OPENROUTER_BASE_URL") && apiBase.contains("openrouter.ai")) {
            env.put("OPENROUTER_BASE_URL", apiBase);
        }
        if (!apiKey.isEmpty() && !env.containsKey("OPENAI_API_KEY") && !apiBase.contains("openrouter.ai")) {
            env.put("OPENAI_API_KEY", apiKey);
        }
        if (!apiBase.isEmpty() && !env.containsKey("OPENAI_BASE_URL") && !apiBase.contains("openrouter.ai")) {
            env.put("OPENAI_BASE_URL", apiBase);
        }

        if ("openrouter".equals(modelProvider)) {
            env.put("MODEL_PROVIDER", "openrouter");
        } else if ("openai".equals(modelProvider) || "siliconflow".equals(modelProvider)) {
            env.put("MODEL_PROVIDER", modelProvider);
        }

        // Remove clearly invalid deny-proxy values that can break child processes.
        for (String proxyKey : Arrays.asList("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY")) {
            String proxyVal = env.getOrDefault(proxyKey, "").trim().toLowerCase(Locale.ROOT);
            if (PROXY_BLOCKLIST.contains(proxyVal)) {
                env.remove(proxyKey);
            }
        }

        return env;
    }

    // ------------------------------------------------------------------
    // URL / host / port helpers
    // ------------------------------------------------------------------

    private static String runtimeHost() {
        String value = System.getenv(AUTO_RUNTIME_HOST);
        if (value == null || value.trim().isEmpty()) {
            value = System.getenv(AUTO_SSE_HOST);
        }
        if (value == null || value.trim().isEmpty()) {
            return "127.0.0.1";
        }
        return value.trim();
    }

    private static String runtimePort() {
        String value = System.getenv(AUTO_RUNTIME_PORT);
        if (value == null || value.trim().isEmpty()) {
            value = System.getenv(AUTO_SSE_PORT);
        }
        if (value == null || value.trim().isEmpty()) {
            return "8940";
        }
        return value.trim();
    }

    private static String runtimePath(String transport) {
        String envPath = System.getenv(AUTO_RUNTIME_PATH);
        if ((envPath == null || envPath.trim().isEmpty()) && "sse".equals(transport)) {
            envPath = System.getenv(AUTO_SSE_PATH);
        }
        String defaultPath = "streamable-http".equals(normalizeClientType(transport)) ? "/mcp" : "/sse";
        String path = (envPath == null || envPath.trim().isEmpty()) ? defaultPath : envPath.trim();
        if (path.isEmpty()) {
            path = defaultPath;
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        return path;
    }

    private static String buildServerUrl(String transport) {
        String host = runtimeHost();
        String port = runtimePort();
        String path = runtimePath(transport);
        return "http://" + host + ":" + port + path;
    }

    /**
     * Return {@code true} when the given host/port can be bound.
     */
    private static boolean isPortAvailable(String host, int port) {
        try (ServerSocket sock = new ServerSocket()) {
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(host, port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Pick the first available port, preferring {@code preferredPort} then scanning
     * the next {@code maxAttempts} ports.
     */
    private static int pickAvailablePort(String host, int preferredPort, int maxAttempts) {
        if (preferredPort > 0 && isPortAvailable(host, preferredPort)) {
            return preferredPort;
        }
        for (int port = preferredPort + 1; port <= preferredPort + maxAttempts; port++) {
            if (isPortAvailable(host, port)) {
                return port;
            }
        }
        throw new RuntimeException("No available port for browser runtime SSE server.");
    }

    /**
     * Block until {@code host:port} accepts a TCP connection, or throw after
     * {@code timeoutS} seconds.
     */
    private static void waitPortOpen(String host, int port, double timeoutS) {
        double deadline = System.currentTimeMillis() / 1000.0 + timeoutS;
        while (System.currentTimeMillis() / 1000.0 < deadline) {
            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress(host, port), 800);
                return;
            } catch (IOException e) {
                // keep polling
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for port " + port, ie);
            }
        }
        throw new RuntimeException("SSE server did not start in time: " + host + ":" + port);
    }

    // ------------------------------------------------------------------
    // Local server lifecycle (STUB: browser-move runtime not ported)
    // ------------------------------------------------------------------

    /**
     * Start the local browser-runtime subprocess.
     *
     * <p>The browser-move Python runtime is not ported to Java, so this is a stub that
     * logs a warning and throws so callers fall back to their error paths. The log
     * handle bookkeeping is preserved for parity.
     *
     * @param transport normalized transport (sse or streamable-http)
     * @param host      bind host
     * @param port      bind port
     * @param path      URL path
     * @return the server URL (never returns normally in the stub)
     */
    private static String startLocalServer(String transport, String host, int port, String path) {
        String normalized = normalizeClientType(transport);
        if (!"sse".equals(normalized) && !"streamable-http".equals(normalized)) {
            throw new IllegalArgumentException("Unsupported auto-start transport: " + transport);
        }

        Path serverScript = browserMoveServerScript();
        if (!Files.exists(serverScript)) {
            throw new RuntimeException(
                    "browser runtime server script not found (browser-move not ported): " + serverScript);
        }

        String command = System.getenv("BROWSER_RUNTIME_MCP_COMMAND");
        command = (command == null || command.trim().isEmpty()) ? "python" : command.trim();
        Map<String, String> env = buildBrowserRuntimeSubprocessEnv();

        List<String> cmd = new ArrayList<>(Arrays.asList(
                command, serverScript.toString(),
                "--transport", normalized,
                "--host", host,
                "--port", String.valueOf(port),
                "--path", path,
                "--no-banner"));

        Path[] logPaths = browserRuntimeLogPaths();
        closeBrowserRuntimeLogHandles();
        java.io.Writer stdoutHandle;
        java.io.Writer stderrHandle;
        try {
            stdoutHandle = Files.newBufferedWriter(logPaths[0], StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            stderrHandle = Files.newBufferedWriter(logPaths[1], StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new RuntimeException("Failed to open browser runtime log handles", e);
        }

        // TODO: browser-move runtime is not translated to Java; cannot spawn the
        // Python playwright_runtime_mcp_server.py subprocess from here. The stub
        // logs a warning and surfaces a runtime error so the registration path
        // falls back to the remote-config / failure branches.
        LOGGER.warn("browser-move runtime is not ported to Java; cannot start local server {}://{}:{}{}",
                normalized, host, port, path);
        try {
            stdoutHandle.close();
            stderrHandle.close();
        } catch (IOException e) {
            // best-effort
        }
        throw new RuntimeException(
                "browser not available: browser-move runtime is not translated to Java");
    }

    /**
     * Parse a browser-runtime server URL into {@code [host, port, path]}.
     *
     * @param serverUrl the server URL
     * @return a three-element array {@code [host, port, path]}
     */
    private static Object[] parseLocalServerUrl(String serverUrl) {
        URI parsed;
        try {
            parsed = new URI(serverUrl);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid browser runtime server URL: " + serverUrl, e);
        }
        String scheme = parsed.getScheme();
        String host = parsed.getHost();
        int port = parsed.getPort();
        if (scheme == null || (!"http".equals(scheme) && !"https".equals(scheme))
                || host == null || host.isEmpty() || port < 0) {
            throw new IllegalArgumentException("Invalid browser runtime server URL: " + serverUrl);
        }
        String parsedPath = parsed.getPath();
        if (parsedPath == null || parsedPath.isEmpty()) {
            parsedPath = "/mcp";
        }
        return new Object[] {host, port, parsedPath};
    }

    /**
     * Stop the local browser-runtime server (stub: nothing was ever spawned).
     */
    public static void stopLocalBrowserRuntimeServer() {
        Process proc = browserRuntimeProcess;
        browserRuntimeProcess = null;
        browserRuntimeServerUrl = null;

        if (proc == null || proc.isAlive()) {
            // Stub: nothing to terminate. Still close any handles.
            closeBrowserRuntimeLogHandles();
            return;
        }
        proc.destroy();
        try {
            if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeBrowserRuntimeLogHandles();
        }
    }

    /**
     * Restart the local browser-runtime server (stub).
     *
     * @return the new server URL, or {@code null} when there was no local server to restart
     */
    public static String restartLocalBrowserRuntimeServer() {
        String clientType = System.getenv("BROWSER_RUNTIME_MCP_CLIENT_TYPE");
        String transport = normalizeClientType(
                (clientType == null || clientType.isEmpty()) ? "streamable-http" : clientType);
        String currentUrl = browserRuntimeServerUrl;
        Process currentProc = browserRuntimeProcess;

        if (!"sse".equals(transport) && !"streamable-http".equals(transport)) {
            stopLocalBrowserRuntimeServer();
            return null;
        }

        String host = runtimeHost();
        String path = runtimePath(transport);
        int preferredPort = Integer.parseInt(runtimePort());
        if (currentUrl != null) {
            Object[] parsed = parseLocalServerUrl(currentUrl);
            host = (String) parsed[0];
            preferredPort = (Integer) parsed[1];
            path = (String) parsed[2];
        }

        boolean hadLocalServer = currentUrl != null
                || (currentProc != null && currentProc.isAlive());
        stopLocalBrowserRuntimeServer();

        if (!hadLocalServer) {
            return null;
        }

        // Port may remain in TIME_WAIT after process exit; retry until released.
        double deadline = System.currentTimeMillis() / 1000.0 + 10.0;
        while (System.currentTimeMillis() / 1000.0 < deadline) {
            if (isPortAvailable(host, preferredPort)) {
                return startLocalServer(transport, host, preferredPort, path);
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while restarting browser runtime", e);
            }
        }
        throw new RuntimeException(
                "Browser runtime port is still occupied after shutdown: " + host + ":" + preferredPort);
    }

    /**
     * Ensure a local browser-runtime server is started for the given transport.
     *
     * @param transport transport type
     * @return the server URL
     */
    private static String ensureLocalServerStarted(String transport) {
        String normalized = normalizeClientType(transport);
        if (!"sse".equals(normalized) && !"streamable-http".equals(normalized)) {
            throw new IllegalArgumentException("Unsupported auto-start transport: " + transport);
        }
        if (browserRuntimeProcess != null && browserRuntimeProcess.isAlive()
                && browserRuntimeServerUrl != null) {
            return browserRuntimeServerUrl;
        }

        String host = runtimeHost();
        int preferredPort = Integer.parseInt(runtimePort());
        String path = runtimePath(normalized);
        int port = pickAvailablePort(host, preferredPort, 25);
        return startLocalServer(normalized, host, port, path);
    }

    // ------------------------------------------------------------------
    // MCP config builders
    // ------------------------------------------------------------------

    private static McpServerConfig buildSseFallbackConfig(McpServerConfig baseCfg, String serverUrl) {
        return McpServerConfig.builder()
                .serverId(baseCfg.getServerId() + "_sse")
                .serverName(baseCfg.getServerName())
                .serverPath(serverUrl != null ? serverUrl : buildServerUrl("sse"))
                .clientType("sse")
                .build();
    }

    private static McpServerConfig buildSseRetryConfig(McpServerConfig baseCfg, String serverUrl) {
        return McpServerConfig.builder()
                .serverId(baseCfg.getServerId())
                .serverName(baseCfg.getServerName())
                .serverPath(serverUrl)
                .clientType("sse")
                .build();
    }

    private static McpServerConfig buildStreamableHttpConfig(McpServerConfig baseCfg, String serverUrl) {
        return McpServerConfig.builder()
                .serverId(baseCfg.getServerId())
                .serverName(baseCfg.getServerName())
                .serverPath(serverUrl != null ? serverUrl : buildServerUrl("streamable-http"))
                .clientType("streamable-http")
                .build();
    }

    // ------------------------------------------------------------------
    // Result introspection
    // ------------------------------------------------------------------

    /**
     * Mirror of {@code _result_is_ok}: a {@code null} result is ok; otherwise defer to
     * the {@link Result} sealed-interface {@code isOk()} method.
     */
    private static boolean resultIsOk(Object result) {
        if (result == null) {
            return true;
        }
        if (result instanceof Result) {
            try {
                return ((Result<?>) result).isOk();
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Mirror of {@code _result_error_text}: pull an error message out of a {@link Result}
     * or fall back to {@code toString()}.
     */
    private static String resultErrorText(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof Result) {
            Object err = ((Result<?>) result).getError();
            if (err instanceof Exception exception) {
                if (exception.getMessage() != null) {
                    return exception.getMessage();
                }
                return exception.toString();
            }
            if (err != null) {
                return String.valueOf(err);
            }
        }
        return String.valueOf(result);
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Build MCP server config for browser runtime wrapper.
     *
     * <p>Env flags:
     * <ul>
     *   <li>{@code BROWSER_RUNTIME_MCP_ENABLED}: 1/0</li>
     *   <li>{@code BROWSER_RUNTIME_MCP_CLIENT_TYPE}: stdio|sse|streamable-http</li>
     *   <li>{@code BROWSER_RUNTIME_MCP_SERVER_PATH}: remote MCP endpoint URL</li>
     *   <li>{@code BROWSER_RUNTIME_MCP_COMMAND} / {@code BROWSER_RUNTIME_MCP_ARGS}: stdio command override</li>
     * </ul>
     *
     * @return the config, or {@code null} when the runtime is disabled
     */
    public static McpServerConfig buildBrowserRuntimeMcpConfig() {
        if (!envBool("BROWSER_RUNTIME_MCP_ENABLED", false)) {
            return null;
        }

        String serverIdRaw = System.getenv("BROWSER_RUNTIME_MCP_SERVER_ID");
        String serverId = (serverIdRaw == null || serverIdRaw.trim().isEmpty())
                ? BROWSER_MCP_DEFAULT_ID : serverIdRaw.trim();
        String serverNameRaw = System.getenv("BROWSER_RUNTIME_MCP_SERVER_NAME");
        String serverName = (serverNameRaw == null || serverNameRaw.trim().isEmpty())
                ? BROWSER_MCP_DEFAULT_NAME : serverNameRaw.trim();
        String clientTypeRaw = System.getenv("BROWSER_RUNTIME_MCP_CLIENT_TYPE");
        String clientType = normalizeClientType(
                (clientTypeRaw == null || clientTypeRaw.isEmpty()) ? "streamable-http" : clientTypeRaw);

        if (!SUPPORTED_CLIENT_TYPES.contains(clientType)) {
            throw new IllegalArgumentException(
                    "BROWSER_RUNTIME_MCP_CLIENT_TYPE must be one of stdio|sse|streamable-http.");
        }

        if ("sse".equals(clientType)) {
            String serverPathRaw = System.getenv("BROWSER_RUNTIME_MCP_SERVER_PATH");
            String serverPath = (serverPathRaw == null || serverPathRaw.trim().isEmpty())
                    ? buildServerUrl("sse") : serverPathRaw.trim();
            return McpServerConfig.builder()
                    .serverId(serverId)
                    .serverName(serverName)
                    .serverPath(serverPath)
                    .clientType("sse")
                    .build();
        }

        if ("streamable-http".equals(clientType)) {
            String serverPathRaw = System.getenv("BROWSER_RUNTIME_MCP_SERVER_PATH");
            String serverPath = (serverPathRaw == null || serverPathRaw.trim().isEmpty())
                    ? buildServerUrl("streamable-http") : serverPathRaw.trim();
            return McpServerConfig.builder()
                    .serverId(serverId)
                    .serverName(serverName)
                    .serverPath(serverPath)
                    .clientType("streamable-http")
                    .build();
        }

        // stdio mode: auto-spawn browser runtime MCP server process.
        Path serverScript = browserMoveServerScript();
        if (!Files.exists(serverScript)) {
            throw new RuntimeException(
                    "browser runtime server script not found (browser-move not ported): " + serverScript);
        }

        String commandRaw = System.getenv("BROWSER_RUNTIME_MCP_COMMAND");
        String command = (commandRaw == null || commandRaw.trim().isEmpty())
                ? "python" : commandRaw.trim();
        String argsRaw = System.getenv("BROWSER_RUNTIME_MCP_ARGS");
        List<String> args;
        if (argsRaw != null && !argsRaw.trim().isEmpty()) {
            args = parseArgs(argsRaw);
        } else {
            args = new ArrayList<>(Arrays.asList(
                    serverScript.toString(), "--transport", "stdio", "--no-banner",
                    "--log-level", "ERROR"));
        }

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("command", command);
        params.put("args", args);
        params.put("cwd", repoRoot().toString());

        String timeoutRaw = System.getenv("BROWSER_RUNTIME_MCP_TIMEOUT_S");
        String timeoutStr = (timeoutRaw == null || timeoutRaw.trim().isEmpty()) ? "300" : timeoutRaw.trim();
        try {
            int timeoutS = Integer.parseInt(timeoutStr);
            if (timeoutS > 0) {
                params.put("timeout_s", timeoutS);
            }
        } catch (NumberFormatException e) {
            // ignore invalid timeout
        }

        Map<String, String> subprocessEnv = buildBrowserRuntimeSubprocessEnv();
        if (!subprocessEnv.isEmpty()) {
            params.put("env", subprocessEnv);
        }

        String serverPathRaw = System.getenv("BROWSER_RUNTIME_MCP_SERVER_PATH");
        String serverPath = (serverPathRaw == null || serverPathRaw.trim().isEmpty())
                ? "stdio://playwright-runtime-wrapper" : serverPathRaw.trim();
        return McpServerConfig.builder()
                .serverId(serverId)
                .serverName(serverName)
                .serverPath(serverPath)
                .clientType("stdio")
                .params(params)
                .build();
    }

    /**
     * Register browser runtime MCP server and add to agent abilities.
     *
     * <p>Java port of {@code register_browser_runtime_mcp_server}. The Python original
     * is {@code async}; here it is a plain synchronous method. Because the
     * browser-move runtime is not ported, the local-server auto-start branches will
     * surface a {@code browser not available} error, which is caught and folded into
     * the final failure message exactly as Python folds its exceptions.
     *
     * @param agent the agent whose ability manager should record the config
     * @param tag   resource tag (defaults to {@code agent.main})
     * @return {@code true} on successful registration, throws on failure
     */
    public static boolean registerBrowserRuntimeMcpServer(Object agent, String tag) {
        String resolvedTag = (tag == null || tag.isEmpty()) ? "agent.main" : tag;
        ensureBrowserMoveClientPatch();
        McpServerConfig cfg = buildBrowserRuntimeMcpConfig();
        if (cfg == null) {
            return false;
        }

        // Register a single config; returns [ok, errorMessage].
        // Mirrors the Python nested _register_once closure.
        java.util.function.Function<McpServerConfig, String[]> registerOnce = targetCfg -> {
            List<? extends Result<String>> results =
                    Runner.resourceMgr().addMcpServer(targetCfg, resolvedTag, null);
            boolean ok = true;
            for (Result<String> result : results) {
                if (!resultIsOk(result)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                addAbilityToAgent(agent, targetCfg);
                return new String[] {"true", ""};
            }
            StringBuilder errorText = new StringBuilder();
            for (Result<String> result : results) {
                String text = resultErrorText(result);
                if (!text.isEmpty()) {
                    if (errorText.length() > 0) {
                        errorText.append(" | ");
                    }
                    errorText.append(text);
                }
            }
            String joined = errorText.toString();
            if (joined.toLowerCase(Locale.ROOT).contains("already exist")) {
                addAbilityToAgent(agent, targetCfg);
                return new String[] {"true", joined};
            }
            return new String[] {"false", joined};
        };

        String sseErr;
        // Prefer SSE first when stdio fallback is enabled to avoid JSON-RPC
        // corruption from stdout logs in child processes.
        if ("stdio".equals(cfg.getClientType()) && envBool(AUTO_SSE_FALLBACK, true)) {
            McpServerConfig sseCfg = buildSseFallbackConfig(cfg, null);
            String[] res = registerOnce.apply(sseCfg);
            if ("true".equals(res[0])) {
                return true;
            }
            sseErr = res[1];
            try {
                String autoUrl = ensureLocalServerStarted("sse");
                sseCfg = buildSseFallbackConfig(cfg, autoUrl);
                String[] autoRes = registerOnce.apply(sseCfg);
                if ("true".equals(autoRes[0])) {
                    return true;
                }
                sseErr = (sseErr + " | " + autoRes[1]).replaceAll("^\\s*\\|\\s*", "")
                        .replaceAll("\\s*\\|\\s*$", "");
            } catch (Exception exc) {
                sseErr = (sseErr + " | " + exc.getMessage()).replaceAll("^\\s*\\|\\s*", "")
                        .replaceAll("\\s*\\|\\s*$", "");
            }
        } else {
            sseErr = "";
        }

        String[] primaryRes = registerOnce.apply(cfg);
        if ("true".equals(primaryRes[0])) {
            return true;
        }
        String errorText = primaryRes[1];

        if ("sse".equals(cfg.getClientType())) {
            try {
                String autoUrl = ensureLocalServerStarted("sse");
                McpServerConfig retryCfg = buildSseRetryConfig(cfg, autoUrl);
                String[] retryRes = registerOnce.apply(retryCfg);
                if ("true".equals(retryRes[0])) {
                    return true;
                }
                errorText = (errorText + " | " + retryRes[1]).replaceAll("^\\s*\\|\\s*", "")
                        .replaceAll("\\s*\\|\\s*$", "");
            } catch (Exception exc) {
                errorText = (errorText + " | " + exc.getMessage()).replaceAll("^\\s*\\|\\s*", "")
                        .replaceAll("\\s*\\|\\s*$", "");
            }
        } else if ("streamable-http".equals(normalizeClientType(cfg.getClientType()))) {
            try {
                String autoUrl = ensureLocalServerStarted("streamable-http");
                McpServerConfig retryCfg = buildStreamableHttpConfig(cfg, autoUrl);
                String[] retryRes = registerOnce.apply(retryCfg);
                if ("true".equals(retryRes[0])) {
                    return true;
                }
                errorText = (errorText + " | " + retryRes[1]).replaceAll("^\\s*\\|\\s*", "")
                        .replaceAll("\\s*\\|\\s*$", "");
            } catch (Exception exc) {
                errorText = (errorText + " | " + exc.getMessage()).replaceAll("^\\s*\\|\\s*", "")
                        .replaceAll("\\s*\\|\\s*$", "");
            }
        }

        if (!sseErr.isEmpty()) {
            errorText = (errorText + " | sse=" + sseErr).replaceAll("^\\s*\\|\\s*", "")
                    .replaceAll("\\s*\\|\\s*$", "");
        }
        throw new RuntimeException("Failed to register browser MCP server: " + errorText);
    }

    /**
     * Register the browser runtime MCP server using the default tag.
     *
     * @param agent the agent whose ability manager should record the config
     * @return {@code true} on successful registration
     */
    public static boolean registerBrowserRuntimeMcpServer(Object agent) {
        return registerBrowserRuntimeMcpServer(agent, "agent.main");
    }

    // ------------------------------------------------------------------
    // Agent ability manager bridge (STUB)
    // ------------------------------------------------------------------

    /**
     * Add a registered MCP config to the agent's ability manager.
     *
     * <p>The agent ability manager API is not yet stabilized in the Java port; this
     * is a stub that logs a warning so registration success is not blocked.
     *
     * @param agent the agent (untyped for parity with Python's {@code Any})
     * @param cfg   the registered config
     */
    @SuppressWarnings("unused")
    private static void addAbilityToAgent(Object agent, McpServerConfig cfg) {
        // TODO: wire agent.ability_manager.add(cfg) once the Java agent ability
        // manager API is stabilized. Until then registration is considered best-effort.
        if (agent == null) {
            return;
        }
        LOGGER.warn("ability_manager.add not yet wired in Java port; skipping for cfg server_id={}",
                cfg.getServerId());
    }

    // ------------------------------------------------------------------
    // Browser tool functions (STUBS: Playwright/browser runtime not ported)
    // ------------------------------------------------------------------
    //
    // The browser-move runtime and Playwright client are not translated to Java.
    // Per the translation contract, each browser tool function is a stub that
    // logs a warning and returns a JSON error map indicating "browser not
    // available".

    private static Map<String, Object> browserNotAvailable(String toolName) {
        LOGGER.warn("browser tool '{}' called but browser-move runtime is not ported to Java", toolName);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("error", "browser not available: browser-move runtime is not translated to Java");
        error.put("tool", toolName);
        return error;
    }

    /**
     * Navigate the browser to a URL (stub).
     *
     * @param url target URL
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_navigate",
            description = "Navigate the browser to a URL.")
    public static Map<String, Object> browserNavigate(String url) {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_navigate");
    }

    /**
     * Click an element matched by a selector (stub).
     *
     * @param selector CSS/XPath selector
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_click",
            description = "Click an element matched by a selector.")
    public static Map<String, Object> browserClick(String selector) {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_click");
    }

    /**
     * Type text into an element matched by a selector (stub).
     *
     * @param selector CSS/XPath selector
     * @param text     text to type
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_type",
            description = "Type text into an element matched by a selector.")
    public static Map<String, Object> browserType(String selector, String text) {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_type");
    }

    /**
     * Take a screenshot of the current page (stub).
     *
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_screenshot",
            description = "Take a screenshot of the current page.")
    public static Map<String, Object> browserScreenshot() {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_screenshot");
    }

    /**
     * Get the text content of an element matched by a selector (stub).
     *
     * @param selector CSS/XPath selector
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_get_text",
            description = "Get the text content of an element matched by a selector.")
    public static Map<String, Object> browserGetText(String selector) {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_get_text");
    }

    /**
     * Evaluate a JavaScript expression in the page (stub).
     *
     * @param script JavaScript to evaluate
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_evaluate",
            description = "Evaluate a JavaScript expression in the page.")
    public static Map<String, Object> browserEvaluate(String script) {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_evaluate");
    }

    /**
     * Close the browser session (stub).
     *
     * @return JSON error map indicating the browser is not available
     */
    @com.openjiuwen.core.foundation.tool.annotation.ToolDefinition(
            name = "browser_close",
            description = "Close the browser session.")
    public static Map<String, Object> browserClose() {
        // TODO: implement via browser-move/Playwright runtime once ported.
        return browserNotAvailable("browser_close");
    }
}
