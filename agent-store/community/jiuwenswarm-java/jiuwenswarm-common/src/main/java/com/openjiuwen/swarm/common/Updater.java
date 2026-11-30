/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.Version;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Windows updater service mirroring {@code jiuwenswarm/common/updater.py}.
 *
 * <p>Polls the GitCode release API for newer installers, downloads them with
 * SHA256 verification, and tracks progress in an {@link UpdateStatus} record.
 * Networking uses OkHttp; SHA256 uses {@link MessageDigest}; the background
 * download runs on a single-thread {@link ExecutorService} guarded by a
 * {@link ReentrantLock} for status mutations.
 *
 * @since 0.2.0
 */
public final class Updater {
    private Updater() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(Updater.class);

    /**
     * Return the access token used for authenticated download/release requests.
     *
     * <p>Reads {@code GITCODE_TOKEN} from the environment, falling back to the
     * built-in default token. Exposed for {@link UpgradeExecutor#downloadHeaders()}.
     *
     * @return the access token string, or {@code ""} when unset
     */
    public static String getAccessToken() {
        String t = System.getenv("GITCODE_TOKEN");
        t = t == null ? "" : t.trim();
        return t.isEmpty() ? DEFAULT_GITCODE_TOKEN : t;
    }

    private static final String DEFAULT_RELEASE_API =
            "https://api.gitcode.com/api/v5/repos/{owner}/{repo}/releases/latest";
    private static final String DEFAULT_GITCODE_TOKEN = "HzUzzbjzJNsWmfsdiy2GKcEg";
    private static final String DEFAULT_ASSET_PATTERN = "JiuwenSwarm-setup-{version}.exe";
    private static final String DEFAULT_SHA256_PATTERN = "JiuwenSwarm-setup-{version}.exe.sha256";
    private static final int DEFAULT_TIMEOUT_SECONDS = 20;
    private static final int DOWNLOAD_CHUNK_SIZE = 1024 * 512;
    private static final int SHA256_BUFFER_SIZE = 1024 * 1024;
    private static final Pattern NUMERIC_PATTERN = Pattern.compile("\\d+");
    private static final Pattern VERSION_TOKEN_PATTERN = Pattern.compile("\\d+(?:\\.\\d+)*");
    private static final Pattern SHA256_PATTERN = Pattern.compile("[0-9a-f]{64}");

    /** Snapshot of update state. Mirrors the Python {@code UpdateStatus} dataclass. */
    public record UpdateStatus(
            String currentVersion,
            String latestVersion,
            String state,
            boolean hasUpdate,
            String installMode,
            String releaseNotes,
            String publishedAt,
            String sourceType,
            String assetName,
            String matchedAsset,
            String downloadUrl,
            String sha256Url,
            String downloadedPath,
            long downloadedBytes,
            long totalBytes,
            String error,
            double checkedAt,
            boolean installing,
            String restartCommand) {
        /** Default idle status for the given current version. */
        public static UpdateStatus idle(String currentVersion) {
            return new UpdateStatus(
                    currentVersion, "", "idle", false, detectInstallMode(), "", "",
                    "", "", "", "", "", "", 0L, 0L, "", 0.0, false, "");
        }

        /**
         * Detect the install mode: {@code "desktop"} when running as a packaged
         * executable, {@code "pip"} otherwise.
         */
        public static String detectInstallMode() {
            String desktopEnv = System.getenv("JIUWENSWARM_DESKTOP");
            if (desktopEnv != null) {
                desktopEnv = desktopEnv.strip().toLowerCase();
                if (Set.of("1", "true", "yes", "on").contains(desktopEnv)) {
                    return "desktop";
                }
            }
            // In Java, we can't detect "frozen" like Python's sys.frozen;
            // default to "desktop" for packaged JARs, "pip" for dev.
            String jarMode = System.getProperty("jiuwenswarm.install.mode", "");
            return "desktop".equals(jarMode) ? "desktop" : "pip";
        }
    }

