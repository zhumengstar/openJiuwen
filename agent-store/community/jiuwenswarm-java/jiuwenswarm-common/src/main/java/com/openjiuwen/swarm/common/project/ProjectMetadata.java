/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import com.openjiuwen.swarm.common.WorkMode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One versioned project entry persisted in {@code projects.json}.
 *
 * @since 0.2.5
 */
public record ProjectMetadata(
        String projectId,
        String name,
        String projectDir,
        boolean pinned,
        int pinOrder,
        boolean hidden,
        double createdAt,
        double updatedAt,
        String workMode,
        Map<String, Object> git) {

    /** Normalize mutable input and make nested metadata immutable. */
    public ProjectMetadata {
        projectId = text(projectId);
        name = text(name);
        projectDir = text(projectDir);
        pinOrder = pinned ? Math.max(1, pinOrder) : 0;
        workMode = WorkMode.normalizeWorkMode(workMode);
        git = git == null || git.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(git));
    }

    /** Convert to the Python-compatible persisted/public shape. */
    public Map<String, Object> toMap() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("project_id", projectId);
        value.put("name", name);
        value.put("project_dir", projectDir);
        value.put("pinned", pinned);
        value.put("pin_order", pinOrder);
        value.put("hidden", hidden);
        value.put("created_at", createdAt);
        value.put("updated_at", updatedAt);
        value.put("work_mode", workMode);
        value.put("git", git);
        return value;
    }

    /** Parse one persisted project entry. */
    public static ProjectMetadata fromMap(Map<String, Object> value) {
        return new ProjectMetadata(text(value.get("project_id")), text(value.get("name")),
                text(value.get("project_dir")), bool(value.get("pinned")), integer(value.get("pin_order")),
                bool(value.get("hidden")), number(value.get("created_at")), number(value.get("updated_at")),
                WorkMode.normalizeWorkMode(value.get("work_mode")), map(value.get("git")));
    }

    /** Return a copy with a changed display name. */
    public ProjectMetadata withName(String value, double now) {
        return new ProjectMetadata(projectId, value, projectDir, pinned, pinOrder, hidden,
                createdAt, now, workMode, git);
    }

    /** Return a copy with a changed visibility. */
    public ProjectMetadata withHidden(boolean value, double now) {
        return new ProjectMetadata(projectId, name, projectDir, value ? false : pinned,
                value ? 0 : pinOrder, value, createdAt, now, workMode, git);
    }

    /** Return a copy with a changed pin state. */
    public ProjectMetadata withPin(boolean value, int order, double now) {
        return new ProjectMetadata(projectId, name, projectDir, value, value ? order : 0,
                hidden, createdAt, now, workMode, git);
    }

    /** Return a copy with an updated Git capability snapshot. */
    public ProjectMetadata withGit(Map<String, Object> value, double now) {
        return new ProjectMetadata(projectId, name, projectDir, pinned, pinOrder,
                hidden, createdAt, now, workMode, value);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean bool ? bool : Boolean.parseBoolean(text(value));
    }

    private static int integer(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0D;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }
}
