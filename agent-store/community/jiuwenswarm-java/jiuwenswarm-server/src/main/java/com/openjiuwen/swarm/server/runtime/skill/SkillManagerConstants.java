/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import java.util.List;
import java.util.regex.Pattern;

/**
 * SkillManager module-level constants.
 *
 * <p>Mirrors the remaining module-level constants in Python's
 * {@code jiuwenswarm/server/runtime/skill/skill_manager.py}
 * (around lines 55-90). These are env-var name + regex + ordered
 * lists that other code in the SkillManager subsystem references.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All listed constants: migrated.</li>
 *   <li>Provider-specific constants are retained for optional integrations;
 *       the local catalog does not perform implicit network resolution.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillManagerConstants {

    private SkillManagerConstants() {
    }

    /** Env-var name for the SkillNet free-search SSL verify flag. */
    public static final String FREE_SEARCH_SSL_VERIFY_ENV = "FREE_SEARCH_SSL_VERIFY";

    /** Env-var keys SkillNet reads for the proxy URL. */
    public static final List<String> SKILLNET_PROXY_ENV_KEYS = List.of(
            "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
            "http_proxy", "https_proxy", "all_proxy");

    /** Env-var keys SkillNet reads for the no-proxy override. */
    public static final List<String> SKILLNET_NO_PROXY_ENV_KEYS =
            List.of("NO_PROXY", "no_proxy");

    /** Default no-proxy entry list (string form). */
    public static final String FREE_SEARCH_DEFAULT_NO_PROXY =
            "127.0.0.1,.huawei.com,localhost,local,.local,10.155.97.247,.myhuaweicloud.com";

    /**
     * Default Team Skills Hub market timeout (seconds). Mirrors the
     * Python {@code float(os.environ.get("TEAM_SKILLS_HUB_TIMEOUT", "60"))}.
     */
    public static final double TEAM_SKILLS_HUB_MARKET_TIMEOUT = readDoubleEnv(
            "TEAM_SKILLS_HUB_TIMEOUT", 60.0);

    /** Default Team Skills Hub base URL. */
    public static final String TEAM_SKILLS_HUB_BASE_URL_DEFAULT =
            "https://teamskills.openjiuwen.com";

    /** Default Team Skills Hub allow-list for download hosts. */
    public static final List<String> TEAM_SKILLS_HUB_DEFAULT_ALLOWED_DOWNLOAD_HOSTS = List.of(
            "openjiuwen-market.obs.*.myhuaweicloud.com",
            "127.0.0.1",
            "localhost");

    /** Default local import remote timeout (seconds). */
    public static final double IMPORT_LOCAL_REMOTE_TIMEOUT =
            readDoubleEnv("IMPORT_LOCAL_REMOTE_TIMEOUT", 60.0);

    /** Default local-import allow-list for download hosts. */
    public static final List<String> IMPORT_LOCAL_DEFAULT_ALLOWED_DOWNLOAD_HOSTS =
            List.of("*.obs.*.myhuaweicloud.com");

    /** Env-var name for the local-import forbidden-roots CSV. */
    public static final String IMPORT_LOCAL_FORBIDDEN_DIRS_ENV =
            "IMPORT_LOCAL_FORBIDDEN_DIRS";

    /**
     * SKILL.md front-matter regex. Mirrors Python's
     * {@code _SKILL_FRONTMATTER_RE}.
     */
    public static final Pattern SKILL_FRONTMATTER_RE = Pattern.compile(
            "^(?:\\s*\\n)*---\\s*\\n(.*?)\\n---\\s*\\n?(.*)",
            Pattern.DOTALL);

    /** Reciprocal-rank-fusion K for online search. */
    public static final int ONLINE_SEARCH_RRF_K = 60;

    /** Source ordering for online search results. */
    public static final java.util.Map<String, Integer> ONLINE_SEARCH_SOURCE_ORDER =
            java.util.Map.of("skillnet", 0, "clawhub", 1);

    private static double readDoubleEnv(String name, double defaultValue) {
        String v = System.getenv(name);
        if (v == null || v.isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }
}
