/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import java.util.Locale;
import java.util.Set;

/**
 * Small free-function helpers from
 * {@code jiuwenswarm/server/runtime/skill/skill_manager.py}.
 *
 * <p>Mirrors the two dependency-free validators that sit between the
 * exception classes and the larger {@code SkillManager} body. The
 * class is structured as a static utility so callers can import a
 * single name without pulling in the network / async stack.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #isValidHttpMirrorUrl(String)} (mirrors
 *       {@code _is_valid_http_mirror_url}): migrated.</li>
 *   <li>{@link #envBool(String, boolean)} (mirrors
 *       {@code _env_bool}): migrated.</li>
 *   <li>The transactional local catalog uses these validators; optional
 *       marketplace providers remain explicit capabilities.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillManagerValidation {

    /** Truthy env-var values that opt a flag in. */
    public static final Set<String> TRUTHY_ENV_VALUES =
            Set.of("1", "true", "yes", "on", "enabled");

    private SkillManagerValidation() {
    }

    /**
     * Return true when {@code url} is a plausible http(s) mirror base.
     * Mirrors Python's {@code _is_valid_http_mirror_url}.
     */
    public static boolean isValidHttpMirrorUrl(String url) {
        if (url == null) {
            return false;
        }
        String s = url.trim();
        if (s.isEmpty() || s.length() > 2048) {
            return false;
        }
        try {
            java.net.URI u = java.net.URI.create(s);
            String scheme = u.getScheme();
            if (scheme == null
                    || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            return u.getHost() != null && !u.getHost().isEmpty();
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Read a boolean environment variable with a safe fallback. Mirrors
     * Python's {@code _env_bool}.
     */
    public static boolean envBool(String name, boolean defaultValue) {
        String raw = System.getenv(name);
        if (raw == null) {
            return defaultValue;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return defaultValue;
        }
        return TRUTHY_ENV_VALUES.contains(v);
    }
}
