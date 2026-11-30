package com.openjiuwen.swarm.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Version source hierarchy — fetch latest release info from GitHub, GitCode, or PyPI.
 *
 * <p>Mirrors {@code jiuwenswarm/common/version_source.py}.
 *
 * <p>The source hierarchy ({@code VersionSource} →
 * {@code GitHubReleasesSource}, {@code GitCodeReleasesSource}, {@code PyPIVersionSource})
 * into Java abstract class + concrete subclasses, using {@link HttpClient} instead of
 * {@code urllib.request} and {@link ObjectMapper} instead of {@code json.loads}.
 */
public abstract class VersionSource {

    private static final Logger log = LoggerFactory.getLogger(VersionSource.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    public static final int DEFAULT_TIMEOUT_SECONDS = 20;
    public static final int RELEASES_PER_PAGE = 100;
    public static final int MAX_RELEASE_PAGES = 100;
    public static final String GITHUB_API = "https://api.github.com/repos/{owner}/{repo}/releases/latest";
    public static final String GITCODE_API = "https://api.gitcode.com/api/v5/repos/{owner}/{repo}/releases/latest";
    public static final String PYPI_SIMPLE_API = "https://pypi.org/simple/{package}/";

    // Matches pre-release markers: 0.2.0-beta1, 0.2.0.beta.1, 0.2.0alpha, 0.2.0rc2, 0.2.0.dev0, etc.
    private static final Pattern PRERELEASE_PATTERN = Pattern.compile(
            "\\d[.\\-_]?(?:alpha|beta|rc|dev|pre|a|b)(?:\\.?\\d+)?(?:\\b|$)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern BASE_VERSION_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)*)" +
                    "(?:[.\\-_]?(?:alpha|beta|rc|dev|pre|a|b)(?:[.\\-_]?\\d+)?)*" +
                    "$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CLEAN_VERSION_PATTERN = Pattern.compile(
            "\\d+(?:\\.\\d+)*(?:[.\\-_]?(?:alpha|beta|rc|dev|pre|a|b)(?:\\.?\\d+)?)*",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NUMERIC_PATTERN = Pattern.compile("\\d+");

    private static final Pattern PRERELEASE_NUM_PATTERN = Pattern.compile(
            "(?:alpha|beta|rc|dev|pre|a|b)\\D*(\\d+)",
            Pattern.CASE_INSENSITIVE
    );

    // Pre-release type ordering: dev < alpha < beta < rc < pre < stable
    private static final Map<String, Integer> PRERELEASE_TYPE_ORDER = Map.of(
            "dev", 0,
            "alpha", 1,
            "beta", 2,
            "rc", 3,
            "pre", 4,
            "", 0
    );

    protected final int timeout;
    protected final String name;

    protected VersionSource(String name, int timeoutSeconds) {
        this.timeout = timeoutSeconds;
        this.name = name;
    }

    // ════════════════════════════ Records ════════════════════════════

    public record ReleaseAsset(String name, String downloadUrl, long size) {
    }

    public record ReleaseInfo(
            String version,
            String releaseNotes,
            String publishedAt,
            List<ReleaseAsset> assets,
            String sourceType,
            boolean prerelease,
            String currentReleasePublishedAt
    ) {
        public ReleaseInfo {
            assets = assets == null ? List.of() : assets;
            releaseNotes = releaseNotes == null ? "" : releaseNotes;
            publishedAt = publishedAt == null ? "" : publishedAt;
            sourceType = sourceType == null ? "" : sourceType;
            currentReleasePublishedAt = currentReleasePublishedAt == null ? "" : currentReleasePublishedAt;
        }

        public static ReleaseInfo empty(String version) {
            return new ReleaseInfo(version, "", "", List.of(), "", false, "");
        }
    }

    // ════════════════════════════ Abstract API ════════════════════════════

    /**
     * Fetch the latest release info.
     *
     * @param currentVersion the currently installed version (used for timestamp lookup)
     * @return the release info
     */
    public abstract ReleaseInfo fetchLatest(String currentVersion);

    /**
     * Convenience: fetch latest without a current version.
     */
    public ReleaseInfo fetchLatest() {
        return fetchLatest("");
    }

    /**
     * Fetch only the assets from the latest release.
     */
    public List<ReleaseAsset> fetchAssets() {
        return fetchLatest("").assets();
    }

    // ════════════════════════════ Version helpers ════════════════════════════

    /**
     * Return {@code true} when {@code version} looks like a pre-release (alpha/beta/rc/dev).
     */
    public static boolean isPrereleaseVersion(String version) {
        String normalized = version == null ? "" : version.strip();
        // Strip leading v/V
        if (!normalized.isEmpty() && (normalized.charAt(0) == 'v' || normalized.charAt(0) == 'V')) {
            normalized = normalized.substring(1);
        }
        return PRERELEASE_PATTERN.matcher(normalized).find();
    }

    /**
     * Remove the pre-release suffix so that {@code 0.2.0.beta1} becomes {@code 0.2.0}.
     */
    public static String stripPrereleaseSuffix(String version) {
        String normalized = version == null ? "" : version.strip();
        if (!normalized.isEmpty() && (normalized.charAt(0) == 'v' || normalized.charAt(0) == 'V')) {
            normalized = normalized.substring(1);
        }
        Matcher m = BASE_VERSION_PATTERN.matcher(normalized);
        if (m.find()) {
            return m.group(1);
        }
        return normalized;
    }

    /**
     * Total-order key so that newer versions sort higher.
     *
     * <p>Ordering rules:
     * <ul>
     *   <li>Base version compared numerically first ({@code 0.2.3} > {@code 0.2.2}).</li>
     *   <li>At the same base, a stable release ranks above any pre-release
     *       ({@code 0.2.3} > {@code 0.2.3.beta1}).</li>
     *   <li>Among pre-releases at the same base, the pre-release type decides first:
     *       dev < alpha < beta < rc < pre.</li>
     *   <li>Within the same pre-release type, a larger number is newer
     *       ({@code 0.2.3.beta2} > {@code 0.2.3.beta1}).</li>
     * </ul>
     *
     * @return a comparator key (list of int arrays: baseKey, preTypeRank, preNum)
     */
    public static Comparator<String> releaseSortComparator() {
        return (v1, v2) -> {
            int[] k1 = releaseSortKey(v1);
            int[] k2 = releaseSortKey(v2);
            for (int i = 0; i < Math.max(k1.length, k2.length); i++) {
                int a = i < k1.length ? k1[i] : 0;
                int b = i < k2.length ? k2[i] : 0;
                if (a != b) return Integer.compare(a, b);
            }
            return 0;
        };
    }

    /**
     * Compute the sort key for a version string.
     *
     * @return an int array encoding [baseKey..., preTypeRank, preNum]
     */
    public static int[] releaseSortKey(String version) {
        String normalized = version == null ? "" : version.strip();
        if (!normalized.isEmpty() && (normalized.charAt(0) == 'v' || normalized.charAt(0) == 'V')) {
            normalized = normalized.substring(1);
        }
        String base = stripPrereleaseSuffix(normalized);
        List<Integer> baseKeyList = new ArrayList<>();
        Matcher numMatcher = NUMERIC_PATTERN.matcher(base);
        while (numMatcher.find()) {
            baseKeyList.add(Integer.parseInt(numMatcher.group()));
        }
        if (baseKeyList.isEmpty()) {
            baseKeyList.add(0);
        }
        boolean isPre = isPrereleaseVersion(normalized);
        int preTypeRank;
        if (!isPre) {
            preTypeRank = 5;
        } else {
            String preType = detectPrereleaseType(normalized);
            preTypeRank = PRERELEASE_TYPE_ORDER.getOrDefault(preType, 0);
        }
        int preNum = 0;
        if (isPre) {
            Matcher m = PRERELEASE_NUM_PATTERN.matcher(normalized);
            if (m.find()) {
                preNum = Integer.parseInt(m.group(1));
            }
        }
        int[] result = new int[baseKeyList.size() + 2];
        for (int i = 0; i < baseKeyList.size(); i++) {
            result[i] = baseKeyList.get(i);
        }
        result[baseKeyList.size()] = preTypeRank;
        result[baseKeyList.size() + 1] = preNum;
        return result;
    }

    /**
     * Parse an ISO 8601 release timestamp and normalize it to UTC.
     *
     * @throws IllegalArgumentException when the timestamp is invalid
     */
    public static OffsetDateTime releaseTimestampKey(String value) {
        String normalized = value == null ? "" : value.strip();
        if (normalized.endsWith("Z") || normalized.endsWith("z")) {
            normalized = normalized.substring(0, normalized.length() - 1) + "+00:00";
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Release timestamp is missing.");
        }
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(normalized);
            return parsed.withOffsetSameInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid release timestamp: " + value, e);
        }
    }

    /**
     * Return the lowercase pre-release type marker found in {@code version}.
     *
     * @return one of {@code "dev"}, {@code "alpha"}, {@code "beta"}, {@code "rc"},
     *         {@code "pre"}, or {@code ""} for single-letter forms.
     */
    static String detectPrereleaseType(String version) {
        String lowered = version == null ? "" : version.toLowerCase();
        for (String marker : List.of("dev", "alpha", "beta", "rc", "pre")) {
            if (lowered.contains(marker)) {
                return marker;
            }
        }
        // Check single-letter forms
        if (Pattern.compile("(?<![a-z])a(?=\\d|[.\\-_])").matcher(lowered).find()) {
            return "alpha";
        }
        if (Pattern.compile("(?<![a-z])b(?=\\d|[.\\-_])").matcher(lowered).find()) {
            return "beta";
        }
        return "";
    }

    // ════════════════════════════ Shared parsing helpers ════════════════════════════

    /**
     * Clean a raw version string by extracting the numeric + pre-release suffix.
     */
    protected static String cleanVersion(String raw) {
        String cleaned = raw == null ? "" : raw.strip();
        if (!cleaned.isEmpty() && (cleaned.charAt(0) == 'v' || cleaned.charAt(0) == 'V')) {
            cleaned = cleaned.substring(1);
        }
        Matcher m = CLEAN_VERSION_PATTERN.matcher(cleaned);
        return m.find() ? m.group() : "";
    }

    /**
     * Return the best (newest) version from a list of text values.
     */
    protected static String bestVersionFromTexts(List<String> values) {
        List<String> versions = new ArrayList<>();
        for (String v : values) {
            String cleaned = cleanVersion(v);
            if (!cleaned.isEmpty()) {
                versions.add(cleaned);
            }
        }
        if (versions.isEmpty()) {
            return "";
        }
        return versions.stream().max(releaseSortComparator()).orElse("");
    }

    /**
     * Resolve a release version while treating release metadata as canonical.
     */
    @SuppressWarnings("unchecked")
    protected static String bestVersionFromReleaseData(Map<String, Object> data, List<?> assetsRaw) {
        // Prefer explicit tag/version field
        for (String key : List.of("tag_name", "tag", "version")) {
            String version = cleanVersion(String.valueOf(data.getOrDefault(key, "")));
            if (!version.isEmpty()) {
                return version;
            }
        }
        // Then try the release name
        String releaseNameVersion = cleanVersion(String.valueOf(data.getOrDefault("name", "")));
        if (!releaseNameVersion.isEmpty()) {
            return releaseNameVersion;
        }
        // Last resort: best from asset names
        List<String> assetNames = new ArrayList<>();
        for (Object item : assetsRaw) {
            if (item instanceof Map<?, ?> m) {
                Object nameObj = m.get("name");
                if (nameObj != null) {
                    assetNames.add(String.valueOf(nameObj));
                }
            }
        }
        return bestVersionFromTexts(assetNames);
    }

    protected static boolean isDraftEntry(Map<String, Object> data) {
        Object draft = data.get("draft");
        return Boolean.TRUE.equals(draft);
    }

    protected static boolean isPrereleaseEntry(Map<String, Object> data) {
        return Boolean.TRUE.equals(data.get("prerelease"))
                || Boolean.TRUE.equals(data.get("is_prerelease"))
                || Boolean.TRUE.equals(data.get("draft"));
    }

    /**
     * Normalise a list-API response that may be wrapped in a dict.
     *
     * @return the unwrapped list, or {@code null} when the shape is unrecognised
     */
    @SuppressWarnings("unchecked")
    protected static List<?> unwrapList(Object raw) {
        if (raw instanceof List<?> list) {
            return list;
        }
        if (raw instanceof Map<?, ?> map) {
            for (String key : List.of("data", "items", "releases", "results", "value")) {
                Object candidate = map.get(key);
                if (candidate instanceof List<?> l) {
                    return l;
                }
            }
        }
        return null;
    }

    /**
     * Return {@code url} with query parameters added without dropping existing ones.
     */
    protected static String withQueryParams(String url, Map<String, String> params) {
        URI uri = URI.create(url);
        String existingQuery = uri.getQuery();
        StringBuilder query = new StringBuilder();
        if (existingQuery != null && !existingQuery.isEmpty()) {
            query.append(existingQuery);
            query.append("&");
        }
        boolean first = true;
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (!first) query.append("&");
            query.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8));
            query.append("=");
            query.append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            first = false;
        }
        String newQuery = query.toString();
        return uri.getScheme() + "://" + uri.getAuthority() + uri.getPath()
                + (newQuery.isEmpty() ? "" : "?" + newQuery)
                + (uri.getFragment() == null ? "" : "#" + uri.getFragment());
    }

    // ════════════════════════════ HTTP fetch ════════════════════════════

    /**
     * Fetch JSON from a URL.
     */
    @SuppressWarnings("unchecked")
    protected Map<String, Object> fetchJson(String url, Map<String, String> headers) {
        try {
            return mapper.readValue(fetchText(url, headers), Map.class);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse JSON from " + url, e);
        }
    }

    /**
     * Fetch text content from a URL.
     */
    protected String fetchText(String url, Map<String, String> headers) {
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
            HttpResponse<String> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
            if (e instanceof RuntimeException re) throw re;
            throw new RuntimeException("Network error when requesting " + url + ": " + e.getMessage(), e);
        }
    }

    /**
     * Parse a single release dict. Override in subclasses.
     */
    protected abstract ReleaseInfo parseRelease(Map<String, Object> data);

    // ════════════════════════════ List fetching ════════════════════════════

    /**
     * Fetch the releases list and return the newest entry (incl. pre-releases).
     */
    @SuppressWarnings("unchecked")
    protected ReleaseInfo fetchNewestFromList(String listUrl, Map<String, String> headers, String currentVersion) {
        ReleaseInfo best = null;
        OffsetDateTime bestKey = null;
        String currentPublishedAt = "";
        String normalizedCurrent = cleanVersion(currentVersion);

        for (int page = 1; page <= MAX_RELEASE_PAGES; page++) {
            String pageUrl = withQueryParams(listUrl, Map.of("per_page", String.valueOf(RELEASES_PER_PAGE), "page", String.valueOf(page)));
            Object raw;
            try {
                raw = fetchJson(pageUrl, headers);
            } catch (Exception e) {
                log.warn("Failed to fetch releases list from {} (falling back to /latest): {}",
                        pageUrl, e.getMessage());
                if (best != null) {
                    best = new ReleaseInfo(best.version(), best.releaseNotes(), best.publishedAt(),
                            best.assets(), best.sourceType(), best.prerelease(), currentPublishedAt);
                }
                return best;
            }
            List<?> entries = unwrapList(raw);
            if (entries == null) {
                if (best != null) {
                    best = new ReleaseInfo(best.version(), best.releaseNotes(), best.publishedAt(),
                            best.assets(), best.sourceType(), best.prerelease(), currentPublishedAt);
                }
                return best;
            }
            for (Object entry : entries) {
                if (!(entry instanceof Map<?, ?> entryMap) || isDraftEntry((Map<String, Object>) entryMap)) {
                    continue;
                }
                ReleaseInfo release = parseRelease((Map<String, Object>) entryMap);
                if (release == null) {
                    continue;
                }
                try {
                    OffsetDateTime key = releaseTimestampKey(release.publishedAt());
                    if (best == null || bestKey == null || key.isAfter(bestKey)) {
                        best = release;
                        bestKey = key;
                    }
                    if (!normalizedCurrent.isEmpty() && release.version().equals(normalizedCurrent)) {
                        currentPublishedAt = release.publishedAt();
                    }
                } catch (IllegalArgumentException e) {
                    log.warn("Skipping release without a valid timestamp: {}", e.getMessage());
                }
            }
            if (entries.size() < RELEASES_PER_PAGE) {
                break;
            }
        }
        if (best != null) {
            best = new ReleaseInfo(best.version(), best.releaseNotes(), best.publishedAt(),
                    best.assets(), best.sourceType(), best.prerelease(), currentPublishedAt);
        }
        return best;
    }

    /**
     * Find the installed Release timestamp when list pagination cannot.
     */
    protected String fetchReleaseTimestampByTag(String releasesUrl, Map<String, String> headers, String currentVersion) {
        String normalized = cleanVersion(currentVersion);
        if (normalized.isEmpty()) {
            return "";
        }
        for (String tag : List.of(normalized, "v" + normalized, "release_" + normalized)) {
            try {
                Map<String, Object> data = fetchJson(
                        releasesUrl + "/tags/" + URLEncoder.encode(tag, StandardCharsets.UTF_8),
                        headers);
                if (!(data instanceof Map)) continue;
                ReleaseInfo release = parseRelease(data);
                if (release == null || !release.version().equals(normalized)) {
                    continue;
                }
                try {
                    releaseTimestampKey(release.publishedAt());
                } catch (IllegalArgumentException e) {
                    continue;
                }
                return release.publishedAt();
            } catch (Exception e) {
                log.debug("Failed to fetch release tag {}: {}", tag, e.getMessage());
            }
        }
        return "";
    }

    // ════════════════════════════ GitHubReleasesSource ════════════════════════════

    /**
     * Version source for GitHub releases.
     */
    public static class GitHubReleasesSource extends VersionSource {
        private final String apiUrl;
        private final String token;
        private final String listUrl;

        public GitHubReleasesSource(String owner, String repo, String token, String apiUrl, int timeoutSeconds) {
            super(repo, timeoutSeconds);
            this.apiUrl = apiUrl != null && !apiUrl.isEmpty()
                    ? apiUrl
                    : GITHUB_API.replace("{owner}", owner).replace("{repo}", repo);
            this.token = token == null ? "" : token;
            this.listUrl = withQueryParams(
                    this.apiUrl.endsWith("/latest") ? this.apiUrl.substring(0, this.apiUrl.length() - "/latest".length()) : this.apiUrl,
                    Map.of("per_page", "100"));
        }

        public GitHubReleasesSource(String owner, String repo, String token) {
            this(owner, repo, token, "", DEFAULT_TIMEOUT_SECONDS);
        }

        @Override
        public ReleaseInfo fetchLatest(String currentVersion) {
            Map<String, String> headers = buildHeaders();
            ReleaseInfo release = fetchNewestFromList(listUrl, headers, currentVersion);
            if (release != null) {
                if (!currentVersion.isEmpty() && release.currentReleasePublishedAt().isEmpty()) {
                    String ts = fetchReleaseTimestampByTag(
                            apiUrl.endsWith("/latest") ? apiUrl.substring(0, apiUrl.length() - "/latest".length()) : apiUrl,
                            headers, currentVersion);
                    release = new ReleaseInfo(release.version(), release.releaseNotes(), release.publishedAt(),
                            release.assets(), release.sourceType(), release.prerelease(), ts);
                }
                return release;
            }
            // Fallback to /latest (stable-only)
            Map<String, Object> data = fetchJson(apiUrl, headers);
            release = parseRelease(data);
            if (release == null) {
                throw new RuntimeException("GitHub release tag_name is missing or empty.");
            }
            if (release.version().equals(cleanVersion(currentVersion))) {
                release = new ReleaseInfo(release.version(), release.releaseNotes(), release.publishedAt(),
                        release.assets(), release.sourceType(), release.prerelease(), release.publishedAt());
            } else if (!currentVersion.isEmpty()) {
                String ts = fetchReleaseTimestampByTag(
                        apiUrl.endsWith("/latest") ? apiUrl.substring(0, apiUrl.length() - "/latest".length()) : apiUrl,
                        headers, currentVersion);
                release = new ReleaseInfo(release.version(), release.releaseNotes(), release.publishedAt(),
                        release.assets(), release.sourceType(), release.prerelease(), ts);
            }
            return release;
        }

        @SuppressWarnings("unchecked")
        @Override
        protected ReleaseInfo parseRelease(Map<String, Object> data) {
            String publishedAt = strOrEmpty(data.get("published_at"), strOrEmpty(data.get("created_at")));
            String body = strOrEmpty(data.get("body"));
            boolean prerelease = isPrereleaseEntry(data);
            List<?> assetsRaw = (List<?>) data.getOrDefault("assets", List.of());
            String version = bestVersionFromReleaseData(data, assetsRaw);
            if (version.isEmpty()) {
                return null;
            }
            List<ReleaseAsset> assets = new ArrayList<>();
            for (Object item : assetsRaw) {
                if (item instanceof Map<?, ?> m && m.get("name") != null) {
                    assets.add(new ReleaseAsset(
                            String.valueOf(m.get("name")),
                            String.valueOf(m.get("browser_download_url")),
                            toLong(m.get("size"))
                    ));
                }
            }
            return new ReleaseInfo(version, body, publishedAt, assets, "github", prerelease, "");
        }

        private Map<String, String> buildHeaders() {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Accept", "application/json");
            headers.put("User-Agent", name + "-Updater/" + Version.VERSION);
            if (!token.isEmpty()) {
                headers.put("Authorization", "Bearer " + token);
            }
            return headers;
        }
    }

    // ════════════════════════════ GitCodeReleasesSource ════════════════════════════

    /**
     * Version source for GitCode releases.
     */
    public static class GitCodeReleasesSource extends VersionSource {
        private final String apiUrl;
        private final String accessToken;
        private final String listUrl;

        public GitCodeReleasesSource(String owner, String repo, String accessToken, String apiUrl, int timeoutSeconds) {
            super(repo, timeoutSeconds);
            this.apiUrl = apiUrl != null && !apiUrl.isEmpty()
                    ? apiUrl
                    : GITCODE_API.replace("{owner}", owner).replace("{repo}", repo);
            this.accessToken = accessToken == null ? "" : accessToken;
            this.listUrl = withQueryParams(
                    this.apiUrl.endsWith("/latest") ? this.apiUrl.substring(0, this.apiUrl.length() - "/latest".length()) : this.apiUrl,
                    Map.of("per_page", "100"));
        }

        public GitCodeReleasesSource(String owner, String repo, String accessToken) {
            this(owner, repo, accessToken, "", DEFAULT_TIMEOUT_SECONDS);
        }

        @Override
        public ReleaseInfo fetchLatest(String currentVersion) {
            Map<String, String> headers = buildHeaders();
            ReleaseInfo release = fetchNewestFromList(listUrl, headers, currentVersion);
            if (release != null) {
                if (!currentVersion.isEmpty() && release.currentReleasePublishedAt().isEmpty()) {
                    String ts = fetchReleaseTimestampByTag(
                            apiUrl.endsWith("/latest") ? apiUrl.substring(0, apiUrl.length() - "/latest".length()) : apiUrl,
                            headers, currentVersion);
                    release = new ReleaseInfo(release.version(), release.releaseNotes(), release.publishedAt(),
                            release.assets(), release.sourceType(), release.prerelease(), ts);
                }
                return release;
            }
            Map<String, Object> data = fetchJson(apiUrl, headers);
            if (!(data instanceof Map)) {
                throw new RuntimeException("Unexpected GitCode API response type: " + data.getClass());
            }
            release = parseRelease(data);
            if (release == null) {
                throw new RuntimeException("GitCode release tag_name is missing or empty.");
            }
            if (release.version().equals(cleanVersion(currentVersion))) {
                release = new ReleaseInfo(release.version(), release.releaseNotes(), release.publishedAt(),
                        release.assets(), release.sourceType(), release.prerelease(), release.publishedAt());
            } else if (!currentVersion.isEmpty()) {
                String ts = fetchReleaseTimestampByTag(
                        apiUrl.endsWith("/latest") ? apiUrl.substring(0, apiUrl.length() - "/latest".length()) : apiUrl,
                        headers, currentVersion);
                release = new ReleaseInfo(release.version(), release.releaseNotes(), release.publishedAt(),
                        release.assets(), release.sourceType(), release.prerelease(), ts);
            }
            return release;
        }

        @SuppressWarnings("unchecked")
        @Override
        protected ReleaseInfo parseRelease(Map<String, Object> data) {
            String releaseNotes = strOrEmpty(data.get("body"), strOrEmpty(data.get("description")));
            String publishedAt = strOrEmpty(data.get("published_at"), strOrEmpty(data.get("created_at")));
            boolean prerelease = isPrereleaseEntry(data);
            List<?> assetsRaw = (List<?>) data.getOrDefault("assets", List.of());
            String version = bestVersionFromReleaseData(data, assetsRaw);
            if (version.isEmpty()) {
                return null;
            }
            List<ReleaseAsset> assets = new ArrayList<>();
            for (Object item : assetsRaw) {
                if (item instanceof Map<?, ?> m && m.get("name") != null) {
                    String downloadUrl = strOrEmpty(m.get("url"), strOrEmpty(m.get("browser_download_url")));
                    assets.add(new ReleaseAsset(
                            String.valueOf(m.get("name")),
                            downloadUrl,
                            toLong(m.get("size"))
                    ));
                }
            }
            return new ReleaseInfo(version, releaseNotes, publishedAt, assets, "gitcode", prerelease, "");
        }

        private Map<String, String> buildHeaders() {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Accept", "application/json");
            headers.put("User-Agent", name + "-Updater/" + Version.VERSION);
            if (!accessToken.isEmpty()) {
                headers.put("PRIVATE-TOKEN", accessToken);
            }
            return headers;
        }
    }

    // ════════════════════════════ PyPIVersionSource ════════════════════════════

    /**
     * Version source for PyPI simple API.
     */
    public static class PyPIVersionSource extends VersionSource {
        private final String baseUrl;
        private final String apiUrl;

        public PyPIVersionSource(String packageName, String mirror, int timeoutSeconds) {
            super(packageName, timeoutSeconds);
            if (mirror != null && !mirror.isEmpty()) {
                this.baseUrl = mirror.endsWith("/") ? mirror.substring(0, mirror.length() - 1) : mirror;
                this.apiUrl = this.baseUrl + "/" + "simple/" + packageName + "/";
            } else {
                this.baseUrl = "https://pypi.org";
                this.apiUrl = PYPI_SIMPLE_API.replace("{package}", packageName);
            }
        }

        public PyPIVersionSource(String packageName) {
            this(packageName, "", DEFAULT_TIMEOUT_SECONDS);
        }

        @Override
        public ReleaseInfo fetchLatest(String currentVersion) {
            Map<String, Object> data = fetchSimpleJson();
            if (data == null) {
                throw new RuntimeException("Failed to fetch PyPI simple API response.");
            }
            Object filesObj = data.get("files");
            List<?> files = filesObj instanceof List<?> l ? l : List.of();

            // Filter .whl entries
            List<Map<String, Object>> whlEntries = new ArrayList<>();
            for (Object f : files) {
                if (f instanceof Map<?, ?> fm) {
                    String filename = String.valueOf(fm.get("filename"));
                    if (filename.endsWith(".whl")) {
                        whlEntries.add((Map<String, Object>) fm);
                    }
                }
            }
            if (whlEntries.isEmpty()) {
                throw new RuntimeException("No .whl files found in PyPI simple API response.");
            }

            // Parse versions from wheel filenames: <package>-<version>-<...>.whl
            Pattern versionPattern = Pattern.compile(
                    Pattern.quote(name) + "-([\\d.]+(?:[.\\-_]?(?:alpha|beta|rc|dev|pre|a|b)(?:\\.?\\d+)?)*)-",
                    Pattern.CASE_INSENSITIVE);
            List<String> versions = new ArrayList<>();
            for (Map<String, Object> entry : whlEntries) {
                String fn = String.valueOf(entry.getOrDefault("filename", ""));
                Matcher m = versionPattern.matcher(fn);
                if (m.find()) {
                    versions.add(m.group(1));
                }
            }
            if (versions.isEmpty()) {
                throw new RuntimeException("Could not parse any version from .whl filenames.");
            }

            // Pick the newest version overall, including pre-releases
            String latestVersion = versions.stream().max(releaseSortComparator()).orElse("");
            List<Map<String, Object>> latestWhls = new ArrayList<>();
            for (Map<String, Object> e : whlEntries) {
                if (String.valueOf(e.getOrDefault("filename", "")).contains(latestVersion)) {
                    latestWhls.add(e);
                }
            }
            Map<String, Object> latestWhl = latestWhls.isEmpty() ? whlEntries.get(whlEntries.size() - 1)
                    : latestWhls.get(latestWhls.size() - 1);

            String publishedAt = strOrEmpty(latestWhl.get("upload-time"));
            List<ReleaseAsset> assets = new ArrayList<>();
            for (Map<String, Object> e : whlEntries) {
                assets.add(new ReleaseAsset(
                        String.valueOf(e.getOrDefault("filename", "")),
                        resolveUrl(strOrEmpty(e.get("url"))),
                        toLong(e.get("size"))
                ));
            }
            return new ReleaseInfo(latestVersion, "", publishedAt, assets, "pypi", false, "");
        }

        @Override
        protected ReleaseInfo parseRelease(Map<String, Object> data) {
            throw new UnsupportedOperationException("PyPIVersionSource does not use parseRelease");
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> fetchSimpleJson() {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(apiUrl))
                        .timeout(Duration.ofSeconds(timeout))
                        .header("Accept", "application/vnd.pypi.simple.v1+json")
                        .GET()
                        .build();
                HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.min(timeout, 10)))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() >= 400) {
                    return fetchSimpleHtml();
                }
                return mapper.readValue(resp.body(), Map.class);
            } catch (Exception e) {
                return fetchSimpleHtml();
            }
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> fetchSimpleHtml() {
            String raw = fetchText(apiUrl, null);
            Pattern linkPattern = Pattern.compile(
                    "<a\\s+(?:[^>]*?\\s+)?href=\"([^\"]*)\"[^>]*>([^<]+)</a>");
            Matcher m = linkPattern.matcher(raw);
            List<Map<String, String>> files = new ArrayList<>();
            while (m.find()) {
                String href = m.group(1);
                String text = m.group(2).strip();
                if (text.isEmpty()) continue;
                Map<String, String> file = new LinkedHashMap<>();
                file.put("filename", text);
                file.put("url", href);
                files.add(file);
            }
            return Map.of("files", files);
        }

        private String resolveUrl(String url) {
            if (url.isEmpty()) return "";
            try {
                URI base = URI.create(baseUrl + "/");
                URI resolved = base.resolve(url);
                return resolved.toString();
            } catch (Exception e) {
                return url;
            }
        }
    }

    // ════════════════════════════ Utility ════════════════════════════

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String strOrEmpty(Object value, String fallback) {
        String s = value == null ? "" : String.valueOf(value);
        return s.isEmpty() ? fallback : s;
    }

    private static long toLong(Object value) {
        if (value instanceof Number n) return n.longValue();
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.strip());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }
}
