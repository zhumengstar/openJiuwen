/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.security.SecureRandom;
import java.time.Instant;

/**
 * Generates a unique task id of the form
 * {@code sd_<unix-timestamp>_<8-hex-char>}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py:generate_task_id}.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Method: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevTaskId {

    private static final SecureRandom RANDOM = new SecureRandom();

    private SkillDevTaskId() {
    }

    /**
     * Build a fresh {@code sd_<ts>_<rand>} task id. Mirrors Python's
     * {@code generate_task_id}.
     */
    public static String generate() {
        long ts = Instant.now().getEpochSecond();
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        sb.append("sd_").append(ts).append('_');
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
