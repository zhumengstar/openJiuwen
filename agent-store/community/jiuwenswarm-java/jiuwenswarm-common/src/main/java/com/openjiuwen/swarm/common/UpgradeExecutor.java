package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Upgrade execution strategy — abstract base with desktop (binary download) and pip install subclasses.
 *
 * <p>Mirrors {@code jiuwenswarm/common/upgrade_executor.py}.
 *
 * <p>In Python, this module uses {@code urllib.request} for HTTP and
 * {@code subprocess.Popen} for pip. In Java, we use {@link HttpClient} and
 * {@link ProcessBuilder} respectively.
 */
public abstract class UpgradeExecutor {

    private static final int DOWNLOAD_CHUNK_SIZE = 1024 * 512; // 512 KB

    protected final Map<String, Object> config;
    protected final Consumer<Map<String, Object>> statusCallback;
    protected String upgradeMode = "";
    protected boolean isPlatformSupported = true;

    protected UpgradeExecutor(Map<String, Object> config, Consumer<Map<String, Object>> statusCallback) {
        this.config = config;
        this.statusCallback = statusCallback;
    }

    /**
     * Install the upgrade (download binary or pip install).
     */
    public abstract void install();

    /**
     * Default upgrade raises; overridden by executors that install.
     */
    public void upgrade() {
        throw new UnsupportedOperationException(this.getClass().getSimpleName() + " does not implement upgrade()");
    }

    // ────────────────────────── Shared HTTP helpers ──────────────────────────

