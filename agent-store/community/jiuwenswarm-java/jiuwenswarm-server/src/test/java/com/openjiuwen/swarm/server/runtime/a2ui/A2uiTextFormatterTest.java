/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTextFormatter.ResponseParser;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTextFormatter.ResponseValidator;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiResponsePart;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiValidationResult;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.ResponsePartKind;

/**
 * Behavioural parity tests for {@link A2uiTextFormatter}.
 *
 * <p>Mirrors the four functions in Python's
 * {@code jiuwenswarm/server/runtime/a2ui/text_formatter.py}.
 * Tests are split into four groups, one per function.</p>
 */
class A2uiTextFormatterTest {

    // ------------------------------------------------------------------
    // literalValue
    // ------------------------------------------------------------------

    @Test
    @DisplayName("literalValue returns null for non-map input")
    void literalValueNonMap() {
        assertThat(A2uiTextFormatter.literalValue(null)).isNull();
        assertThat(A2uiTextFormatter.literalValue("hello")).isNull();
        assertThat(A2uiTextFormatter.literalValue(42)).isNull();
    }

    @Test
    @DisplayName("literalValue picks the first recognised literal key in declared order")
    void literalValueFirstKeyWins() {
        assertThat(A2uiTextFormatter.literalValue(Map.of("literalString", "hi"))).isEqualTo("hi");
        assertThat(A2uiTextFormatter.literalValue(Map.of("literalNumber", 42))).isEqualTo("42");
        assertThat(A2uiTextFormatter.literalValue(Map.of("literalBoolean", true))).isEqualTo("true");
        assertThat(A2uiTextFormatter.literalValue(Map.of("valueString", "vs"))).isEqualTo("vs");
        assertThat(A2uiTextFormatter.literalValue(Map.of("valueNumber", 1))).isEqualTo("1");
        assertThat(A2uiTextFormatter.literalValue(Map.of("valueBoolean", false))).isEqualTo("false");
    }

    @Test
    @DisplayName("literalValue returns null when no recognised key is present")
    void literalValueNoKey() {
        assertThat(A2uiTextFormatter.literalValue(Map.of("other", "x"))).isNull();
    }

    // ------------------------------------------------------------------
    // extractComponentText
    // ------------------------------------------------------------------

    @Test
    @DisplayName("extractComponentText returns snippets for Text, labelled fields, options, buttons")
    void extractComponentTextAllKinds() {
        // Use LinkedHashMap to preserve insertion order (Map.of does
        // not guarantee it for >10 entries, but more importantly we
        // want to mirror Python's dict() iteration order here).
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("Text", Map.of("text", Map.of("literalString", "hello")));
        inner.put("TextField", Map.of("label", Map.of("literalString", "your name")));
        inner.put("CheckBox", Map.of("label", Map.of("literalString", "agree?")));
        inner.put("Slider", Map.of("label", Map.of("literalString", "volume")));
        inner.put("MultipleChoice", Map.of("options", List.of(
                Map.of("label", Map.of("literalString", "optA")),
                Map.of("label", Map.of("literalString", "optB"))
        )));
        inner.put("Button", Map.of("action", Map.of("name", "submit")));
        Map<String, Object> component = Map.of("component", inner);

        List<String> snippets = A2uiTextFormatter.extractComponentText(component);

        assertThat(snippets).containsExactly(
                "hello", "your name", "agree?", "volume",
                "optA", "optB", "Action: submit");
    }

    @Test
    @DisplayName("extractComponentText returns empty list when the node is not a component")
    void extractComponentTextEmpty() {
        assertThat(A2uiTextFormatter.extractComponentText(Map.of())).isEmpty();
    }

    // ------------------------------------------------------------------
    // summarizeMessages
    // ------------------------------------------------------------------

    @Test
    @DisplayName("summarizeMessages handles beginRendering, surfaceUpdate, dataModelUpdate, deleteSurface")
    void summarizeMessagesAllKinds() {
        List<Map<String, Object>> messages = List.of(
                Map.of("beginRendering", Map.of("surfaceId", "main")),
                Map.of("surfaceUpdate", Map.of("components", List.of(
                        Map.of("component", Map.of(
                                "Text", Map.of("text", Map.of("literalString", "hi"))
                        ))
                ))),
                Map.of("dataModelUpdate", Map.of("contents", List.of(
                        Map.of("key", "user", "valueString", "anton")
                ))),
                Map.of("deleteSurface", Map.of("surfaceId", "main"))
        );

        List<String> lines = A2uiTextFormatter.summarizeMessages(messages);

        assertThat(lines).containsExactly(
                "A2UI surface: main",
                "hi",
                "user: anton",
                "A2UI surface deleted: main");
    }

