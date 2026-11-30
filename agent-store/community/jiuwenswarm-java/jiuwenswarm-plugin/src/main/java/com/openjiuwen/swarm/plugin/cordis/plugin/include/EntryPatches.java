package com.openjiuwen.swarm.plugin.cordis.plugin.include;

import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TS {@code applyEntryPatches(data, patches, warn)} — THE patch semantics of
 * the include plugin (vendor include/src/index.ts), shared by mounting and
 * offline config tooling so a dump can never drift from what boots.
 *
 * <p>Behavior preserved verbatim:
 * <ul>
 *   <li>the input is never mutated; the result is always detached from it
 *       (deep copy), so repeated application (config hot-reloads) can revert
 *       a removed or changed patch;</li>
 *   <li>inserted entries are indexed as they are added, so a later patch in
 *       the same list can target a row an earlier patch inserted;</li>
 *   <li>a patch that matches nothing warns and is skipped;</li>
 *   <li>{@code insert} with an {@code id} appends to that group's config
 *       list; {@code insert} without an id appends to the top level;</li>
 *   <li>non-insert patches require an id and (optionally) matching name,
 *       then override every remaining key.</li>
 * </ul>
 */
public final class EntryPatches {

    private EntryPatches() {
    }

    /**
     * Apply patch lists to an entry list. See the class javadoc for semantics.
     *
     * @param data    the parsed entry list (JSON-safe plain data).
     * @param patches the patch list to apply, in order; may be null.
     * @param warn    sink for skipped-patch diagnostics.
     * @return a detached entry list with every applicable patch applied.
     */
    public static List<EntryOptions> apply(
            List<EntryOptions> data, List<PatchOptions> patches, Warn warn) {
        List<EntryOptions> copy = deepCopyEntries(data);
        if (patches == null || patches.isEmpty()) return copy;
        Warn sink = (message, args) -> warn.accept(format(message, args));

        Map<String, EntryOptions> entryMap = new LinkedHashMap<>();
        buildMap(copy, entryMap);

        for (PatchOptions patch : patches) {
            if (patch.insert != null) {
                // deep-copy once; index the copies actually added so a LATER patch
                // in the same list targets them (not the caller's detached objects).
                List<EntryOptions> inserted = deepCopyEntries(patch.insert);
                if (patch.id != null) {
                    EntryOptions target = entryMap.get(patch.id);
                    if (target == null) {
                        sink.accept("patch insert: entry %C not found", patch.id);
                        continue;
                    }
                    if (!Boolean.TRUE.equals(target.group)) {
                        sink.accept("patch insert: entry %C is not a group", patch.id);
                        continue;
                    }
                    List<EntryOptions> config = asEntryList(target.config);
                    config.addAll(inserted);
                    target.config = config;
                } else {
                    copy.addAll(inserted);
                }
                buildMap(inserted, entryMap);
                continue;
            }

            if (patch.id == null) {
                sink.accept("patch: id is required for non-insert patches");
                continue;
            }
            EntryOptions target = entryMap.get(patch.id);
            if (target == null) {
                sink.accept("patch: entry %C not found", patch.id);
                continue;
            }
            if (patch.name != null && !patch.name.equals(target.name)) {
                sink.accept("patch: name mismatch for %C (expected %C, got %C), skipping",
                        patch.id, target.name, patch.name);
                continue;
            }
            if (patch.name != null) target.name = patch.name;
            if (patch.config != null) target.config = patch.config;
            if (patch.group != null) target.group = patch.group;
            if (patch.disabled != null) target.disabled = patch.disabled;
            if (patch.inject != null) target.inject = asStringObjectMap(patch.inject);
            if (patch.intercept != null) target.intercept = asStringObjectMap(patch.intercept);
            if (patch.isolate != null) target.isolate = asStringObjectMap(patch.isolate);
            for (var e : patch.overrides.entrySet()) {
                // unknown keys have no Java counterpart; surface them via config
                if ("config".equals(e.getKey())) target.config = e.getValue();
            }
        }
        return copy;
    }