    /**
     * Fetch text content from a URL.
     *
     * @param url     the URL to fetch
     * @param headers the HTTP headers
     * @param timeout the timeout in seconds
     * @return the response body as a string
     * @throws RuntimeException on HTTP errors, timeouts, or network failures
     */
    protected static String fetchText(String url, Map<String, String> headers, int timeout) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(Math.min(timeout, 10)))
                    .build();
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(timeout))
                    .GET();
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    reqBuilder.header(h.getKey(), h.getValue());
                }
            }
            HttpResponse<String> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code >= 400) {
                throw new RuntimeException("HTTP " + code + " when requesting " + url);
            }
            return resp.body();
        } catch (java.net.http.HttpConnectTimeoutException e) {
            throw new RuntimeException("Timeout (" + timeout + "s) when requesting " + url, e);
        } catch (java.net.ConnectException e) {
            throw new RuntimeException("Network error when requesting " + url + ": " + e.getMessage(), e);
        } catch (Exception e) {
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Network error when requesting " + url + ": " + e.getMessage(), e);
        }
    }

    /**
     * Build the download headers with optional access token.
     *
     * @return a map of HTTP headers
     */
    protected static Map<String, String> downloadHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/octet-stream, */*");
        headers.put("User-Agent", "JiuwenSwarm-Updater/" + Version.VERSION);
        // Delegate to Updater's token resolution (GITCODE_TOKEN env var)
        String token = Updater.getAccessToken();
        if (token != null && !token.isEmpty()) {
            headers.put("PRIVATE-TOKEN", token);
        }
        return headers;
    }

    // ────────────────────────── Updates dir ──────────────────────────

    /**
     * Return the {@code .updates} directory under the user workspace.
     */
    protected static Path updatesDir() {
        Path path = Paths.getUserWorkspaceDir().resolve(".updates");
        try {
            Files.createDirectories(path);
        } catch (IOException e) {
            // ignore — the caller will fail with a clearer error
        }
        return path;
    }

    // ════════════════════════════ DesktopExecutor ════════════════════════════

    /**
     * Downloads a binary asset to the {@code .updates} directory.
     */
    public static class DesktopExecutor extends UpgradeExecutor {
        public static final String UPGRADE_MODE = "desktop";

        public DesktopExecutor(Map<String, Object> config, Consumer<Map<String, Object>> statusCallback) {
            super(config, statusCallback);
            this.upgradeMode = UPGRADE_MODE;
            this.isPlatformSupported = true;
        }

        @Override
        public void install() {
            int timeout = ((Number) config.get("timeout_seconds")).intValue();
            String downloadUrl = String.valueOf(config.getOrDefault("download_url", ""));
            String assetName = String.valueOf(config.getOrDefault("asset_name", ""));
            Map<String, String> headers = downloadHeaders();

            Path finalPath = updatesDir().resolve(assetName);
            Path partialPath = Path.of(finalPath + ".part");

            try {
                downloadFile(downloadUrl, partialPath, headers, timeout);
                Files.move(partialPath, finalPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                long size = Files.size(finalPath);
                Map<String, Object> status = new LinkedHashMap<>();
                status.put("state", "downloaded");
                status.put("downloaded_path", finalPath.toString());
                status.put("downloaded_bytes", size);
                status.put("total_bytes", size);
                status.put("error", "");
                statusCallback.accept(status);
            } catch (Exception e) {
                try {
                    Files.deleteIfExists(partialPath);
                } catch (IOException ex) {
                    // ignore
                }
                Map<String, Object> status = new LinkedHashMap<>();
                status.put("state", "error");
                status.put("error", "Update download failed: " + e.getMessage());
                status.put("downloaded_bytes", 0);
                statusCallback.accept(status);
            }
        }

        private void downloadFile(String url, Path destination, Map<String, String> headers, int timeout) throws Exception {
            Files.createDirectories(destination.getParent());
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(Math.min(timeout, 10)))
                    .build();
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(timeout))
                    .GET();
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    reqBuilder.header(h.getKey(), h.getValue());
                }
            }
            HttpResponse<InputStream> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int code = resp.statusCode();
            if (code >= 400) {
                throw new RuntimeException("HTTP " + code + " when downloading " + url);
            }
            long totalBytes = resp.headers().firstValue("Content-Length")
                    .map(Long::parseLong).orElse(0L);
            Map<String, Object> totalStatus = new LinkedHashMap<>();
            totalStatus.put("total_bytes", totalBytes);
            statusCallback.accept(totalStatus);

            try (InputStream is = resp.body();
                 java.io.OutputStream out = java.nio.file.Files.newOutputStream(destination,
                         StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                long downloaded = 0;
                byte[] buffer = new byte[DOWNLOAD_CHUNK_SIZE];
                int read;
                while ((read = is.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    downloaded += read;
                    Map<String, Object> progress = new LinkedHashMap<>();
                    progress.put("downloaded_bytes", downloaded);
                    progress.put("total_bytes", totalBytes);
                    statusCallback.accept(progress);
                }
                out.flush();
            }
        }

        @Override
        public void upgrade() {
            // DesktopExecutor only downloads; the caller (installer) handles restart.
            install();
        }
    }

    // ════════════════════════════ PipExecutor ════════════════════════════

    /**
     * Installs an upgrade via {@code pip install --upgrade}.
     *
     * <p>In Java, this translates to running {@code pip} or {@code uv pip} as an
     * external process. This is only used when the Python sidecar is present.
     */
    public static class PipExecutor extends UpgradeExecutor {
        public static final String UPGRADE_MODE = "pip";

        public PipExecutor(Map<String, Object> config, Consumer<Map<String, Object>> statusCallback) {
            super(config, statusCallback);
            this.upgradeMode = UPGRADE_MODE;
            this.isPlatformSupported = true;
        }

        @Override
        public void install() {
            String package_ = config.get("package_name") != null
                    ? String.valueOf(config.get("package_name"))
                    : (config.get("repo_name") != null ? String.valueOf(config.get("repo_name")) : "jiuwenswarm");
            int timeout = ((Number) config.get("timeout_seconds")).intValue();

            Map<String, Object> initStatus = new LinkedHashMap<>();
            initStatus.put("downloaded_bytes", 0);
            initStatus.put("total_bytes", 100);
            initStatus.put("current_activity", "");
            initStatus.put("error", "");
            statusCallback.accept(initStatus);

            try {
                String editableInfo = checkEditableInstall(package_);
                if (editableInfo != null) {
                    throw new RuntimeException(editableInfo);
                }

                List<String> pipArgs = buildInstallArgs(package_, timeout);
                ProcessBuilder pb = new ProcessBuilder(pipArgs);
                pb.redirectErrorStream(true);
                Process process = pb.start();

                List<String> lines = new ArrayList<>();
                long lastReport = 0;
                try (var reader = process.inputReader()) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lines.add(line);
                        long now = System.currentTimeMillis();
                        if (now - lastReport >= 500) {
                            lastReport = now;
                            Map<String, Object> progress = new LinkedHashMap<>();
                            progress.put("downloaded_bytes", Math.min(lines.size(), 99));
                            progress.put("total_bytes", 100);
                            progress.put("current_activity", line);
                            progress.put("error", "");
                            statusCallback.accept(progress);
                        }
                    }
                }
                process.waitFor();

                if (process.exitValue() != 0) {
                    int tailStart = Math.max(0, lines.size() - 20);
                    throw new RuntimeException("pip install failed (exit " + process.exitValue() + "): "
                            + String.join("\n", lines.subList(tailStart, lines.size())));
                }

                String pipOutput = String.join("\n", lines);
                Map<String, Object> doneStatus = new LinkedHashMap<>();
                doneStatus.put("state", "restart_pending");
                doneStatus.put("downloaded_bytes", 100);
                doneStatus.put("total_bytes", 100);
                doneStatus.put("current_activity", "");
                doneStatus.put("error", "");
                doneStatus.put("pip_output", pipOutput);
                statusCallback.accept(doneStatus);
            } catch (Exception e) {
                Map<String, Object> errStatus = new LinkedHashMap<>();
                errStatus.put("state", "update_available");
                errStatus.put("error", "pip install failed: " + e.getMessage());
                errStatus.put("downloaded_bytes", 0);
                statusCallback.accept(errStatus);
            }
        }

        private String checkEditableInstall(String packageName) {
            String uvCmd = resolveUvCommand();
            try {
                if (uvCmd != null) {
                    ProcessBuilder pb = new ProcessBuilder(uvCmd, "pip", "show", "--format", "json", packageName);
                    pb.redirectErrorStream(true);
                    Process process = pb.start();
                    String stdout = new String(process.getInputStream().readAllBytes());
                    process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
                    if (process.exitValue() == 0 && stdout.contains("\"editable\"")) {
                        return "'" + packageName + "' is installed as an editable package. "
                                + "Use 'git pull && uv sync' to update instead.";
                    }
                } else {
                    String python = resolvePythonExe();
                    ProcessBuilder pb = new ProcessBuilder(python, "-m", "pip", "show", packageName);
                    pb.redirectErrorStream(true);
                    Process process = pb.start();
                    String stdout = new String(process.getInputStream().readAllBytes());
                    process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
                    if (process.exitValue() == 0) {
                        for (String line : stdout.split("\n")) {
                            if (line.startsWith("Editable:")) {
                                return "'" + packageName + "' is installed as an editable package. "
                                        + "Use 'git pull && pip install -e .' to update instead.";
                            }
                        }
                    }
                }
            } catch (Exception e) {
                // ignore
            }
            return null;
        }

        private List<String> buildInstallArgs(String packageName, int timeout) {
            String pypiMirror = String.valueOf(config.getOrDefault("pypi_mirror", "")).strip();
            String uvCmd = resolveUvCommand();
            List<String> args = new ArrayList<>();

            if (uvCmd != null) {
                args.add(uvCmd);
                args.add("pip");
                args.add("install");
                args.add("--upgrade");
                args.add(packageName);
                if (!pypiMirror.isEmpty()) {
                    args.add("--index-url");
                    args.add(pypiMirror);
                }
                return args;
            }

            args.add(resolvePythonExe());
            args.add("-m");
            args.add("pip");
            args.add("install");
            args.add("--upgrade");
            args.add("--timeout");
            args.add(String.valueOf(timeout));
            args.add(packageName);
            if (!pypiMirror.isEmpty()) {
                args.add("-i");
                args.add(pypiMirror);
            }
            return args;
        }

        @Override
        public void upgrade() {
            String startCmdRaw = System.getenv("JIUWENSWARM_START_CMD");
            List<String> storedArgv;
            if (startCmdRaw != null && !startCmdRaw.isEmpty()) {
                try {
                    storedArgv = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(startCmdRaw, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                } catch (Exception e) {
                    storedArgv = List.of();
                }
            } else {
                storedArgv = List.of();
            }

            boolean startIsStartCmd = startCmdRaw != null && !startCmdRaw.isEmpty() && (
                    startCmdRaw.contains("jiuwenswarm-start") || startCmdRaw.contains("start_services"));

            String python = resolvePythonExe();
            List<String> restartArgv = new ArrayList<>();
            restartArgv.add(python);
            restartArgv.add("-m");
            restartArgv.add(startIsStartCmd ? "jiuwenswarm.start_services" : "jiuwenswarm.app");
            if (storedArgv.size() > 1) {
                restartArgv.addAll(storedArgv.subList(1, storedArgv.size()));
            }

            String restartCmd = String.join(" ", restartArgv);
            Map<String, Object> restartStatus = new LinkedHashMap<>();
            restartStatus.put("state", "restarting");
            restartStatus.put("installing", true);
            restartStatus.put("error", "");
            restartStatus.put("restart_command", restartCmd);
            statusCallback.accept(restartStatus);

            int frontendPort = Integer.parseInt(System.getenv().getOrDefault("FRONTEND_PORT", "5174"));
            int gatewayPort = Integer.parseInt(System.getenv().getOrDefault("WEB_PORT", "18999"));

            Map<String, Object> restartData = new LinkedHashMap<>();
            restartData.put("argv", restartArgv);
            restartData.put("env", System.getenv());
            restartData.put("cwd", System.getProperty("user.dir"));
            restartData.put("pid", ProcessHandle.current().pid());
            restartData.put("gateway_port", gatewayPort);
            restartData.put("frontend_port", frontendPort);
            restartData.put("timestamp", System.currentTimeMillis() / 1000.0);

            Path restartFile = updatesDir().resolve(".restart_pending.json");
            try {
                String json = new com.fasterxml.jackson.databind.ObjectMapper()
                        .writerWithDefaultPrettyPrinter().writeValueAsString(restartData);
                Files.writeString(restartFile, json);
            } catch (IOException e) {
                // best-effort
            }

            // Launch the restart helper as a detached process
            List<String> helperArgs = new ArrayList<>();
            helperArgs.add(python);
            helperArgs.add("-m");
            helperArgs.add("jiuwenswarm.common.updater_restart_helper");
            helperArgs.add("--restart-json");
            helperArgs.add(restartFile.toString());
            helperArgs.add("--parent-pid");
            helperArgs.add(String.valueOf(ProcessHandle.current().pid()));

            try {
                ProcessBuilder pb = new ProcessBuilder(helperArgs);
                pb.redirectInput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                    // CREATE_NO_WINDOW | DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP
                    long flags = 0x08000000L | 0x00000008L | 0x00000200L;
                    pb.command(helperArgs);
                    // Java doesn't expose creation flags directly; rely on start_new_session on Unix
                }
                pb.start();
            } catch (IOException e) {
                // best-effort
            }
        }

        private static String findUvBinary() {
            String uvName = System.getProperty("os.name", "").toLowerCase().contains("win") ? "uv.exe" : "uv";
            String pythonDir = Path.of(System.getProperty("java.home")).getParent().toString();
            Path uvInPythonDir = Path.of(pythonDir, uvName);
            if (Files.exists(uvInPythonDir)) {
                return uvInPythonDir.toString();
            }
            // Check PATH
            String pathEnv = System.getenv("PATH");
            if (pathEnv != null) {
                for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
                    Path candidate = Path.of(dir, uvName);
                    if (Files.exists(candidate)) {
                        return candidate.toString();
                    }
                }
            }
            return null;
        }

        private static boolean isUvManagedVenv() {
            // In Java, we check for a uv-managed environment via env vars
            String virtualEnv = System.getenv("VIRTUAL_ENV");
            if (virtualEnv == null || virtualEnv.isEmpty()) {
                return false;
            }
            String condaPrefix = System.getenv("CONDA_PREFIX");
            if (condaPrefix != null && !condaPrefix.isEmpty()) {
                return false;
            }
            Path cfgFile = Path.of(virtualEnv, "pyvenv.cfg");
            if (Files.exists(cfgFile)) {
                try {
                    String text = Files.readString(cfgFile);
                    for (String line : text.split("\n")) {
                        String stripped = line.strip();
                        if (stripped.startsWith("uv ") || stripped.equals("uv")) {
                            return true;
                        }
                    }
                } catch (IOException e) {
                    // ignore
                }
            }
            return false;
        }

        private static String resolveUvCommand() {
            if (!isUvManagedVenv()) {
                return null;
            }
            return findUvBinary();
        }

        private static String resolvePythonExe() {
            String pythonHome = System.getenv("PYTHON_HOME");
            if (pythonHome != null && !pythonHome.isEmpty()) {
                String exe = System.getProperty("os.name", "").toLowerCase().contains("win") ? "python.exe" : "python";
                Path candidate = Path.of(pythonHome, exe);
                if (Files.exists(candidate)) {
                    return candidate.toString();
                }
            }
            return "python";
        }
    }

    // ════════════════════════════ Factory ════════════════════════════

    /**
     * Create the appropriate executor for the given install mode.
     *
     * @param installMode     {@code "pip"} for pip install, anything else for desktop download
     * @param config          the upgrade configuration
     * @param statusCallback  the callback for progress updates
     * @return the configured executor
     */
    public static UpgradeExecutor createExecutor(
            String installMode,
            Map<String, Object> config,
            Consumer<Map<String, Object>> statusCallback
    ) {
        if ("pip".equals(installMode)) {
            return new PipExecutor(config, statusCallback);
        }
        return new DesktopExecutor(config, statusCallback);
    }
}
