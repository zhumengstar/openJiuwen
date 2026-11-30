/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubThreadFactory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Default {@link SkillHubProvider} implementation that talks to the
 * {@code openJiuwen/skillhub} service API.
 *
 * <p>API mapping:
 * <ul>
 *   <li>{@code start} — builds an HTTP client, captures endpoint/auth/token and config</li>
 *   <li>{@code download} (startup batch) — {@code GET /api/v1/plugins?plugin_type=skill}
 *       (paginated) then {@code GET /api/v1/artifacts/{id}?version={ver}} to fetch the
 *       presigned download URL + {@code checksum_sha256}, downloads the zip under
 *       {@code localDir/{asset_id}/}, verifies SHA-256 immediately, and extracts it</li>
 *   <li>{@code search} / {@code download(String)} (runtime access) — hub-side keyword search
 *       ({@code GET /api/v1/plugins?plugin_type=skill&search_keyword=}), and single-skill
 *       download by id returning the extracted dir</li>
 *   <li>{@code verify} — extracted dir must contain a readable, non-empty SKILL.md with
 *       YAML front matter carrying a {@code description:} field</li>
 *   <li>{@code stop} — releases the HTTP client</li>
 * </ul>
 *
 * <p>Credentials: the token is already decrypted by the autoconfiguration layer
 * before being passed in; it is never logged or persisted.
 *
 * @since 2026-07-15
 */
public class OpenJiuwenSkillHubProvider implements SkillHubRuntimeProvider {
    private static final Logger log = LoggerFactory.getLogger(OpenJiuwenSkillHubProvider.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final int DEFAULT_PAGE_SIZE = 200;
    private static final int SEARCH_PAGE_SIZE = 50;
    private static final int DOWNLOAD_CONCURRENCY = 4;

    /**
     * Connect timeout. The JDK HttpClient counts the TLS handshake in it, which takes 5-8 s behind container or
     * proxy networks; a presigned package download always opens a fresh connection to another host.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(10);

    /** Attempts for the idempotent GETs when the I/O layer fails (connect / handshake / reset). */
    private static final int IO_ATTEMPTS = 2;
    private static final long MAX_ARCHIVE_BYTES = 256L * 1024 * 1024;

    private final String endpoint;
    private final String authType;
    private final String token;
    private final String identityCheckUrl;

    private HttpClient httpClient;

    /**
     * Config captured at {@link #start} time; the runtime-access method surface
     * ({@link #search} / {@link #download(String)}) resolves {@code localDir} from it.
     */
    private volatile SkillHubConfig config;

    /**
     * Bounded pool for parallel skill downloads. Created in {@link #start} and
     * shut down in {@link #stop} so repeated {@code download()} calls (e.g. the
     * Manager's background retry every 30s) don't churn threads.
     */
    private ExecutorService downloadPool;

    /**
     * Construct with connection params (token is already decrypted).
     *
     * @param endpoint            skillhub base URL, e.g. {@code https://swarmskills.openjiuwen.com}
     * @param token               already-decrypted plaintext token (empty/null = anonymous)
     * @param authType            {@code bearer} or {@code system-token}
     */
    public OpenJiuwenSkillHubProvider(String endpoint, String token, String authType) {
        this(endpoint, token, authType, "");
    }

    /**
     * Construct with an optional identity endpoint.
     *
     * @param endpoint            skillhub base URL, e.g. {@code https://swarmskills.openjiuwen.com}
     * @param token               already-decrypted plaintext token (empty/null = anonymous)
     * @param authType            {@code bearer} or {@code system-token}
     * @param identityCheckUrl    endpoint that returns 401/403 for an invalid credential, empty disables the check
     */
    public OpenJiuwenSkillHubProvider(String endpoint, String token, String authType, String identityCheckUrl) {
        this.endpoint = normalizeEndpoint(endpoint);
        this.token = token == null ? "" : token;
        this.authType = authType == null ? "bearer" : authType;
        this.identityCheckUrl = identityCheckUrl == null ? "" : identityCheckUrl.trim();
    }

    @Override
    public synchronized void start(SkillHubConfig config, String decryptedToken) {
        // Connection params are captured from constructor in practice; config is the source
        // of truth for localDir at download time. Build the HTTP client here.
        this.httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        this.config = config;
        // The pool is reused across download() calls to avoid thread churn during background
        // retry. SkillHubThreadFactory supplies daemon threads that carry an uncaught-exception
        // handler and a stable name prefix, so a dying download thread is logged, not swallowed.
        this.downloadPool = new ThreadPoolExecutor(DOWNLOAD_CONCURRENCY, DOWNLOAD_CONCURRENCY, 0L,
                TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                new SkillHubThreadFactory("skillhub-download"));
        log.info(
                "SkillHub provider started endpoint={} authType={} credential={}", sanitizeEndpoint(this.endpoint),
                this.authType, this.token.isEmpty() ? "absent" : "provided");
    }

    @Override
    public boolean download(SkillHubConfig config, String decryptedToken) {
        if (this.httpClient == null) {
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "provider not started", null);
        }
        Path localRoot = resolveLocalRoot(config);
        List<SkillSummary> skills = listAllPublicSkills();
        AtomicBoolean allSucceeded = new AtomicBoolean(true);
        AtomicReference<SkillHubException> fatalFailure = new AtomicReference<>();
        List<Future<?>> futures = new ArrayList<>();
        for (SkillSummary summary : skills) {
            futures.add(
                    downloadPool.submit(() -> downloadOneAndCollect(summary, localRoot, allSucceeded, fatalFailure)));
        }
        drainFutures(futures, allSucceeded);
        SkillHubException fatal = fatalFailure.get();
        if (fatal != null) {
            throw fatal;
        }
        return allSucceeded.get();
    }