    /**
     * TS {@code buildMap} — index entries by id, recursing into groups.
     */
    private static void buildMap(List<EntryOptions> entries, Map<String, EntryOptions> map) {
        for (EntryOptions entry : entries) {
            if (entry.id != null) map.put(entry.id, entry);
            if (Boolean.TRUE.equals(entry.group) && entry.config instanceof List<?>) {
                buildMap(asEntryList(entry.config), map);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static List<EntryOptions> asEntryList(Object config) {
        if (config instanceof List<?> l) {
            List<EntryOptions> out = new ArrayList<>();
            for (Object o : l) {
                if (o instanceof EntryOptions eo) out.add(eo);
                else if (o instanceof Map<?, ?> m) out.add(EntryOptions.fromMap((Map<String, Object>) m));
            }
            return out;
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asStringObjectMap(Object value) {
        if (value instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return null;
    }

    /**
     * TS {@code structuredClone(data)} — deep copy of the entry list.
     */
    static List<EntryOptions> deepCopyEntries(List<EntryOptions> entries) {
        List<EntryOptions> out = new ArrayList<>();
        if (entries == null) return out;
        for (EntryOptions e : entries) out.add(deepCopyEntry(e));
        return out;
    }

    static EntryOptions deepCopyEntry(EntryOptions e) {
        EntryOptions c = new EntryOptions();
        c.id = e.id;
        c.name = e.name;
        if (Boolean.TRUE.equals(e.group) && e.config instanceof List<?>) {
            c.config = deepCopyEntries(asEntryList(e.config));
        } else {
            c.config = e.config;
        }
        c.group = e.group;
        c.disabled = e.disabled;
        c.inject = e.inject == null ? null : new LinkedHashMap<>(e.inject);
        c.intercept = e.intercept == null ? null : new LinkedHashMap<>(e.intercept);
        c.isolate = e.isolate == null ? null : new LinkedHashMap<>(e.isolate);
        return c;
    }

    /**
     * TS printf-style formatting; only the {@code %C} placeholder is used.
     */
    static String format(String message, Object... args) {
        if (args == null || args.length == 0) return message;
        StringBuilder out = new StringBuilder();
        int argIdx = 0;
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (c == '%' && i + 1 < message.length()) {
                char next = message.charAt(i + 1);
                if (next == '%') {
                    out.append('%');
                    i++;
                    continue;
                }
                if (Character.isLetter(next) && argIdx < args.length) {
                    out.append(args[argIdx++]);
                    i++;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * printf-style warn sink (TS {@code warn: (message, ...args) => void}).
     */
    @FunctionalInterface
    public interface Warn {
        void accept(String message, Object... args);
    }

    /**
     * TS {@code PatchOptions} — a runtime patch applied to included entries.
     */
    public static final class PatchOptions {
        /**
         * Remaining override keys beyond the typed fields above.
         */
        public final Map<String, Object> overrides = new LinkedHashMap<>();
        public String id;
        public List<EntryOptions> insert;
        public String name;
        public Object config;
        public Boolean group;
        public Boolean disabled;
        public Object inject;
        public Object intercept;
        public Object isolate;

        @SuppressWarnings("unchecked")
        public static PatchOptions fromMap(Map<String, Object> m) {
            PatchOptions p = new PatchOptions();
            p.id = (String) m.get("id");
            Object insert = m.get("insert");
            if (insert instanceof List<?> l) {
                p.insert = new ArrayList<>();
                for (Object o : l) {
                    if (o instanceof Map<?, ?> em) p.insert.add(EntryOptions.fromMap((Map<String, Object>) em));
                }
            }
            p.name = (String) m.get("name");
            p.config = m.get("config");
            p.group = (Boolean) m.get("group");
            p.disabled = (Boolean) m.get("disabled");
            p.inject = m.get("inject");
            p.intercept = m.get("intercept");
            p.isolate = m.get("isolate");
            for (var e : m.entrySet()) {
                String k = e.getKey();
                if (k.equals("id") || k.equals("insert") || k.equals("name") || k.equals("config")
                        || k.equals("group") || k.equals("disabled") || k.equals("inject")
                        || k.equals("intercept") || k.equals("isolate")) continue;
                p.overrides.put(k, e.getValue());
            }
            return p;
        }
    }
}
