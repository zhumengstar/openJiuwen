package com.openjiuwen.swarm.plugin.cordis.utils;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Usage walkthrough for {@code com.openjiuwen.swarm.plugin.cordis.utils}. Read top-to-bottom to learn
 * how to:
 *
 * <ul>
 *   <li>build insertion-ordered maps with {@link Dict};</li>
 *   <li>compare nested maps / lists with {@link DeepEqual};</li>
 *   <li>format / parse timestamps with {@link Time};</li>
 *   <li>parse / serialize JSON with {@link Jsons};</li>
 *   <li>convert camelCase to kebab-case and inspect nullness with {@link Hyphenate}.</li>
 * </ul>
 */
class UtilsUsageTest {

    // ───────────────────────────────────────────────────────────────
    // 1. Dict — insertion-ordered maps with up to 4 entries
    // ───────────────────────────────────────────────────────────────

    @Test
    void dictOfPreservesOrder() {
        LinkedHashMap<String, Integer> map = Dict.of("a", 1, "b", 2);
        map.put("c", 3);                             // append after the static entries
        assertThat(new ArrayList<>(map.keySet())).containsExactly("a", "b", "c");
        assertThat(map.get("b")).isEqualTo(2);
    }

    @Test
    void dictOfHandlesEmptyAndSingleton() {
        LinkedHashMap<String, String> empty = Dict.of();
        assertThat(empty).isEmpty();
        assertThat(Dict.of("only", "1").get("only")).isEqualTo("1");
    }

    // ───────────────────────────────────────────────────────────────
    // 2. DeepEqual — null-absent semantics + nested equality
    // ───────────────────────────────────────────────────────────────

    @Test
    void deepEqualTreatsNullAndMissingAsSame() {
        // Two maps: the first has the key with a null value, the second omits
        // the key. JS-style deepEqual treats them as equal.
        Map<String, Object> a = new HashMap<>();
        a.put("k", null);
        a.put("x", 1);
        Map<String, Object> b = new HashMap<>();
        b.put("x", 1);
        assertThat(DeepEqual.deepEqual(a, b)).isTrue();

        // But once a key has a real value, missing it makes them differ.
        Map<String, Object> c = new HashMap<>();
        c.put("k", 1L);
        c.put("x", 1);
        assertThat(DeepEqual.deepEqual(a, c)).isFalse();
    }

    @Test
    void deepEqualRecursesThroughListsAndMaps() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("list", Arrays.asList(1, 2, 3));
        a.put("nested", Map.of("inner", "x"));

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("list", Arrays.asList(1, 2, 3));
        b.put("nested", Map.of("inner", "x"));
        assertThat(DeepEqual.deepEqual(a, b)).isTrue();

        Map<String, Object> c = new LinkedHashMap<>();
        c.put("list", Arrays.asList(1, 2, 3, 4));
        c.put("nested", Map.of("inner", "x"));
        assertThat(DeepEqual.deepEqual(a, c)).isFalse();
    }

    // ───────────────────────────────────────────────────────────────
    // 3. Time — strftime template + parse + humanize
    // ───────────────────────────────────────────────────────────────

    @Test
    void timeTemplateAndParse() {
        // template() expands YYYY / MM / DD placeholders from the current epoch
        String s = Time.template("yyyy-MM-dd", 0L);              // 1970-01-01 UTC
        assertThat(s).matches("\\d{4}-\\d{2}-\\d{2}");
        // parse() is a DURATION parser ("1h30m" → 90 min), not a date parser
        assertThat(Time.parse("1h30m")).isEqualTo(90L * 60 * 1000);
        assertThat(Time.parse("500ms")).isEqualTo(500L);
    }

    @Test
    void timeFormatHumanizesDurations() {
        String s = Time.format(Duration.ofSeconds(90));         // 1m 30s
        assertThat(s).contains("1");
        assertThat(s.toLowerCase()).contains("m");

        String h = Time.format(Duration.ofMinutes(125));         // 2h 5m
        assertThat(h.toLowerCase()).contains("h");
    }

    // ───────────────────────────────────────────────────────────────
    // 4. Jsons — parse / stringify / pretty
    // ───────────────────────────────────────────────────────────────

    @Test
    void jsonsRoundtripsStringsAndMaps() {
        String json = "{\"a\":1,\"b\":[2,3]}";
        Map<String, Object> parsed = Jsons.parse(json);
        assertThat(parsed.get("a")).isEqualTo(1);
        assertThat((java.util.List<Integer>) parsed.get("b")).containsExactly(2, 3);

        String serialized = Jsons.stringify(parsed);
        // keys may appear in any order but the content matches
        assertThat(serialized).contains("\"a\":1").contains("\"b\":[2,3]");
    }

    @Test
    void jsonsPrettyFormatsMultiline() {
        String pretty = Jsons.pretty(Map.of("k", "v"));
        assertThat(pretty).contains("\n");                       // pretty form has line breaks
    }

    // ───────────────────────────────────────────────────────────────
    // 5. Hyphenate — camelCase to kebab-case + null/object predicates
    // ───────────────────────────────────────────────────────────────

    @Test
    void hyphenateConvertsCamelCaseToKebab() {
        assertThat(Hyphenate.hyphenate("fooBarBaz")).isEqualTo("foo-bar-baz");
        // "HTTPRequest" → vendor hyphenate keeps each letter (h-t-t-p-request);
// use a plain camelCase to verify the typical conversion
        assertThat(Hyphenate.hyphenate("httpRequest")).isEqualTo("http-request");
        assertThat(Hyphenate.hyphenate("already-kebab")).isEqualTo("already-kebab");
    }

    @Test
    void nullAndObjectPredicates() {
        assertThat(Hyphenate.isNullable(null)).isTrue();
        assertThat(Hyphenate.isNullable("non-null")).isFalse();
        assertThat(Hyphenate.isObject(new LinkedHashMap<>())).isTrue();
        assertThat(Hyphenate.isObject("string")).isFalse();
        assertThat(Hyphenate.isObject(null)).isFalse();
    }

    // ───────────────────────────────────────────────────────────────
    // 6. Combined: utils cooperating with the rest of the framework
    // ───────────────────────────────────────────────────────────────

    @Test
    void dictAndJsonsRoundTripThroughServiceConfig() {
        // a typical service config: a dict with a nested list, serialized
        // for a loader entry.
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("name", "demo");
        cfg.put("tags", Arrays.asList("alpha", "beta"));
        cfg.put("flags", Dict.of("experimental", true));

        String json = Jsons.stringify(cfg);
        Map<String, Object> back = Jsons.parse(json);

        assertThat(back.get("name")).isEqualTo("demo");
        assertThat((java.util.List<String>) back.get("tags")).containsExactly("alpha", "beta");
        Map<String, Object> flags = (Map<String, Object>) back.get("flags");
        assertThat(flags.get("experimental")).isEqualTo(true);
        // DeepEqual catches any drift between the two dicts
        assertThat(DeepEqual.deepEqual(cfg, back)).isTrue();
    }
}
