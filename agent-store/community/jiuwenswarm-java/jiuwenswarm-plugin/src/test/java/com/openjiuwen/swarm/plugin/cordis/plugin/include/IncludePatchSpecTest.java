package com.openjiuwen.swarm.plugin.cordis.plugin.include;

import com.openjiuwen.swarm.plugin.cordis.plugin.loader.EntryOptions;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of the include patch semantics (vendor include/src/index.ts
 * {@code applyEntryPatches}) — the load-bearing behaviors:
 * detached result, insert into group / top level, later patches can target
 * earlier inserts, name-mismatch skip, missing-entry warn, override merge.
 */
class IncludePatchSpecTest {

    static List<String> warnings = new ArrayList<>();

    private static List<EntryPatches.PatchOptions> patches(EntryPatches.PatchOptions... ps) {
        return Arrays.asList(ps);
    }

    private static EntryPatches.PatchOptions patch(String id, String name, Object config) {
        EntryPatches.PatchOptions p = new EntryPatches.PatchOptions();
        p.id = id;
        p.name = name;
        p.config = config;
        return p;
    }

    private static EntryOptions entry(String id, String name) {
        return new EntryOptions(id, name);
    }

    private static EntryOptions group(String id, String name, List<EntryOptions> children) {
        EntryOptions g = new EntryOptions(id, name);
        g.group = true;
        g.config = children;
        return g;
    }

    private static java.util.Map<String, Object> cfg(Object... kv) {
        java.util.Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    @Test
    void resultIsDetachedEvenWithoutPatches() {
        List<EntryOptions> data = new ArrayList<>(List.of(entry("1", "foo")));
        List<EntryOptions> out = EntryPatches.apply(data, null, (msg, args) -> warnings.add(msg));
        assertThat(out).hasSize(1);
        assertThat(out.get(0)).isNotSameAs(data.get(0));
        // mutating the output must not affect the input
        out.get(0).name = "changed";
        assertThat(data.get(0).name).isEqualTo("foo");
    }

    @Test
    void patchOverridesConfig() {
        EntryOptions foo = entry("1", "foo");
        foo.config = cfg("a", 1);
        List<EntryOptions> out = EntryPatches.apply(
                new ArrayList<>(List.of(foo)),
                patches(patch("1", null, cfg("a", 2))),
                (msg, args) -> warnings.add(msg));
        assertThat(((Map<?, ?>) out.get(0).config).get("a")).isEqualTo(2);
        // input untouched
        assertThat(((Map<?, ?>) foo.config).get("a")).isEqualTo(1);
    }

    @Test
    void nameMismatchSkipsAndWarns() {
        EntryOptions foo = entry("1", "foo");
        List<EntryOptions> out = EntryPatches.apply(
                new ArrayList<>(List.of(foo)),
                patches(patch("1", "bar", cfg("a", 2))),
                (msg, args) -> warnings.add(msg));
        assertThat(out.get(0).name).isEqualTo("foo");
        assertThat(warnings).anyMatch(w -> w.contains("name mismatch"));
    }

    @Test
    void missingEntryWarnsAndSkips() {
        List<EntryOptions> out = EntryPatches.apply(
                new ArrayList<>(List.of(entry("1", "foo"))),
                patches(patch("9", null, cfg("a", 2))),
                (msg, args) -> warnings.add(msg));
        assertThat(out).hasSize(1);
        assertThat(warnings).anyMatch(w -> w.contains("entry 9 not found"));
    }

    @Test
    void insertIntoTopLevelAndNestedGroup() {
        EntryOptions g = group("2", "@cordisjs/plugin-group",
                new ArrayList<>(List.of(entry("3", "bar"))));
        EntryPatches.PatchOptions insertTop = new EntryPatches.PatchOptions();
        insertTop.insert = new ArrayList<>(List.of(entry("4", "qux")));
        EntryPatches.PatchOptions insertGroup = new EntryPatches.PatchOptions();
        insertGroup.id = "2";
        insertGroup.insert = new ArrayList<>(List.of(entry("5", "baz")));

        List<EntryOptions> out = EntryPatches.apply(
                new ArrayList<>(List.of(g)),
                patches(insertTop, insertGroup),
                (msg, args) -> warnings.add(msg));
        assertThat(out).hasSize(2);  // group + top-level insert
        assertThat(out.get(0).id).isEqualTo("2");
        List<EntryOptions> children = EntryPatches.asEntryList(out.get(0).config);
        assertThat(children).hasSize(2);
        assertThat(children.get(1).id).isEqualTo("5");
        assertThat(out.get(1).id).isEqualTo("4");
    }

    @Test
    void laterPatchCanTargetEarlierInsert() {
        EntryOptions g = group("2", "group", new ArrayList<>());
        EntryPatches.PatchOptions insert = new EntryPatches.PatchOptions();
        insert.id = "2";
        insert.insert = new ArrayList<>(List.of(entry("7", "new-row")));
        EntryPatches.PatchOptions disableInserted = new EntryPatches.PatchOptions();
        disableInserted.id = "7";
        disableInserted.disabled = true;

        List<EntryOptions> out = EntryPatches.apply(
                new ArrayList<>(List.of(g)),
                patches(insert, disableInserted),
                (msg, args) -> warnings.add(msg));
        List<EntryOptions> children = EntryPatches.asEntryList(out.get(0).config);
        assertThat(children.get(0).disabled).isTrue();
    }

    @Test
    void insertIntoNonGroupWarns() {
        EntryPatches.PatchOptions insert = new EntryPatches.PatchOptions();
        insert.id = "1";
        insert.insert = new ArrayList<>(List.of(entry("4", "qux")));
        List<EntryOptions> out = EntryPatches.apply(
                new ArrayList<>(List.of(entry("1", "foo"))),
                patches(insert),
                (msg, args) -> warnings.add(msg));
        assertThat(warnings).anyMatch(w -> w.contains("is not a group"));
        assertThat(out.get(0).config).isNull();
    }

    @Test
    void patchCanDisableAncestorRow() {
        EntryOptions foo = entry("1", "foo");
        EntryPatches.PatchOptions disable = patch("1", null, null);
        disable.disabled = true;
        EntryOptions out = EntryPatches.apply(
                new ArrayList<>(List.of(foo)),
                patches(disable),
                (msg, args) -> warnings.add(msg)).get(0);
        assertThat(out.disabled).isTrue();
    }
}
