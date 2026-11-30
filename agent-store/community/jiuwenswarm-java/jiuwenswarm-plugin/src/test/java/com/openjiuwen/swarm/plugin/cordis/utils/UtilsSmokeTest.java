package com.openjiuwen.swarm.plugin.cordis.utils;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UtilsSmokeTest {

    @Test
    void hyphenateCamelCase() {
        assertThat(Hyphenate.hyphenate("fooBar")).isEqualTo("foo-bar");
        assertThat(Hyphenate.hyphenate("FooBar")).isEqualTo("foo-bar");
        assertThat(Hyphenate.hyphenate("foo")).isEqualTo("foo");
    }

    @Test
    void isNullableChecksNull() {
        assertThat(Hyphenate.isNullable(null)).isTrue();
        assertThat(Hyphenate.isNullable("x")).isFalse();
    }

    @Test
    void deepEqualHandlesMapsAndAbsentKeys() {
        assertThat(DeepEqual.deepEqual(
                Dict.of("a", 1, "b", null),
                Dict.of("a", 1))).isTrue();
        assertThat(DeepEqual.deepEqual(
                Dict.of("a", 1),
                Dict.of("a", 1, "b", 2))).isFalse();
    }

    @Test
    void timeFormatHumanizesDurations() {
        assertThat(Time.format(0)).isEqualTo("0ms");
        assertThat(Time.format(500)).isEqualTo("500ms");
        assertThat(Time.format(1000)).isEqualTo("1s");
        assertThat(Time.format(90_000)).isEqualTo("1m 30s");
        assertThat(Time.format(60 * 60 * 1000)).isEqualTo("1h 0m 0s");
    }

    @Test
    void timeParseRoundTrip() {
        assertThat(Time.parse("1s")).isEqualTo(1000);
        assertThat(Time.parse("500ms")).isEqualTo(500);
        assertThat(Time.parse("1m30s")).isEqualTo(90_000);
        assertThat(Time.parse("2h")).isEqualTo(2 * 60 * 60 * 1000L);
    }

    @Test
    void timeTemplateProducesDateString() {
        String out = Time.template("yyyy-MM-dd hh:mm:ss", 0L);
        assertThat(out).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
    }

    @Test
    void jsonsRoundTripsMap() {
        var map = Dict.of("name", "cordis", "version", 4);
        String json = Jsons.stringify(map);
        Object parsed = Jsons.parse(json);
        assertThat(Jsons.asMap(parsed)).containsEntry("name", "cordis").containsEntry("version", 4);
    }
}
