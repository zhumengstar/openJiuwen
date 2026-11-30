package com.openjiuwen.swarm.plugin.cordis.plugin.loader;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TS {@code interface EntryOptions} — the persisted configuration of a
 * loader entry. Each entry corresponds to one plugin instance in the
 * config tree.
 *
 * <p><b>Adaptation:</b> TS uses a mutable interface with optional
 * ({@code ?}) fields; Java uses a mutable class with nullable wrapper
 * types ({@code Boolean}/{@code String}) so {@code null} means "unset"
 * and {@code Boolean.FALSE} is distinct from "not specified".
 */
public class EntryOptions {

    public String id;
    public String name;
    public Object config;
    /**
     * {@code null}=inherit, {@code true}=group root, {@code false}=plain.
     */
    public Boolean group;
    /**
     * {@code null}=inherit, {@code true}=disabled, {@code false}=enabled.
     */
    public Boolean disabled;
    public Map<String, Object> inject;
    public Map<String, Object> intercept;
    public Map<String, Object> isolate;

    public EntryOptions() {
    }

    public EntryOptions(String id, String name) {
        this.id = id;
        this.name = name;
    }

    /**
     * Build options from a plain parsed map (YAML/JSON row).
     */
    public static EntryOptions fromMap(Map<String, Object> m) {
        EntryOptions o = new EntryOptions();
        o.id = m.get("id") != null ? String.valueOf(m.get("id")) : null;
        o.name = m.get("name") != null ? String.valueOf(m.get("name")) : null;
        o.config = m.get("config");
        Object g = m.get("group");
        if (g instanceof Boolean b) o.group = b;
        Object d = m.get("disabled");
        if (d instanceof Boolean b) o.disabled = b;
        if (m.get("inject") instanceof Map<?, ?> im) {
            o.inject = new LinkedHashMap<>();
            for (var e : im.entrySet()) o.inject.put(String.valueOf(e.getKey()), e.getValue());
        }
        if (m.get("intercept") instanceof Map<?, ?> im) {
            o.intercept = new LinkedHashMap<>();
            for (var e : im.entrySet()) o.intercept.put(String.valueOf(e.getKey()), e.getValue());
        }
        if (m.get("isolate") instanceof Map<?, ?> im) {
            o.isolate = new LinkedHashMap<>();
            for (var e : im.entrySet()) o.isolate.put(String.valueOf(e.getKey()), e.getValue());
        }
        return o;
    }

    /**
     * TS {@code {...options}} shallow copy.
     */
    public EntryOptions copy() {
        EntryOptions o = new EntryOptions();
        o.id = this.id;
        o.name = this.name;
        o.config = this.config;
        o.group = this.group;
        o.disabled = this.disabled;
        o.inject = this.inject == null ? null : new LinkedHashMap<>(this.inject);
        o.intercept = this.intercept == null ? null : new LinkedHashMap<>(this.intercept);
        o.isolate = this.isolate == null ? null : new LinkedHashMap<>(this.isolate);
        return o;
    }

    /**
     * Serialize to a plain map (for YAML/JSON round-tripping).
     */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (id != null) m.put("id", id);
        if (name != null) m.put("name", name);
        if (config != null) m.put("config", config);
        if (group != null) m.put("group", group);
        if (disabled != null) m.put("disabled", disabled);
        if (inject != null) m.put("inject", inject);
        if (intercept != null) m.put("intercept", intercept);
        if (isolate != null) m.put("isolate", isolate);
        return m;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        if (id != null) sb.append("id:").append(id).append(", ");
        if (name != null) sb.append("name:").append(name).append(", ");
        if (config != null) sb.append("config:").append(config).append(", ");
        if (group != null) sb.append("group:").append(group).append(", ");
        if (disabled != null) sb.append("disabled:").append(disabled).append(", ");
        if (inject != null) sb.append("inject:").append(inject).append(", ");
        if (intercept != null) sb.append("intercept:").append(intercept).append(", ");
        if (isolate != null) sb.append("isolate:").append(isolate).append(", ");
        if (sb.length() > 1) sb.setLength(sb.length() - 2);
        return sb.append("}").toString();
    }
}
