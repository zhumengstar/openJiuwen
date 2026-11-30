/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SkillNet-specific exception types and error mapping helpers.
 *
 * <p>Mirrors the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skill_manager.py}:
 * <ul>
 *   <li>{@link SkillNetEmptyDownloadError} (~10 lines)</li>
 *   <li>{@link SkillNetInstallError} (~15 lines)</li>
 *   <li>{@link #mapGithubApiError(Exception)} (~15 lines)</li>
 *   <li>The {@code SKILLNET_DOWNLOAD_TIMEOUT} / {@code SKILLNET_MAX_RETRIES}
 *       constants and {@link #freeSearchProxyUrlEnv} /
 *       {@link #freeSearchSslVerifyEnv} env-var names.</li>
 * </ul>
 *
 * <p>The local catalog is implemented independently. These types belong to the
 * optional SkillNet provider, which remains unavailable until its trust and
 * transport adapter is explicitly configured.
 *
 * @since 0.2.5
 */
public final class SkillNetExceptions {

    /** Default per-request timeout for SkillNet downloads. */
    public static final int SKILLNET_DOWNLOAD_TIMEOUT = readIntEnv("SKILLNET_DOWNLOAD_TIMEOUT", 60);

    /** Default retry count for SkillNet downloads. */
    public static final int SKILLNET_MAX_RETRIES = readIntEnv("SKILLNET_MAX_RETRIES", 3);

    /** Env var name for the free-search proxy URL override. */
    public static final String FREE_SEARCH_PROXY_URL_ENV = "FREE_SEARCH_PROXY_URL";

    /** Env var name for the free-search SSL verify flag. */
    public static final String FREE_SEARCH_SSL_VERIFY_ENV = "FREE_SEARCH_SSL_VERIFY";

    /** Env var keys the SkillNet client reads for proxy settings. */
    public static final String[] SKILLNET_PROXY_ENV_KEYS = {
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
            "http_proxy", "https_proxy", "all_proxy"
    };

    /** Env var keys the SkillNet client reads for no-proxy overrides. */
    public static final String[] SKILLNET_NO_PROXY_ENV_KEYS = {"NO_PROXY", "no_proxy"};

    /** Detail-key for the empty-download path returned by {@code skillnet-ai.download()}. */
    public static final String EMPTY_DOWNLOAD_DETAIL_KEY = "skills.skillNet.errors.emptyDownloadResult";

    /** Detail-key for {@code 404} from the GitHub API. */
    public static final String GITHUB_NOT_FOUND_DETAIL_KEY = "skills.skillNet.errors.githubNotFound";

    /** Detail-key for {@code 403} from the GitHub API. */
    public static final String GITHUB_FORBIDDEN_DETAIL_KEY = "skills.skillNet.errors.githubForbidden";

    /** Detail-key for any other GitHub API error. */
    public static final String GITHUB_OTHER_ERROR_DETAIL_KEY = "skills.skillNet.errors.githubOther";

    private SkillNetExceptions() {
    }

    private static int readIntEnv(String name, int def) {
        String v = System.getenv(name);
        if (v == null || v.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    // ==================== Exception types ====================

    /**
     * Raised when {@code skillnet-ai.download()} returns {@code null}.
     * Mirrors Python's {@code SkillNetEmptyDownloadError}.
     */
    public static class SkillNetEmptyDownloadError extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String githubContext;

        public SkillNetEmptyDownloadError() {
            this("");
        }

        public SkillNetEmptyDownloadError(String githubContext) {
            super((githubContext == null || githubContext.trim().isEmpty())
                    ? "empty download path" : githubContext.trim());
            this.githubContext = (githubContext == null) ? "" : githubContext.trim();
        }

        public String getGithubContext() {
            return githubContext;
        }

        public String getDetailKey() {
            return EMPTY_DOWNLOAD_DETAIL_KEY;
        }

        /**
         * Frontend i18n detail params. Mirrors Python's {@code detail_params}
         * ({@code {"hint": "<truncated github context>"}}).
         */
        public Map<String, Object> getDetailParams() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hint", githubContext.isEmpty() ? "" : "\n" + githubContext.substring(0,
                    Math.min(githubContext.length(), 800)));
            return Collections.unmodifiableMap(out);
        }
    }

    /**
     * Installation failure carrying an i18n detail-key + raw detail for
     * the front end to localize. Mirrors Python's
     * {@code SkillNetInstallError}.
     */
    public static class SkillNetInstallError extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String detailKey;
        private final String detail;
        private final Map<String, Object> detailParams;

        public SkillNetInstallError(String detailKey) {
            this(detailKey, "", null);
        }

        public SkillNetInstallError(String detailKey, String detail) {
            this(detailKey, detail, null);
        }

        public SkillNetInstallError(String detailKey, String detail,
                                    Map<String, Object> detailParams) {
            super(detail == null || detail.isEmpty() ? (detailKey == null ? "" : detailKey)
                    : detail);
            this.detailKey = detailKey == null ? "" : detailKey;
            this.detail = detail == null ? "" : detail.trim();
            this.detailParams = detailParams == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(detailParams));
        }

        public String getDetailKey() {
            return detailKey;
        }

        public String getDetail() {
            return detail;
        }

        public Map<String, Object> getDetailParams() {
            return detailParams;
        }
    }

    // ==================== Error mapping ====================

    /**
     * Map a {@code GitHubAPIError}-like exception to a
     * {@link SkillNetInstallError} carrying the right i18n detail key.
     * Mirrors Python's {@code _map_github_api_error}.
     */
    public static SkillNetInstallError mapGithubApiError(Exception exc) {
        int status = readStatusCode(exc);
        String raw = exc == null ? "" : String.valueOf(exc).trim();
        String detailKey;
        if (status == 404) {
            detailKey = GITHUB_NOT_FOUND_DETAIL_KEY;
        } else if (status == 403) {
            detailKey = GITHUB_FORBIDDEN_DETAIL_KEY;
        } else {
            detailKey = GITHUB_OTHER_ERROR_DETAIL_KEY;
        }
        return new SkillNetInstallError(detailKey, raw);
    }

    private static int readStatusCode(Exception exc) {
        if (exc == null) {
            return 0;
        }
        // Try Python-style attribute first ("status_code"), then the
        // Java getter variants. We do not require the SDK to expose a
        // specific shape.
        String[] accessors = {"status_code", "getStatusCode", "getStatus",
                "status", "getHttpStatus"};
        for (String name : accessors) {
            try {
                Object v = exc.getClass().getMethod(name).invoke(exc);
                if (v instanceof Number n) {
                    return n.intValue();
                }
                if (v != null) {
                    try {
                        return Integer.parseInt(v.toString());
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                // try next
            }
        }
        return 0;
    }
}