    /** Result record for {@link #check()}. */
    public record CheckResult(UpdateStatus status, boolean hasUpdate, String downloadUrl) {
    }

    // ---------- version helpers ----------

    private static String normalizeVersion(String raw) {
        String s = raw == null ? "" : raw.trim();
        // Python uses lstrip("vV") which strips ALL leading v/V chars (e.g. "vv1.2" -> "1.2").
        int i = 0;
        while (i < s.length() && (s.charAt(i) == 'v' || s.charAt(i) == 'V')) {
            i++;
        }
        return s.substring(i);
    }

    private static int[] versionKey(String version) {
        Matcher m = NUMERIC_PATTERN.matcher(normalizeVersion(version));
        java.util.List<Integer> parts = new java.util.ArrayList<>();
        while (m.find()) {
            parts.add(Integer.parseInt(m.group()));
        }
        if (parts.isEmpty()) {
            return new int[]{0};
        }
        int[] out = new int[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            out[i] = parts.get(i);
        }
        return out;
    }

    /**
     * Return {@code true} when {@code candidate} is strictly newer than
     * {@code current} by numeric tuple comparison.
     *
     * @param candidate candidate version string
     * @param current   current version string
     * @return {@code true} if candidate is newer
     */
    public static boolean isNewerVersion(String candidate, String current) {
        int[] c = versionKey(candidate);
        int[] cur = versionKey(current);
        int maxLen = Math.max(c.length, cur.length);
        for (int i = 0; i < maxLen; i++) {
            int cv = i < c.length ? c[i] : 0;
            int curv = i < cur.length ? cur[i] : 0;
            if (cv != curv) {
                return cv > curv;
            }
        }
        return false;
    }

    /**
     * Compare desktop releases by publication time, independent of their names.
     * Mirrors Python {@code _is_newer_release}.
     *
     * @param candidatePublishedAt the candidate release's published_at timestamp
     * @param currentPublishedAt   the current release's published_at timestamp
     * @return {@code true} if the candidate is strictly newer
     */
    public static boolean isNewerRelease(String candidatePublishedAt, String currentPublishedAt) {
        java.time.OffsetDateTime candidate = VersionSource.releaseTimestampKey(candidatePublishedAt);
        java.time.OffsetDateTime current = VersionSource.releaseTimestampKey(currentPublishedAt);
        return candidate != null && current != null && candidate.isAfter(current);
    }

    /**
     * Return the platform asset key for the current OS. Mirrors Python
     * {@code _platform_asset_key}.
     *
     * @return {@code "windows"}, {@code "macos"}, or {@code "linux"}
     */
    public static String platformAssetKey() {
        String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (osName.contains("win")) {
            return "windows";
        }
        if (osName.contains("mac")) {
            return "macos";
        }
        return "linux";
    }

    private static String extractVersion(String raw) {
        String normalized = normalizeVersion(raw);
        Matcher m = VERSION_TOKEN_PATTERN.matcher(normalized);
        return m.find() ? m.group() : normalized;
    }

    private static String parseSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        String firstToken = trimmed.split("\\s+", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
        return SHA256_PATTERN.matcher(firstToken).matches() ? firstToken : "";
    }

    // ---------- Windows updater service ----------