    @Test
    @DisplayName("summarizeMessages uses 'default' surfaceId when the field is absent")
    void summarizeMessagesDefaultSurfaceId() {
        List<Map<String, Object>> messages = List.of(
                Map.of("beginRendering", Map.of()),
                Map.of("deleteSurface", Map.of())
        );
        assertThat(A2uiTextFormatter.summarizeMessages(messages))
                .containsExactly("A2UI surface: default", "A2UI surface deleted: default");
    }

    // ------------------------------------------------------------------
    // stripTaggedA2uiBlocks
    // ------------------------------------------------------------------

    @Test
    @DisplayName("stripTaggedA2uiBlocks drops every tagged block, keeps surrounding text")
    void stripTaggedA2uiBlocksBasic() {
        String content = "before <a2ui_message>json</a2ui_message> after";
        assertThat(A2uiTextFormatter.stripTaggedA2uiBlocks(content))
                .isEqualTo("before  after");
    }

    @Test
    @DisplayName("stripTaggedA2uiBlocks returns the input when no block is present")
    void stripTaggedA2uiBlocksNoBlock() {
        assertThat(A2uiTextFormatter.stripTaggedA2uiBlocks("plain text"))
                .isEqualTo("plain text");
    }

    @Test
    @DisplayName("stripTaggedA2uiBlocks tolerates null / empty input")
    void stripTaggedA2uiBlocksNullEmpty() {
        assertThat(A2uiTextFormatter.stripTaggedA2uiBlocks(null)).isEmpty();
        assertThat(A2uiTextFormatter.stripTaggedA2uiBlocks("")).isEmpty();
    }

    // ------------------------------------------------------------------
    // formatForTextChannel
    // ------------------------------------------------------------------

    @Test
    @DisplayName("formatForTextChannel falls back to strip when a tagged block is invalid")
    void formatFallsBackOnInvalidTag() {
        String content = "hello <a2ui_message>bad-json</a2ui_message> world";
        ResponseParser parser = c -> List.of(
                new A2uiResponsePart(ResponsePartKind.TEXT, "hello world", null));
        ResponseValidator validator = c -> new A2uiValidationResult(false, "bad");

        assertThat(A2uiTextFormatter.formatForTextChannel(content, parser, validator))
                .isEqualTo("hello  world");
    }

    @Test
    @DisplayName("formatForTextChannel returns empty when the parser throws")
    void formatEmptyOnParserError() {
        ResponseParser parser = c -> {
            throw new RuntimeException("nope");
        };
        ResponseValidator validator = c -> new A2uiValidationResult(true, "");

        assertThat(A2uiTextFormatter.formatForTextChannel("anything", parser, validator))
                .isEmpty();
    }

    @Test
    @DisplayName("formatForTextChannel returns empty when the parser returns no parts")
    void formatEmptyOnEmptyParts() {
        ResponseParser parser = c -> new ArrayList<>();
        ResponseValidator validator = c -> new A2uiValidationResult(true, "");

        assertThat(A2uiTextFormatter.formatForTextChannel("anything", parser, validator))
                .isEmpty();
    }

    @Test
    @DisplayName("formatForTextChannel summarises mixed text + A2UI segments")
    void formatMixed() {
        String content = "intro <a2ui_message>[{\"beginRendering\":{\"surfaceId\":\"s\"}}]</a2ui_message> outro";
        ResponseParser parser = c -> List.of(
                new A2uiResponsePart(ResponsePartKind.TEXT, "intro", null),
                new A2uiResponsePart(ResponsePartKind.A2UI, "",
                        List.of(Map.of("beginRendering", Map.of("surfaceId", "s")))),
                new A2uiResponsePart(ResponsePartKind.TEXT, "outro", null));
        ResponseValidator validator = c -> new A2uiValidationResult(true, "");

        assertThat(A2uiTextFormatter.formatForTextChannel(content, parser, validator))
                .isEqualTo("intro\nA2UI surface: s\noutro");
    }
}