    // ----- runtime-access method surface (SkillHubRuntimeProvider) -----

    /**
     * Search skills by keyword. A non-blank keyword is delegated to the hub's own
     * search ({@code GET /api/v1/plugins?search_keyword=}: semantic retrieval over
     * name/display_name/short_desc/detail_desc, falling back to DB fuzzy match on the
     * hub side) and returns the first 50 hits in hub ranking
     * order. Blank keyword returns the full list.
     *
     * @param keyword search keyword
     * @return matching candidates (never null)
     */
    @Override
    public List<SkillHubSearchResult> search(String keyword) {
        ensureStarted();
        String trimmed = keyword == null ? "" : keyword.trim();
        List<SkillSummary> hits = trimmed.isEmpty() ? listAllPublicSkills() : searchByKeyword(trimmed);
        List<SkillHubSearchResult> results = new ArrayList<>();
        for (SkillSummary summary : hits) {
            results.add(
                    new SkillHubSearchResult(
                    summary.assetId(), summary.name(), summary.latestVersion(), summary.description()));
        }
        log.info("SkillHub runtime search keyword={} hits={}", keyword, results.size());
        return results;
    }

    private List<SkillSummary> searchByKeyword(String keyword) {
        String path = String.format(
                Locale.ROOT, "/api/v1/plugins?plugin_type=skill&page=1&page_size=%d&search_keyword=%s",
                SEARCH_PAGE_SIZE, urlPart(keyword));
        JsonNode data = getData(path, SkillHubErrorCategory.CONNECT_FAILED, "search skills");
        List<SkillSummary> hits = new ArrayList<>();
        collectSummaries(data.path("items"), hits);
        return hits;
    }

    /**
     * Download exactly one skill by id into localDir and return the extracted
     * directory path (pending verification by the caller).
     *
     * @param skillId the skill asset id on the hub
     * @return the extracted skill directory path
     */
    @Override
    public Path download(String skillId) {
        ensureStarted();
        validateSkillId(skillId);
        Path localRoot = resolveLocalRoot(this.config).normalize();
        ArtifactInfo info = fetchArtifactInfo(skillId, null);
        if (!hasDownloadUrl(info)) {
            throw error(SkillHubErrorCategory.NOT_FOUND, "no download_url assetId=" + skillId, null);
        }
        SkillSummary summary = new SkillSummary(skillId, info.name(), info.version(), "");
        Path skillDir = downloadWithInfo(summary, info, localRoot);
        log.info("SkillHub runtime download skillId={} extracted={}", skillId, sanitizePath(skillDir));
        return skillDir;
    }

    /**
     * Reject skill ids that could escape localDir when resolved as a path segment
     * (path separators, drive separators, dot segments). Hub asset ids are slugs;
     * anything outside that shape is refused before any filesystem use.
     *
     * @param skillId the skill asset id to validate
     */
    private static void validateSkillId(String skillId) {
        if (skillId == null) {
            throw error(SkillHubErrorCategory.NOT_FOUND, "invalid skillId", null);
        }
        boolean isShapeInvalid = skillId.isBlank() || skillId.length() > 128;
        boolean hasForbiddenChar = skillId.contains("/") || skillId.contains("\\") || skillId.contains(":");
        if (isShapeInvalid || hasForbiddenChar || skillId.contains("..")) {
            throw error(SkillHubErrorCategory.NOT_FOUND, "invalid skillId", null);
        }
    }

