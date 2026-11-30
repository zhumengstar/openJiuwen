/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M31 parity: template rendering semantics of the Python oracle (#406 M31).
 *
 * <p>Oracle 1 — {@code openjiuwen/core/workflow/components/flow/end_comp.py::TemplateUtils.render_template}:
 * {@code {{x}}} is rewritten to {@code $x} and rendered with {@code string.Template.safe_substitute}.
 * {@code safe_substitute} keeps the placeholder when the key is absent (only {@code substitute}
 * raises {@code KeyError}); every other call site of the agent-runtime ({@code flow_message.py},
 * {@code flow_card.py}, {@code flow_qa.py}, {@code end.py}) funnels through this one implementation.
 * The preserved text is the <em>rewritten</em> form ({@code '尊敬的$name'}) — Java reproduces the
 * same rewriting on a miss (PR#756 review), so both sides emit byte-identical output.
 *
 * <p>Oracle 2 — {@code agent-runtime/jiuwen/extension/workflow_node/flow_message.py::_extract_stream_piece}:
 * a dict value is normalized to its preferred display field before it reaches the template
 * ({@code userFields.raw_output → answer → response → result → content}, then top-level
 * {@code answer → response → result → content → raw_output}), falling back to the whole value.
 *
 * <p>Oracle 3 — Python {@code str()} formatting for the substituted value ({@code True}/{@code False},
 * dict/list repr with single quotes).
 *
 * @since 2026-09-28
 */
class TemplateRendererParityTest {
    @Test
    void missingVarKeepsRewrittenDollarForm() {
        // oracle render_template: "尊敬的{{name}}" → replace("{{","$") / replace("}}","") →
        // "尊敬的$name" → safe_substitute 缺失 key 保留改写后形态（PR#756 评审：保留形态对齐）。
        assertThat(TemplateRenderer.render("尊敬的{{name}}", Map.of())).isEqualTo("尊敬的$name");
        // ${name} 是 Python Template 的 braced 形式，safe_substitute 缺失时保留原样。
        assertThat(TemplateRenderer.render("${name}", Map.of())).isEqualTo("${name}");
        // Nested Studio paths keep the literal too.
        assertThat(TemplateRenderer.render("${node_a.userFields.raw_output}", Map.of()))
                .isEqualTo("${node_a.userFields.raw_output}");
        Map<String, Object> partial = new HashMap<>();
        partial.put("amount", 5);
        assertThat(TemplateRenderer.render("{\"amount\": \"{{amount}}\", \"extra\": \"{{extra}}\"}", partial))
                .contains("\"extra\": \"$extra\"")
                .contains("\"amount\": \"5\"");
        // "{{ name }}"（带空格）: oracle 改写为 "$ name "，$ 后有空格不匹配 Template idpattern，原样保留。
        assertThat(TemplateRenderer.render("尊敬的{{ name }}", Map.of())).isEqualTo("尊敬的$ name ");
    }

    @Test
    void nullValuedVarKeepsRewrittenDollarForm() {
        // Java maps distinguish absent from null-valued; both render as "missing" (flow_card.py
        // _simple_template_replace also skips None and leaves the placeholder behind), in the
        // oracle's rewritten $name form.
        Map<String, Object> fields = new HashMap<>();
        fields.put("name", null);
        assertThat(TemplateRenderer.render("尊敬的{{name}}", fields)).isEqualTo("尊敬的$name");
        assertThat(TemplateRenderer.render("${name}", fields)).isEqualTo("${name}");
    }

    @Test
    void segmentsMissingVarMatchesRenderForm() {
        // join(renderSegments) == render：缺失变量的段与 render 输出同一 $name 形态（M31 不变式）。
        Map<String, Object> fields = new HashMap<>();
        fields.put("a", "x");
        assertThat(TemplateRenderer.renderSegments("{{a}}-{{missing}}", fields))
                .containsExactly("x", "-", "$missing");
        assertThat(String.join("", TemplateRenderer.renderSegments("尊敬的{{name}}", Map.of())))
                .isEqualTo(TemplateRenderer.render("尊敬的{{name}}", Map.of()));
    }

    @Test
    void presentVarStillSubstitutes() {
        assertThat(TemplateRenderer.render("尊敬的{{name}}", Map.of("name", "张三"))).isEqualTo("尊敬的张三");
        assertThat(TemplateRenderer.render("${a.b}", Map.of("a", Map.of("b", "nested")))).isEqualTo("nested");
        assertThat(TemplateRenderer.render("{{a}}{{b}}", Map.of("a", "x", "b", "y"))).isEqualTo("xy");
    }

    @Test
    void dictVarExtractsPreferredField() {
        // _extract_stream_piece: userFields container wins, then top-level display fields.
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("answer", "hello"))))
                .isEqualTo("hello");
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("result", "r1"))))
                .isEqualTo("r1");
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("content", "c1"))))
                .isEqualTo("c1");
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("raw_output", "r0"))))
                .isEqualTo("r0");
        // answer beats result / content / raw_output at the top level (Python order).
        Map<String, Object> multi = new LinkedHashMap<>();
        multi.put("raw_output", "r0");
        multi.put("content", "c1");
        multi.put("result", "r1");
        multi.put("answer", "a1");
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", multi))).isEqualTo("a1");
        // userFields container is unwrapped first, and inside it raw_output is the top priority.
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("answer", "inner-answer");
        inner.put("raw_output", "inner-raw");
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("userFields", inner))))
                .isEqualTo("inner-raw");
        // A non-dict userFields falls through to the top-level scan.
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("userFields", "plain", "answer", "a2"))))
                .isEqualTo("a2");
        // No known field → whole value as Python repr (not Java toString).
        assertThat(TemplateRenderer.render("{{x}}", Map.of("x", Map.of("k", 1)))).isEqualTo("{'k': 1}");
    }

    @Test
    void pythonStrFormats() {
        assertThat(TemplateRenderer.render("{{b}}", Map.of("b", Boolean.TRUE))).isEqualTo("True");
        assertThat(TemplateRenderer.render("{{b}}", Map.of("b", Boolean.FALSE))).isEqualTo("False");
        assertThat(TemplateRenderer.render("{{n}}", Map.of("n", 5))).isEqualTo("5");
        assertThat(TemplateRenderer.render("{{n}}", Map.of("n", 5.0d))).isEqualTo("5.0");
    }

    @Test
    void renderPythonMatchesPythonStr() {
        // Python: str(True) == "True", str({'k': 1}) == "{'k': 1}", str(['a', 'b']) == "['a', 'b']".
        assertThat(TemplateRenderer.renderPython(Boolean.TRUE)).isEqualTo("True");
        assertThat(TemplateRenderer.renderPython(Boolean.FALSE)).isEqualTo("False");
        assertThat(TemplateRenderer.renderPython(null)).isEqualTo("None");
        assertThat(TemplateRenderer.renderPython("plain")).isEqualTo("plain");
        assertThat(TemplateRenderer.renderPython(7)).isEqualTo("7");

        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("k", 1);
        assertThat(TemplateRenderer.renderPython(dict)).isEqualTo("{'k': 1}");

        Map<String, Object> mixed = new LinkedHashMap<>();
        mixed.put("a", 1);
        mixed.put("b", "x");
        mixed.put("c", Boolean.TRUE);
        assertThat(TemplateRenderer.renderPython(mixed)).isEqualTo("{'a': 1, 'b': 'x', 'c': True}");

        assertThat(TemplateRenderer.renderPython(List.of("a", "b"))).isEqualTo("['a', 'b']");
        assertThat(TemplateRenderer.renderPython(List.of(1, 2))).isEqualTo("[1, 2]");
        assertThat(TemplateRenderer.renderPython(List.of())).isEqualTo("[]");
        assertThat(TemplateRenderer.renderPython(Map.of())).isEqualTo("{}");

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("a", Map.of("b", 1));
        assertThat(TemplateRenderer.renderPython(nested)).isEqualTo("{'a': {'b': 1}}");
        assertThat(TemplateRenderer.renderPython(List.of(Map.of("k", 1)))).isEqualTo("[{'k': 1}]");

        // Python repr quotes container strings but not a top-level value.
        assertThat(TemplateRenderer.renderPython(Map.of("k", "v"))).isEqualTo("{'k': 'v'}");
        assertThat(TemplateRenderer.renderPython("it's")).isEqualTo("it's");
        assertThat(TemplateRenderer.renderPython(Map.of("k", "it's"))).isEqualTo("{'k': \"it's\"}");

        List<Object> listWithNull = new ArrayList<>();
        listWithNull.add(null);
        assertThat(TemplateRenderer.renderPython(listWithNull)).isEqualTo("[None]");
    }

    @Test
    void nullTemplateStaysEmpty() {
        assertThat(TemplateRenderer.render(null, Map.of())).isEmpty();
    }
}