    /**
     * Thread-safe Windows updater service mirroring
     * {@code WindowsUpdaterService} in {@code updater.py}.
     */
    public static final class WindowsUpdaterService {
        private final ReentrantLock lock = new ReentrantLock();
        private final ExecutorService downloadExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "JiuwenSwarm-Updater-download");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) ->
                            LOG.error("Uncaught exception in {}", th.getName(), ex));
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        private Future<?> downloadFuture;
        private UpdateStatus status = UpdateStatus.idle(Version.VERSION);
        private final OkHttpClient httpClient = new OkHttpClient();

        /** Snapshot the current status (platform-aware). */
        public Map<String, Object> getStatus() {
            UpdateStatus snapshot;
            lock.lock();
            try {
                snapshot = status;
            } finally {
                lock.unlock();
            }
            Map<String, Object> out = toMap(snapshot);
            out.put("platform", systemPlatform());
            out.put("platform_supported", "win32".equals(systemPlatform()));
            return out;
        }

        /** Return the runtime updater config (with the access token masked). */
        public Map<String, Object> getRuntimeConfig() {
            Map<String, Object> config = loadConfig();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", config.get("enabled"));
            out.put("repo_owner", config.get("repo_owner"));
            out.put("repo_name", config.get("repo_name"));
            out.put("release_api_url", config.get("release_api_url"));
            out.put("asset_name_pattern", config.get("asset_name_pattern"));
            out.put("sha256_name_pattern", config.get("sha256_name_pattern"));
            out.put("timeout_seconds", config.get("timeout_seconds"));
            out.put("access_token", maskToken((String) config.get("access_token")));
            return out;
        }

        /**
         * Check for an available update (manual or scheduled).
         *
         * @param manual {@code true} when triggered by user action
         * @return the resulting status snapshot
         */
        public Map<String, Object> check(boolean manual) {
            if (!"win32".equals(systemPlatform())) {
                updateStatus(mapOf("state", "unsupported",
                        "error", "Windows updater is only available on Windows."));
                return getStatus();
            }
            Map<String, Object> config = loadConfig();
            if (!(boolean) config.get("enabled")) {
                updateStatus(mapOf("state", "disabled", "error", "Updater is disabled."));
                return getStatus();
            }
            updateStatus(mapOf("state", "checking", "error", ""));
            try {
                Map<String, Object> release = fetchJson(
                        (String) config.get("release_api_url"),
                        (int) config.get("timeout_seconds"));
                String latestVersion = extractVersion(String.valueOf(release.getOrDefault("tag_name", "")));
                if (latestVersion.isEmpty()) {
                    throw new SwarmException("Latest release tag is missing.");
                }
                if (!isNewerVersion(latestVersion, Version.VERSION)) {
                    updateStatus(mapOf(
                            "latest_version", latestVersion,
                            "has_update", false,
                            "release_notes", String.valueOf(release.getOrDefault("body", "")),
                            "published_at", publishedAt(release),
                            "checked_at", epochSeconds(),
                            "state", "up_to_date",
                            "error", "",
                            "installing", false));
                    return getStatus();
                }
                String assetName = ((String) config.get("asset_name_pattern"))
                        .replace("{version}", extractVersion(latestVersion));
                java.util.List<Map<String, Object>> assets = release.get("assets") instanceof java.util.List<?> l
                        ? widenMapList(l)
                        : java.util.List.of();
                Map<String, Object> asset = null;
                for (Map<String, Object> item : assets) {
                    if (assetName.equals(item.get("name"))) {
                        asset = item;
                        break;
                    }
                }
                if (asset == null) {
                    throw new SwarmException("Release asset not found: " + assetName);
                }
                String sha256Url = "";
                String sha256Name = ((String) config.get("sha256_name_pattern"))
                        .replace("{version}", extractVersion(latestVersion));
                Map<String, Object> shaAsset = null;
                for (Map<String, Object> item : assets) {
                    if (sha256Name.equals(item.get("name"))) {
                        shaAsset = item;
                        break;
                    }
                }
                if (shaAsset != null) {
                    sha256Url = String.valueOf(shaAsset.getOrDefault("browser_download_url", ""));
                }
                updateStatus(mapOf(
                        "latest_version", latestVersion,
                        "has_update", true,
                        "release_notes", String.valueOf(release.getOrDefault("body", "")),
                        "published_at", publishedAt(release),
                        "asset_name", assetName,
                        "download_url", String.valueOf(asset.getOrDefault("browser_download_url", "")),
                        "sha256_url", sha256Url,
                        "checked_at", epochSeconds(),
                        "state", "update_available",
                        "error", "",
                        "installing", false));
            } catch (Exception exc) {
                LOG.warn("Update check failed: {}", exc.getMessage());
                updateStatus(mapOf(
                        "state", "error",
                        "error", "Update check failed: " + exc.getMessage(),
                        "checked_at", epochSeconds()));
            }
            return getStatus();
        }

        /** Convenience overload (Python default {@code manual=False}). */
        public Map<String, Object> check() {
            return check(false);
        }

        /**
         * Begin the background download of the available installer.
         *
         * @return the status snapshot
         */
        public Map<String, Object> startDownload() {
            if (!"win32".equals(systemPlatform())) {
                updateStatus(mapOf("state", "unsupported",
                        "error", "Windows updater is only available on Windows."));
                return getStatus();
            }
            Map<String, Object> statusMap = getStatus();
            if ("downloading".equals(statusMap.get("state"))) {
                return statusMap;
            }
            if (!(boolean) statusMap.get("has_update") || String.valueOf(statusMap.get("download_url")).isEmpty()) {
                statusMap = check(true);
                if (!(boolean) statusMap.get("has_update") || String.valueOf(statusMap.get("download_url")).isEmpty()) {
                    return statusMap;
                }
            }
            updateStatus(mapOf(
                    "state", "downloading",
                    "error", "",
                    "downloaded_bytes", 0L,
                    "total_bytes", 0L,
                    "installing", false));
            downloadFuture = downloadExecutor.submit(this::downloadWorker);
            return getStatus();
        }

        /** Mark the installer as currently being installed. */
        public Map<String, Object> markInstalling(String installerPath) {
            updateStatus(mapOf(
                    "state", "installing",
                    "installing", true,
                    "downloaded_path", installerPath,
                    "error", ""));
            return getStatus();
        }

        // ---------- download worker ----------

        private void downloadWorker() {
            Map<String, Object> statusMap = getStatus();
            String downloadUrl = String.valueOf(statusMap.get("download_url"));
            String assetName = String.valueOf(statusMap.get("asset_name"));
            String sha256Url = String.valueOf(statusMap.get("sha256_url"));
            Path finalPath = updatesDir().resolve(assetName);
            Path partialPath = finalPath.resolveSibling(finalPath.getFileName() + ".part");
            try {
                downloadFile(downloadUrl, partialPath);
                if (!sha256Url.isEmpty()) {
                    String shaRaw = fetchText(sha256Url, (int) loadConfig().get("timeout_seconds"));
                    String expectedSha = parseSha256(shaRaw);
                    if (expectedSha.isEmpty()) {
                        throw new SwarmException("Invalid SHA256 sidecar format.");
                    }
                    String actualSha = sha256File(partialPath);
                    if (!actualSha.equals(expectedSha)) {
                        throw new SwarmException("Downloaded installer SHA256 mismatch.");
                    }
                }
                Files.move(partialPath, finalPath, StandardCopyOption.REPLACE_EXISTING);
                long size = Files.size(finalPath);
                updateStatus(mapOf(
                        "state", "downloaded",
                        "downloaded_path", finalPath.toString(),
                        "downloaded_bytes", size,
                        "total_bytes", size,
                        "error", ""));
            } catch (Exception exc) {
                LOG.warn("Update download failed: {}", exc.getMessage());
                try {
                    Files.deleteIfExists(partialPath);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
                updateStatus(mapOf(
                        "state", "error",
                        "error", "Update download failed: " + exc.getMessage(),
                        "downloaded_bytes", 0L));
            }
        }

        private void downloadFile(String url, Path destination) throws IOException {
            Request request = new Request.Builder()
                    .url(url)
                    .headers(okhttp3.Headers.of(downloadHeaders()))
                    .build();
            Files.createDirectories(destination.getParent());
            int timeoutSeconds = (int) loadConfig().get("timeout_seconds");
            OkHttpClient timedClient = httpClient.newBuilder()
                    .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .build();
            long totalBytes = 0;
            try (Response response = timedClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw new IOException("HTTP " + response.code() + " when requesting " + url);
                }
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response body for " + url);
                }
                String contentLength = response.header("Content-Length");
                if (contentLength != null && contentLength.matches("\\d+")) {
                    totalBytes = Long.parseLong(contentLength);
                }
                updateStatus(mapOf("total_bytes", totalBytes));
                try (java.io.OutputStream out = Files.newOutputStream(destination)) {
                    java.io.InputStream in = body.byteStream();
                    byte[] buffer = new byte[DOWNLOAD_CHUNK_SIZE];
                    long downloaded = 0;
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                        downloaded += n;
                        updateStatus(mapOf(
                                "downloaded_bytes", downloaded,
                                "total_bytes", totalBytes));
                    }
                }
            }
        }

        // ---------- HTTP ----------

        @SuppressWarnings("unchecked")
        private Map<String, Object> fetchJson(String url, int timeoutSeconds) throws IOException {
            String text = fetchText(url, timeoutSeconds, requestHeaders());
            try {
                return Json.MAPPER.readValue(text, Json.MAP_TYPE);
            } catch (Exception e) {
                throw new IOException("Failed to parse JSON from " + url + ": " + e.getMessage(), e);
            }
        }

        private String fetchText(String url, int timeoutSeconds, Map<String, String> headers) throws IOException {
            Request request = new Request.Builder()
                    .url(url)
                    .headers(okhttp3.Headers.of(headers))
                    .build();
            return executeText(request, url, timeoutSeconds);
        }

        /** Convenience overload that uses the default download headers. */
        private String fetchText(String url, int timeoutSeconds) throws IOException {
            return fetchText(url, timeoutSeconds, downloadHeaders());
        }

        private String executeText(Request request, String url, int timeoutSeconds) throws IOException {
            OkHttpClient timedClient = httpClient.newBuilder()
                    .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .build();
            try (Response response = timedClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw new IOException("HTTP " + response.code() + " when requesting " + url);
                }
                ResponseBody body = response.body();
                if (body == null) {
                    return "";
                }
                return body.string();
            } catch (java.net.SocketTimeoutException e) {
                throw new IOException("Network error when requesting " + url + ": " + e.getMessage(), e);
            }
        }

        // ---------- config / headers ----------

        private static String getToken() {
            String t = System.getenv("GITCODE_TOKEN");
            t = t == null ? "" : t.trim();
            return t.isEmpty() ? DEFAULT_GITCODE_TOKEN : t;
        }

        private static Map<String, String> requestHeaders() {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Accept", "application/json");
            h.put("User-Agent", "JiuwenSwarm-Updater/" + Version.VERSION);
            String token = getToken();
            if (!token.isEmpty()) {
                h.put("PRIVATE-TOKEN", token);
            }
            return h;
        }

        private static Map<String, String> downloadHeaders() {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Accept", "application/octet-stream, */*");
            h.put("User-Agent", "JiuwenSwarm-Updater/" + Version.VERSION);
            String token = getToken();
            if (!token.isEmpty()) {
                h.put("PRIVATE-TOKEN", token);
            }
            return h;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> loadConfig() {
            Map<String, Object> raw = Config.getConfigRaw();
            Object updaterObj = raw.get("updater");
            Map<String, Object> updater = updaterObj instanceof Map<?, ?> m
                    ? widenMap(m)
                    : new LinkedHashMap<>();
            String owner = String.valueOf(updater.getOrDefault("repo_owner", "openJiuwen")).trim();
            String repo = String.valueOf(updater.getOrDefault("repo_name", "jiuwenswarm")).trim();
            String releaseApiUrl = String.valueOf(updater.getOrDefault("release_api_url", "")).trim();
            if (releaseApiUrl.isEmpty()) {
                releaseApiUrl = DEFAULT_RELEASE_API
                        .replace("{owner}", owner)
                        .replace("{repo}", repo);
            }
            int timeoutSeconds;
            try {
                Object t = updater.getOrDefault("timeout_seconds", DEFAULT_TIMEOUT_SECONDS);
                timeoutSeconds = Math.max(5, Integer.parseInt(String.valueOf(t)));
            } catch (NumberFormatException e) {
                timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", toBool(updater.getOrDefault("enabled", true)));
            out.put("repo_owner", owner);
            out.put("repo_name", repo);
            out.put("release_api_url", releaseApiUrl);
            out.put("asset_name_pattern", String.valueOf(updater.getOrDefault("asset_name_pattern", DEFAULT_ASSET_PATTERN)));
            out.put("sha256_name_pattern", String.valueOf(updater.getOrDefault("sha256_name_pattern", DEFAULT_SHA256_PATTERN)));
            out.put("timeout_seconds", timeoutSeconds);
            out.put("access_token", getToken());
            return out;
        }

        private static String maskToken(String token) {
            if (token == null) {
            return "";
        }
            if (token.length() <= 8) {
                return token.length() > 4
                        ? token.substring(0, 2) + "****" + token.substring(token.length() - 2)
                        : "****";
            }
            return token.substring(0, 4) + "****" + token.substring(token.length() - 4);
        }

        // ---------- crypto ----------

        private static String sha256File(Path path) throws IOException {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (java.io.InputStream in = Files.newInputStream(path)) {
                    byte[] buffer = new byte[SHA256_BUFFER_SIZE];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        md.update(buffer, 0, n);
                    }
                }
                return bytesToHex(md.digest());
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
        }

        private static String bytesToHex(byte[] bytes) {
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        }

        // ---------- status mutation ----------

        private void updateStatus(Map<String, Object> updates) {
            lock.lock();
            try {
                status = applyUpdates(status, updates);
            } finally {
                lock.unlock();
            }
        }

        @SuppressWarnings("unchecked")
        private static UpdateStatus applyUpdates(UpdateStatus base, Map<String, Object> updates) {
            String currentVersion = base.currentVersion();
            String latestVersion = base.latestVersion();
            String state = base.state();
            boolean hasUpdate = base.hasUpdate();
            String installMode = base.installMode();
            String releaseNotes = base.releaseNotes();
            String publishedAt = base.publishedAt();
            String sourceType = base.sourceType();
            String assetName = base.assetName();
            String matchedAsset = base.matchedAsset();
            String downloadUrl = base.downloadUrl();
            String sha256Url = base.sha256Url();
            String downloadedPath = base.downloadedPath();
            long downloadedBytes = base.downloadedBytes();
            long totalBytes = base.totalBytes();
            String error = base.error();
            double checkedAt = base.checkedAt();
            boolean installing = base.installing();
            String restartCommand = base.restartCommand();
            for (Map.Entry<String, Object> e : updates.entrySet()) {
                switch (e.getKey()) {
                    case "current_version" -> currentVersion = String.valueOf(e.getValue());
                    case "latest_version" -> latestVersion = String.valueOf(e.getValue());
                    case "state" -> state = String.valueOf(e.getValue());
                    case "has_update" -> hasUpdate = toBool(e.getValue());
                    case "install_mode" -> installMode = String.valueOf(e.getValue());
                    case "release_notes" -> releaseNotes = String.valueOf(e.getValue());
                    case "published_at" -> publishedAt = String.valueOf(e.getValue());
                    case "source_type" -> sourceType = String.valueOf(e.getValue());
                    case "asset_name" -> assetName = String.valueOf(e.getValue());
                    case "matched_asset" -> matchedAsset = String.valueOf(e.getValue());
                    case "download_url" -> downloadUrl = String.valueOf(e.getValue());
                    case "sha256_url" -> sha256Url = String.valueOf(e.getValue());
                    case "downloaded_path" -> downloadedPath = String.valueOf(e.getValue());
                    case "downloaded_bytes" -> downloadedBytes = toLong(e.getValue());
                    case "total_bytes" -> totalBytes = toLong(e.getValue());
                    case "error" -> error = String.valueOf(e.getValue());
                    case "checked_at" -> checkedAt = toDouble(e.getValue());
                    case "installing" -> installing = toBool(e.getValue());
                    case "restart_command" -> restartCommand = String.valueOf(e.getValue());
                    default -> { } // ignore unknown keys
                }
            }
            return new UpdateStatus(currentVersion, latestVersion, state, hasUpdate, installMode,
                    releaseNotes, publishedAt, sourceType, assetName, matchedAsset,
                    downloadUrl, sha256Url, downloadedPath, downloadedBytes,
                    totalBytes, error, checkedAt, installing, restartCommand);
        }

        private static boolean toBool(Object o) {
            if (o == null) {
                return false;
            }
            if (o instanceof Boolean b) {
                return b;
            }
            if (o instanceof Number n) {
                return n.doubleValue() != 0.0;
            }
            if (o instanceof CharSequence cs) {
                return cs.length() > 0;
            }
            if (o instanceof java.util.Collection<?> c) {
                return !c.isEmpty();
            }
            if (o instanceof Map<?, ?> m) {
                return !m.isEmpty();
            }
            return true;
        }

        private static long toLong(Object o) {
            if (o instanceof Number n) {
                return n.longValue();
            }
            try {
                return Long.parseLong(String.valueOf(o));
            } catch (NumberFormatException e) {
                return 0L;
            }
        }

        private static double toDouble(Object o) {
            if (o instanceof Number n) {
                return n.doubleValue();
            }
            try {
                return Double.parseDouble(String.valueOf(o));
            } catch (NumberFormatException e) {
                return 0.0;
            }
        }

        private static String publishedAt(Map<String, Object> release) {
            Object v = release.get("published_at");
            if (v == null || String.valueOf(v).isEmpty()) {
                v = release.get("created_at");
            }
            return v == null ? "" : String.valueOf(v);
        }

        private static double epochSeconds() {
            return System.currentTimeMillis() / 1000.0;
        }

        private static String systemPlatform() {
            // Mirror Python sys.platform: "win32" on Windows, "linux"/"darwin" elsewhere.
            String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
            if (osName.contains("win")) {
                return "win32";
            }
            if (osName.contains("mac") || osName.contains("darwin")) {
                return "darwin";
            }
            if (osName.contains("linux") || osName.contains("nix") || osName.contains("nux") || osName.contains("aix")) {
                return "linux";
            }
            return "unknown";
        }
    }

    // ---------- shared helpers (top-level) ----------

    private static Path updatesDir() {
        Path path = Paths.getUserWorkspaceDir().resolve(".updates");
        try {
            Files.createDirectories(path);
        } catch (IOException e) {
            LOG.warn("Failed to create updates dir {}: {}", path, e.getMessage());
        }
        return path;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(UpdateStatus s) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("current_version", s.currentVersion());
        out.put("latest_version", s.latestVersion());
        out.put("state", s.state());
        out.put("has_update", s.hasUpdate());
        out.put("release_notes", s.releaseNotes());
        out.put("published_at", s.publishedAt());
        out.put("asset_name", s.assetName());
        out.put("download_url", s.downloadUrl());
        out.put("sha256_url", s.sha256Url());
        out.put("downloaded_path", s.downloadedPath());
        out.put("downloaded_bytes", s.downloadedBytes());
        out.put("total_bytes", s.totalBytes());
        out.put("error", s.error());
        out.put("checked_at", s.checkedAt());
        out.put("installing", s.installing());
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> widenMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<Map<String, Object>> widenMapList(java.util.List<?> l) {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>(l.size());
        for (Object o : l) {
            if (o instanceof Map<?, ?> m) {
                out.add(widenMap(m));
            }
        }
        return out;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