    /**
     * Defense-in-depth traversal guard: the resolved path must stay under base.
     *
     * @param base the base directory (already normalized)
     * @param resolved the resolved candidate path
     * @param segment the path segment that produced it (error description)
     * @return the normalized, verified path
     */
    private static Path requireUnder(Path base, Path resolved, String segment) {
        Path normalized = resolved.normalize();
        if (!normalized.startsWith(base)) {
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "path escapes localDir segment=" + segment, null);
        }
        return normalized;
    }

    private void ensureStarted() {
        if (this.httpClient == null || this.config == null) {
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "provider not started", null);
        }
    }

    private Path resolveLocalRoot(SkillHubConfig config) {
        String localDir = config.getLocalDir();
        if (localDir == null || localDir.isBlank()) {
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "localDir not configured", null);
        }
        Path localRoot = Paths.get(localDir);
        try {
            Files.createDirectories(localRoot);
        } catch (IOException ex) {
            throw error(
                    SkillHubErrorCategory.DOWNLOAD_FAILED, "cannot create localDir path="
                    + sanitizePath(localRoot), ex);
        }
        return localRoot;
    }

    private void downloadOneAndCollect(
            SkillSummary summary, Path localRoot, AtomicBoolean allSucceeded,
            AtomicReference<SkillHubException> fatalFailure) {
        try {
            downloadOne(summary, localRoot);
        } catch (SkillHubException ex) {
            SkillHubErrorCategory cat = ex.category();
            if (isFatal(cat)) {
                fatalFailure.compareAndSet(null, ex);
            }
            allSucceeded.set(false);
            log.warn(
                    "SkillHub skill download failed skillId={} required=true category={} reason={}", summary.assetId(),
                    cat, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            allSucceeded.set(false);
            log.warn(
                    "SkillHub skill download failed skillId={} required=true category={} reason={}", summary.assetId(),
                    categoryOf(ex), ex.getMessage(), ex);
        }
    }

    private void drainFutures(
            List<Future<?>> futures,
            AtomicBoolean allSucceeded) {
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException ie) {
                allSucceeded.set(false);
                log.warn("SkillHub skill download wait interrupted reason={}", ie.getMessage());
            } catch (ExecutionException ee) {
                allSucceeded.set(false);
                log.warn(
                        "SkillHub skill download task aborted reason={}", ee.getCause() != null
                        ? ee.getCause().getMessage() : ee.getMessage());
            }
        }
    }

    @Override
    public boolean verify(Path skillPath) {
        // download() extracts the zip into a directory and deletes the zip.
        // verify() now checks that the extracted directory contains a SKILL.md (the
        // contract required by agent-core's SkillManager.registerRoot).
        if (skillPath == null) {
            return false;
        }
        if (!Files.isDirectory(skillPath)) {
            log.warn(
                    "SkillHub skill verify failed skillPath={} category=CHECKSUM_MISMATCH"
                    + " reason=not-directory-or-missing", sanitizePath(skillPath));
            return false;
        }
        Optional<Path> skillMdOpt = resolveSkillMd(skillPath);
        if (skillMdOpt.isEmpty() || !Files.isReadable(skillMdOpt.get())) {
            log.warn(
                    "SkillHub skill verify failed skillPath={} category=CHECKSUM_MISMATCH reason=no-skill-md",
                    sanitizePath(skillPath));
            return false;
        }
        Path skillMd = skillMdOpt.get();
        try {
            long size = Files.size(skillMd);
            if (size <= 0) {
                log.warn(
                        "SkillHub skill verify failed skillPath={} category=CHECKSUM_MISMATCH reason=empty-skill-md",
                        sanitizePath(skillPath));
                return false;
            }
            // Front-matter check: agent-core's SkillManager.loadDescription REQUIRES
            // SKILL.md to start with '---' and contain a 'description:' field inside
            // the front matter; otherwise it returns null and registerSkill silently
            // no-ops (skill is dropped without any exception). Reject such skills here
            // so Manager's verifiedSkillPaths never gets a path that would fail to register.
            String content = Files.readString(skillMd, StandardCharsets.UTF_8);
            if (!hasFrontMatter(content)) {
                log.warn(
                        "SkillHub skill verify failed skillPath={} category=CHECKSUM_MISMATCH"
                        + " reason=missing-yaml-front-matter", sanitizePath(skillPath));
                return false;
            }
        } catch (IOException ex) {
            log.warn(
                    "SkillHub skill verify failed skillPath={} category=CHECKSUM_MISMATCH reason=stat-or-read-failed",
                    sanitizePath(skillPath));
            return false;
        }
        log.info(
                "SkillHub skill verified skillPath={} method=extracted-dir-has-SKILL.md-with-front-matter"
                + " verified=true", sanitizePath(skillPath));
        return true;
    }

    /**
     * Validate that SKILL.md content starts with a YAML front matter block and
     * contains a {@code description:} line (agent-core's loadDescription contract).
     *
     * @param content the SKILL.md file content
     * @return true if content has a valid YAML front matter with a description line
     */
    private static boolean hasFrontMatter(String content) {
        if (content == null) {
            return false;
        }
        String trimmed = content.trim();
        if (!trimmed.startsWith("---")) {
            return false;
        }
        // Split into ["", frontMatter, body] — frontMatter is between the first two '---'.
        String[] parts = trimmed.split("---", 3);
        if (parts.length < 2) {
            return false;
        }
        for (String line : parts[1].split("\\r?\\n")) {
            String t = line.trim();
            if (t.startsWith("description:")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Find {@code SKILL.md} or {@code Skill.md} directly under the extracted dir.
     *
     * @param dir the extracted skill package directory
     * @return the path wrapped in Optional, empty if not found.
     */
    private static Optional<Path> resolveSkillMd(Path dir) {
        for (String name : new String[] {"SKILL.md", "Skill.md"}) {
            Path candidate = dir.resolve(name);
            if (Files.isReadable(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    @Override
    public synchronized void stop() {
        // Ideally we'd call httpClient.close() to release the
        // connection pool / event-loop threads explicitly, but HttpClient.close()
        // is only available from JDK 21+. This project targets JDK 17
        // (agent-runtime-ext.java.release=17), so we cannot call it directly.
        // Dropping the reference and letting GC reclaim the HttpClient is the
        // best we can do on JDK 17; the download pool below is shut down
        // explicitly because ExecutorService has long been closeable.
        this.httpClient = null;
        // Shutdown the download pool (created in start()).
        ExecutorService pool = this.downloadPool;
        if (pool != null) {
            pool.shutdownNow();
            this.downloadPool = null;
        }
        log.info("SkillHub provider stopped endpoint={}", sanitizeEndpoint(this.endpoint));
    }

    // ----- download helpers -----

    private List<SkillSummary> listAllPublicSkills() {
        List<SkillSummary> all = new ArrayList<>();
        int page = 1;
        while (true) {
            String path = String.format(
                    Locale.ROOT, "/api/v1/plugins?plugin_type=skill&page=%d&page_size=%d", page,
                    DEFAULT_PAGE_SIZE);
            JsonNode data = getData(path, SkillHubErrorCategory.CONNECT_FAILED, "list skills page=" + page);
            JsonNode items = data.path("items");
            if (!items.isArray() || items.isEmpty()) {
                break;
            }
            collectSummaries(items, all);
            int total = data.path("total").asInt(all.size());
            if (all.size() >= total || items.size() < DEFAULT_PAGE_SIZE) {
                break;
            }
            page++;
        }
        log.info("SkillHub listed skills count={}", all.size());
        return all;
    }

    /**
     * Map {@code /plugins} list items to summaries. The hub publishes the one-line
     * summary as {@code short_desc} (there is no {@code description} field in list
     * items); {@code description} is still read first for hubs that use that name.
     *
     * @param items the {@code items} array node (non-array is ignored)
     * @param sink the list to append to
     */
    private static void collectSummaries(JsonNode items, List<SkillSummary> sink) {
        if (!items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            String assetId = textOrEmpty(item, "asset_id");
            if (assetId.isBlank()) {
                continue;
            }
            String description = textOrEmpty(item, "description");
            if (description.isBlank()) {
                description = textOrEmpty(item, "short_desc");
            }
            sink.add(
                    new SkillSummary(
                    assetId, textOrEmpty(item, "name"), textOrEmpty(item, "latest_version"), description));
        }
    }

    private void downloadOne(SkillSummary summary, Path localRoot) {
        ArtifactInfo info = fetchArtifactInfo(summary.assetId(), summary.latestVersion());
        downloadWithInfo(summary, info, localRoot);
    }

    /**
     * Download one skill package with already-fetched artifact info, extract it,
     * and return the extracted directory path.
     *
     * @param summary the skill summary (id/version)
     * @param info the artifact info (download URL, checksum, zip name)
     * @param localRoot the local root directory
     * @return the extracted skill directory path
     */
    private Path downloadWithInfo(SkillSummary summary, ArtifactInfo info, Path localRoot) {
        String assetId = summary.assetId();
        String version = summary.latestVersion();
        Path normalizedRoot = localRoot.normalize();
        Path skillDir = requireUnder(normalizedRoot, normalizedRoot.resolve(assetId), assetId);
        try {
            Files.createDirectories(skillDir);
        } catch (IOException ex) {
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "create skill dir assetId=" + assetId, ex);
        }

        if (!hasDownloadUrl(info)) {
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "no download_url assetId=" + assetId, null);
        }
        String zipName = (info.name() != null && !info.name().isBlank()) ? info.name() : assetId;
        // Ensure the zip file path ends with .zip so it doesn't collide with the
        // extracted dir path (which is zipName without .zip). The skillhub /artifacts
        // response's name field has no extension, so we append .zip here.
        Path zipPath = requireUnder(skillDir, skillDir.resolve(zipName + ".zip"), zipName);
        try {
            httpDownloadFile(info.downloadUrl(), zipPath);
        } catch (SkillHubException ex) {
            deleteIfEmpty(skillDir);
            throw ex;
        }

        // Verify SHA-256 immediately against server-provided checksum (if present).
        // A mismatch means the downloaded bytes are corrupt — do NOT extract.
        if (info.checksumSha256() != null && !info.checksumSha256().isBlank()) {
            String expected = info.checksumSha256().toLowerCase(Locale.ROOT);
            String actual = sha256OfFile(zipPath);
            if (!expected.equalsIgnoreCase(actual)) {
                try {
                    Files.deleteIfExists(zipPath);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
                throw error(
                        SkillHubErrorCategory.CHECKSUM_MISMATCH, "download sha256 mismatch assetId=" + assetId
                        + " expected=" + maskHash(expected) + " actual=" + maskHash(actual), null);
            }
        }

        // Extract zip into a subdirectory so SkillManager.registerRoot can find SKILL.md.
        // agent-core's SkillManager only handles directories (with SKILL.md), not raw zips.
        Path extractDir = requireUnder(skillDir, skillDir.resolve(zipName.replace(".zip", "")), zipName);
        try {
            extractZip(zipPath, extractDir);
        } catch (IOException ex) {
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "extract zip failed assetId=" + assetId, ex);
        }

        // Remove the zip + sidecar; only the extracted directory is needed for registration.
        try {
            Files.deleteIfExists(zipPath);
        } catch (IOException ignored) {
            // best-effort; zip is harmless once extracted
        }

        log.info(
                "SkillHub skill download succeeded skillId={} version={} size={} extracted={}", assetId, version,
                info.fileSize(), sanitizePath(extractDir));
        return extractDir;
    }

    /**
     * Extract a zip into a target directory. The directory is created if absent.
     * Entries are validated to prevent path traversal (../ and absolute paths).
     *
     * @param zip the zip file path
     * @param targetDir the directory to extract into; created if absent
     * @throws IOException if the zip cannot be read or files cannot be written
     */
    private static void extractZip(Path zip, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                Path dest = targetDir.resolve(entry.getName()).normalize();
                // Path-traversal guard: ensure dest stays under targetDir
                if (!dest.startsWith(targetDir.normalize())) {
                    throw error(
                            SkillHubErrorCategory.DOWNLOAD_FAILED, "zip entry escapes target dir entry="
                            + entry.getName(), null);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    try (var in = zipFile.getInputStream(entry)) {
                        Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private ArtifactInfo fetchArtifactInfo(String assetId, String version) {
        String path = version == null || version.isBlank() ? "/api/v1/artifacts/" + urlPart(assetId)
                : "/api/v1/artifacts/" + urlPart(assetId) + "?version=" + urlPart(version);

        // Failures without a hub category are wrapped as NOT_FOUND (artifact lookup failure is the
        // closest existing category for unexpected parse/IO errors here).
        JsonNode data = getData(path, SkillHubErrorCategory.NOT_FOUND, "artifacts lookup assetId=" + assetId);
        return new ArtifactInfo(
                textOrEmpty(data, "download_url"), textOrEmpty(data, "checksum_sha256"),
                data.path("file_size").asLong(0L), textOrEmpty(data, "name"), textOrEmpty(data, "version"));
    }

    private static boolean hasDownloadUrl(ArtifactInfo info) {
        return info != null && info.downloadUrl() != null && !info.downloadUrl().isBlank();
    }

    private void httpDownloadFile(String downloadUrl, Path target) {
        String host = "";
        try {
            URI uri = URI.create(downloadUrl);
            host = uri.getHost() == null ? "" : uri.getHost();
            HttpRequest req = HttpRequest.newBuilder().uri(uri).timeout(DOWNLOAD_TIMEOUT).GET().build();
            // Stream directly to file to avoid loading the entire zip into the
            // JVM heap. Large skill packages under DOWNLOAD_TIMEOUT=10min
            // could otherwise OOM. TRUNCATE_EXISTING: a retried attempt must not
            // leave bytes of an earlier partial body behind.
            HttpResponse<Path> resp = sendWithRetry(
                    req,
                    HttpResponse.BodyHandlers
                    .ofFile(
                    target, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING),
                    "package download");
            int status = resp.statusCode();
            if (status < 200 || status >= 300) {
                // Body handler may have created an empty/partial file on failure.
                try {
                    Files.deleteIfExists(target);
                } catch (IOException ignored) {
                    // Ignore cleanup failure as file may not exist
                }
                throw transportError(
                        SkillHubErrorCategory.DOWNLOAD_FAILED, "download status=" + status + " host=" + host, resp);
            }
            // ofFile writes the body to disk as it arrives; size check catches
            // the empty-body case without materializing bytes in memory.
            long size;
            try {
                size = Files.size(target);
            } catch (IOException ex) {
                size = -1L;
            }
            if (size <= 0) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException ignored) {
                    // Ignore cleanup failure as file may not exist
                }
                throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "download empty body", null);
            }
        } catch (IOException ex) {
            String reason = "download io error host=" + host + " cause=" + describe(ex);
            log.warn(
                    "SkillHub package download failed category=DOWNLOAD_FAILED file={} {}", sanitizePath(target),
                    reason);
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, reason, ex);
        } catch (InterruptedException ex) {
            // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "download interrupted", ex);
        }
    }

    /**
     * Send an idempotent GET, retrying once when the I/O layer fails (connect timeout,
     * TLS handshake failure, connection reset). HTTP status errors are not retried.
     * Each failed attempt is logged with host and cause type (never the query string,
     * which for presigned URLs carries the signature / security token).
     *
     * @param request the GET request
     * @param handler the body handler
     * @param what short label for logs
     * @param <T> the body type
     * @return the response of the first attempt that reached the server
     * @throws IOException when every attempt failed at the I/O layer
     * @throws InterruptedException when interrupted while waiting
     */
    private <T> HttpResponse<T> sendWithRetry(
            HttpRequest request, HttpResponse.BodyHandler<T> handler, String what) throws IOException,
            InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= IO_ATTEMPTS; attempt++) {
            try {
                return httpClient.send(request, handler);
            } catch (IOException ex) {
                last = ex;
                log.warn(
                        "SkillHub {} attempt {}/{} failed host={} cause={}", what, attempt, IO_ATTEMPTS,
                        request.uri().getHost(), describe(ex));
            }
        }
        throw last;
    }

    /**
     * Exception type + message chain for logs / error reasons, e.g.
     * {@code HttpConnectTimeoutException: HTTP connect timed out <- ConnectException: ...}.
     * Query strings are cut so presigned URL credentials never leak.
     *
     * @param ex the exception
     * @return a one-line description
     */
    private static String describe(Throwable ex) {
        StringBuilder sb = new StringBuilder();
        Throwable current = ex;
        String previous = null;
        for (int depth = 0; current != null && depth < 4; depth++) {
            String message = current.getMessage() == null ? "" : current.getMessage().replaceAll("\\?\\S*", "?...");
            String item = current.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
            if (!item.equals(previous)) {
                sb.append(sb.length() == 0 ? "" : " <- ").append(item);
            }
            previous = item;
            current = current.getCause();
        }
        return sb.toString();
    }

    private static void deleteIfEmpty(Path dir) {
        try (Stream<Path> entries = Files.list(dir)) {
            if (entries.findAny().isEmpty()) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException ignored) {
            // best-effort cleanup of the per-asset dir left behind by a failed download
        }
    }

    // ----- HTTP helpers -----

    private HttpRequest buildGet(String path) {
        return authorizedGet(URI.create(this.endpoint + path)).build();
    }

    private HttpRequest.Builder authorizedGet(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(uri).timeout(REQUEST_TIMEOUT).GET();
        if (!this.token.isEmpty()) {
            if ("bearer".equalsIgnoreCase(this.authType)) {
                builder.header("Authorization", "Bearer " + this.token);
                builder.header("X-OAuth-Provider", "gitcode");
            } else {
                builder.header("X-System-Token", this.token);
            }
        }
        return builder;
    }

    private JsonNode sendJson(HttpRequest request) {
        try {
            HttpResponse<String> resp = sendWithRetry(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), "api request");
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                throw transportError(SkillHubErrorCategory.AUTH_FAILED, "status=" + status, resp);
            }
            if (status == 404) {
                throw transportError(SkillHubErrorCategory.NOT_FOUND, "status=404", resp);
            }
            if (status < 200 || status >= 300) {
                throw transportError(SkillHubErrorCategory.CONNECT_FAILED, "status=" + status, resp);
            }
            String body = resp.body();
            if (body == null || body.isEmpty()) {
                throw error(SkillHubErrorCategory.CONNECT_FAILED, "empty body", null);
            }
            JsonNode root = MAPPER.readTree(body);
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                throw error(SkillHubErrorCategory.CONNECT_FAILED, "missing data field", null);
            }
            return data;
        } catch (JsonProcessingException ex) {
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "json parse error", ex);
        } catch (IOException ex) {
            String reason = "http error host=" + request.uri().getHost() + " cause=" + describe(ex);
            log.warn("SkillHub api request failed category=CONNECT_FAILED path={} {}", request.uri().getPath(), reason);
            throw error(SkillHubErrorCategory.CONNECT_FAILED, reason, ex);
        } catch (InterruptedException ex) {
            // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "http interrupted", ex);
        }
    }

    /**
     * GET a hub API path and return its {@code data} node. Failures {@link #sendJson} already
     * reported with a category (AUTH_FAILED / NOT_FOUND / CONNECT_FAILED) keep it; any other
     * failure is wrapped with the caller's fallback category.
     *
     * @param path API path relative to the endpoint
     * @param fallback category for failures sendJson() reported without one
     * @param what short description for the error reason
     * @return the {@code data} node
     */
    private JsonNode getData(String path, SkillHubErrorCategory fallback, String what) {
        try {
            return sendJson(buildGet(path));
        } catch (SkillHubException ex) {
            throw ex;
        } catch (IllegalStateException ex) {
            throw error(fallback, what, ex);
        }
    }

    // ----- checksum helpers -----

    private static String sha256OfFile(Path path) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(path)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw error(
                    SkillHubErrorCategory.CHECKSUM_MISMATCH, "sha256 compute failed path=" + sanitizePath(path), ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // ----- error/sanitization helpers -----

    private static SkillHubException error(SkillHubErrorCategory category, String reason, Throwable cause) {
        return new SkillHubException(category, reason, cause);
    }

    private static SkillHubErrorCategory categoryOf(IllegalStateException ex) {
        if (ex.getMessage() != null && ex.getMessage().startsWith("SkillHub[")) {
            try {
                int start = "SkillHub[".length();
                int end = ex.getMessage().indexOf(']', start);
                if (end > start) {
                    return SkillHubErrorCategory.valueOf(ex.getMessage().substring(start, end));
                }
            } catch (IllegalArgumentException ignored) {
                // fall through to UNKNOWN
            }
        }
        return SkillHubErrorCategory.UNKNOWN;
    }

    /**
     * Whether a category is fatal (fail-fast). Kept in sync with
     * {@code SkillHubManager#isFatal} — fatal categories (auth/access/not-found)
     * propagate to block Agent ready; degradable categories (download/checksum)
     * allow the Agent to become ready with skills unavailable.
     *
     * @param category the resolved error category
     * @return true if the category must fail fast
     */
    private static boolean isFatal(SkillHubErrorCategory category) {
        return switch (category) {
        case AUTH_FAILED, ACCESS_DENIED, NOT_FOUND -> true;
        default -> false;
        };
    }

    /**
     * Percent-encode a path segment / query value (space as {@code %20}, so the value is
     * read back identically whether the server decodes it as a path or as a form query).
     *
     * @param raw the raw value
     * @return the encoded value
     */
    private static String urlPart(String raw) {
        return URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String textOrEmpty(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? "" : v.asText();
    }

    /**
     * Strip path after host to avoid leaking query/credentials in logs.
     *
     * @param endpoint the original endpoint URL, may contain path/query
     * @return the scheme+host portion, or empty string when input is null/empty
     */
    private static String sanitizeEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) {
            return "";
        }
        int schemeIdx = endpoint.indexOf("://");
        int pathStart = schemeIdx >= 0 ? endpoint.indexOf('/', schemeIdx + 3) : endpoint.indexOf('/');
        return pathStart > 0 ? endpoint.substring(0, pathStart) : endpoint;
    }

    /**
     * Never log full path; show only file name to avoid leaking internal dirs.
     *
     * @param path the path to sanitize, may be null
     * @return the file name portion, or empty string when input is null or has no file name
     */
    private static String sanitizePath(Path path) {
        if (path == null) {
            return "";
        }
        Path fileName = path.getFileName();
        return fileName == null ? "" : fileName.toString();
    }

    private static String maskHash(String hash) {
        if (hash == null || hash.length() < 8) {
            return "***";
        }
        return hash.substring(0, 4) + "..." + hash.substring(hash.length() - 4);
    }

    private static String normalizeEndpoint(String endpoint) {
        if (endpoint == null) {
            return "";
        }
        String trimmed = endpoint.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Whether {@link #start} has completed and the provider can serve catalog requests.
     *
     * @return true when both the HTTP client and the captured config are present
     */
    boolean isStarted() {
        return httpClient != null && config != null;
    }

    /**
     * Verifies the outbound credential before catalog reconciliation.
     *
     * <p>The openJiuwen catalog endpoint may return a public catalog with HTTP 200 when the
     * credential is missing or revoked. An optional identity endpoint closes that gap: 2xx
     * means the credential still works, while 401/403 fails the round before removals are
     * planned from a narrower public view.
     */
    void verifyCatalogAccess() {
        ensureStarted();
        if (this.identityCheckUrl.isBlank()) {
            return;
        }
        if (this.token.isEmpty()) {
            throw error(
                    SkillHubErrorCategory.AUTH_FAILED, "identity check configured but credential absent", null);
        }
        URI uri;
        try {
            uri = URI.create(this.identityCheckUrl);
        } catch (IllegalArgumentException ex) {
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "identity check url invalid", ex);
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "identity check url scheme invalid", null);
        }
        try {
            HttpResponse<Void> response = sendWithRetry(
                    authorizedGet(uri).build(), HttpResponse.BodyHandlers.discarding(), "identity check");
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw transportError(SkillHubErrorCategory.AUTH_FAILED, "status=" + status, response);
            }
            if (status < 200 || status >= 300) {
                throw transportError(SkillHubErrorCategory.CONNECT_FAILED, "status=" + status, response);
            }
        } catch (IOException ex) {
            String reason = "http error host=" + uri.getHost() + " cause=" + describe(ex);
            log.warn("SkillHub identity check failed category=CONNECT_FAILED host={} {}", uri.getHost(), reason);
            throw error(SkillHubErrorCategory.CONNECT_FAILED, reason, ex);
        } catch (InterruptedException ex) {
            // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "identity check interrupted", ex);
        }
    }

    /**
     * Fetch one catalog page for the sync round. Package-private: consumed by
     * {@link OpenJiuwenSkillHubCatalogAdapter}, which turns pages into neutral catalog DTOs.
     *
     * @param page 1-based page number
     * @return the raw {@code data} node of the plugins response
     */
    JsonNode fetchCatalogPage(int page) {
        ensureStarted();
        String path = "/api/v1/plugins?plugin_type=skill&order_by=create_time&desc=false&page=" + page + "&page_size="
                + DEFAULT_PAGE_SIZE;
        return getData(path, SkillHubErrorCategory.CONNECT_FAILED, "list skills page=" + page);
    }

    /**
     * Resolve artifact metadata for one skill, rejecting payloads whose identity or shape
     * does not match the request. Package-private: consumed by the catalog adapter.
     *
     * @param skillId the asset id to resolve
     * @param requestedVersion pinned version, or null for the latest
     * @return validated artifact metadata
     */
    ArtifactInfo resolveArtifact(String skillId, String requestedVersion) {
        ensureStarted();
        String path = "/api/v1/artifacts/" + urlPart(skillId)
                + (
                requestedVersion == null || requestedVersion.isBlank() ? "" : "?version=" + urlPart(requestedVersion));
        JsonNode data = getData(path, SkillHubErrorCategory.NOT_FOUND, "artifacts lookup assetId=" + skillId);
        for (String field : List.of("version", "download_url", "checksum_sha256", "asset_id", "plugin_type")) {
            if (data.hasNonNull(field) && !data.path(field).isTextual()) {
                throw error(SkillHubErrorCategory.UNSUPPORTED, "invalid artifact metadata", null);
            }
        }
        if (
                !data.isObject()
                || data.hasNonNull("file_size")
                        && (!data.path("file_size").isIntegralNumber() || data.path("file_size").longValue() < 0L)) {
            throw error(SkillHubErrorCategory.UNSUPPORTED, "invalid artifact metadata", null);
        }
        if (
                data.hasNonNull("asset_id") && !skillId.equals(textOrEmpty(data, "asset_id"))
                || data.hasNonNull("plugin_type") && !"skill".equals(textOrEmpty(data, "plugin_type"))) {
            throw error(SkillHubErrorCategory.UNSUPPORTED, "artifact identity or type mismatch", null);
        }
        return new ArtifactInfo(
                textOrEmpty(data, "download_url"), textOrEmpty(data, "checksum_sha256"),
                data.path("file_size").asLong(0L), "", textOrEmpty(data, "version"));
    }

    /**
     * Download a package archive to an exact target path using {@link #DOWNLOAD_TIMEOUT}.
     *
     * @param downloadUrl resolved (possibly presigned) download location
     * @param target archive path to create; must not exist yet
     */
    void downloadArchive(String downloadUrl, Path target) {
        downloadArchive(downloadUrl, target, DOWNLOAD_TIMEOUT);
    }

    /**
     * Download a package archive to an exact target path with a stall watchdog.
     *
     * <p>Unlike {@link #httpDownloadFile} this writes to a caller-chosen path with
     * {@code CREATE_NEW} so the sync round can stage into a private directory and move
     * atomically. A watchdog closes the stream when the deadline passes, because
     * {@code HttpRequest.timeout} only bounds headers, not a stalled body. The URL is
     * never logged: presigned locations carry the signature in the query string.
     *
     * @param downloadUrl resolved (possibly presigned) download location
     * @param target archive path to create; must not exist yet
     * @param timeout overall budget for the transfer
     */
    void downloadArchive(String downloadUrl, Path target, Duration timeout) {
        ensureStarted();
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            URI uri = requireDownloadUri(downloadUrl);
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream input = response.body()) {
                requireSuccessfulDownload(response);
                copyPackageBody(input, target, deadline);
            }
        } catch (IllegalArgumentException ex) {
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "package transport failed", null);
        } catch (IOException ex) {
            // The cause is dropped on purpose: a presigned download URL carries the signature in
            // the query string, and IOException messages can echo the request line.
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "package transport failed", null);
        } catch (InterruptedException ex) {
            // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
            throw error(SkillHubErrorCategory.CONNECT_FAILED, "package transport interrupted", null);
        }
    }

    /**
     * Parses and restricts a package download location.
     *
     * @param downloadUrl resolved download location
     * @return parsed HTTP or HTTPS URI without user information
     */
    private static URI requireDownloadUri(String downloadUrl) {
        URI uri = URI.create(downloadUrl);
        boolean schemeUsable = "https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme());
        if (!schemeUsable || uri.getUserInfo() != null) {
            throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "invalid artifact location", null);
        }
        return uri;
    }

    /**
     * Rejects a non-successful package response.
     *
     * @param response package response
     */
    private static void requireSuccessfulDownload(HttpResponse<InputStream> response) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw transportError(SkillHubErrorCategory.DOWNLOAD_FAILED,
                    "package download rejected status=" + response.statusCode(), response);
        }
    }

    /**
     * Copies the package body while enforcing both the overall deadline and archive size limit.
     *
     * @param input response body
     * @param target archive path to create; must not exist yet
     * @param deadline monotonic deadline for the whole transfer
     * @throws IOException when the body times out, is empty or exceeds the size limit
     */
    private void copyPackageBody(InputStream input, Path target, long deadline) throws IOException {
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledExecutorService watchdog = new ScheduledThreadPoolExecutor(1,
                new SkillHubThreadFactory("skillhub-download-deadline"));
        ScheduledFuture<?> alarm = watchdog.schedule(() -> {
            expired.set(true);
            try {
                input.close();
            } catch (IOException ignored) {
                // The watchdog only records expiry; the reader thread reports the timeout.
            }
        }, Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        try (OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
            long size = copyStream(input, output);
            if (expired.get()) {
                throw new HttpTimeoutException("package body timed out");
            }
            if (size == 0L) {
                throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "empty package", null);
            }
        } finally {
            alarm.cancel(false);
            watchdog.shutdownNow();
        }
    }

    /**
     * Copies a bounded archive stream.
     *
     * @param input package body
     * @param output target archive stream
     * @return number of bytes copied
     * @throws IOException when reading, writing or the size limit fails
     */
    private static long copyStream(InputStream input, OutputStream output) throws IOException {
        int count;
        byte[] buffer = new byte[16384];
        long size = 0L;
        while ((count = input.read(buffer)) != -1) {
            size += count;
            if (size > MAX_ARCHIVE_BYTES) {
                throw error(SkillHubErrorCategory.DOWNLOAD_FAILED, "package exceeds archive size limit", null);
            }
            output.write(buffer, 0, count);
        }
        return size;
    }

    /**
     * Build an exception that also carries the HTTP status and the server's
     * {@code Retry-After}, so the sync round can honour hub-side backoff instead of
     * guessing. The response body is never read: it may echo credentials.
     *
     * @param category error classification
     * @param reason safe, non-sensitive reason text
     * @param response the response that failed
     * @return the enriched exception
     */
    private static SkillHubException transportError(
            SkillHubErrorCategory category, String reason, HttpResponse<?> response) {
        return new SkillHubException(
                category, reason, null, response.statusCode(),
                response.headers().firstValue("Retry-After").flatMap(OpenJiuwenSkillHubProvider::parseRetryAfter)
                        .orElse(null));
    }

    /**
     * Parse a {@code Retry-After} header, accepting both delta-seconds and the HTTP-date form.
     *
     * @param value raw header value
     * @return the delay, empty when the value is unparseable so callers keep their own backoff schedule
     */
    private static Optional<Duration> parseRetryAfter(String value) {
        try {
            return Optional.of(Duration.ofSeconds(Math.max(0L, Long.parseLong(value.trim()))));
        } catch (NumberFormatException ex) {
            try {
                Duration delay = Duration.between(Instant.now(),
                        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return Optional.of(delay.isNegative() ? Duration.ZERO : delay);
            } catch (DateTimeException ignored) {
                return Optional.empty();
            }
        }
    }

    /**
     * Internal view of a skill summary from {@code /plugins}.
     */
    private record SkillSummary(String assetId, String name, String latestVersion, String description) {
    }

    /**
     * Internal view of artifact info from {@code /artifacts/{id}}.
     */
    record ArtifactInfo(String downloadUrl, String checksumSha256, long fileSize, String name, String version) {
    }
}
