/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SkillDev RPC method enum + dispatch table.
 *
 * <p>Mirrors the {@code _METHOD_DISPATCH} dict + the seven
 * {@code SKILLDEV_*} {@code ReqMethod} values from Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/service.py}.
 *
 * <p>The Java {@code ReqMethod} enum in
 * {@code com.openjiuwen.swarm.common.schema.ReqMethod} does not yet
 * carry the {@code SKILLDEV_*} values, so this port introduces them as
 * a stand-alone enum. A future commit may merge the new entries into
 * the common {@code ReqMethod} (per AGENTS.md 5.2's preference for
 * single source of truth).
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Enum + dispatch: migrated.</li>
 *   <li>{@code SkillDevService} class body: blocked (depends on the
 *       pipeline + state + agent-core SDK).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevMethod {

    private SkillDevMethod() {
    }

    /**
     * Mirrors the {@code SKILLDEV_*} {@code ReqMethod} values in the
     * Python source. Each value carries the wire method name and the
     * Java handler method name to dispatch to.
     */
    public enum Method {
        SKILLDEV_START("skilldev.start", "_handle_start"),
        SKILLDEV_RESPOND("skilldev.respond", "_handle_respond"),
        SKILLDEV_STATUS("skilldev.status", "_handle_status"),
        SKILLDEV_DOWNLOAD("skilldev.download", "_handle_download"),
        SKILLDEV_CANCEL("skilldev.cancel", "_handle_cancel"),
        SKILLDEV_FILE_LIST("skilldev.file.list", "_handle_file_list"),
        SKILLDEV_FILE_READ("skilldev.file.read", "_handle_file_read");

        private final String wireName;
        private final String handlerName;

        Method(String wireName, String handlerName) {
            this.wireName = wireName;
            this.handlerName = handlerName;
        }

        public String wireName() {
            return wireName;
        }

        public String handlerName() {
            return handlerName;
        }
    }

    /**
     * Static dispatch table mirroring Python's
     * {@code _METHOD_DISPATCH}. Keys are wire method names, values are
     * the corresponding Java handler method names.
     */
    public static final Map<String, String> METHOD_DISPATCH;

    static {
        Map<String, String> table = new LinkedHashMap<>();
        for (Method m : Method.values()) {
            table.put(m.wireName(), m.handlerName());
        }
        METHOD_DISPATCH = Collections.unmodifiableMap(table);
    }

    /**
     * Resolve the handler method name for a wire method name, or
     * {@code null} when the method is not in the dispatch table.
     * Mirrors Python's {@code _METHOD_DISPATCH.get(...)}.
     */
    public static String resolveHandler(String wireName) {
        return METHOD_DISPATCH.get(wireName);
    }

    /**
     * Resolve the enum value for a wire method name, or
     * {@code null} when the method is not in the dispatch table.
     * Used by {@code SkillDevService.handle} to drive the switch
     * statement on the typed enum rather than the wire name.
     */
    public static Method forWireName(String wireName) {
        if (wireName == null) {
            return null;
        }
        for (Method m : Method.values()) {
            if (m.wireName().equals(wireName)) {
                return m;
            }
        }
        return null;
    }
}
