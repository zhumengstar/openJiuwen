/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.math.BigInteger;

/**
 * M1 parity: Python {@code evaluate_expression} 真实类型语义（#406 M1）.
 *
 * <p>Oracle: {@code jiuwen/orchestration/flow/components/util.py} {@code evaluate_expression} /
 * {@code _compare_values}（{@code ==} 真实类型判等、混合类型关系比较抛 TypeError、{@code in} 为成员判定）；
 * SDK {@code openjiuwen/core/workflow/components/condition/expression.py}.
 *
 * @since 0.1.2
 */
class ConditionEvaluatorParityTest {
    /** Python {@code StatusCode.EXPRESSION_CONDITION_EVAL_ERROR} — oracle {@code _evaluate_ast}. */
    private static final int EXPRESSION_CONDITION_EVAL_ERROR = 101624;

    @Test
    void numericStringEqualsNumericLiteral() {
        // Python: "10" == 10 → False。oracle evaluate_expression 把 ${var} 换成安全名后在
        // context 放原生值，_compare_values 按实际运行时类型判等——字符串不做数值归一（PR#756 评审）。
        assertThat(ConditionEvaluator.matches("${count} == 10", Map.of("count", "10"))).isFalse();
        assertThat(ConditionEvaluator.matches("${count} == \"10\"", Map.of("count", "10"))).isTrue();
        // Number 跨精度按数值比较: Python 1 == 1.0 → True
        assertThat(ConditionEvaluator.matches("${v} == 1", Map.of("v", 1.0))).isTrue();
        assertThat(ConditionEvaluator.matches("${v} != 1", Map.of("v", 2))).isTrue();
        assertThat(ConditionEvaluator.matches("${v} != 1", Map.of("v", 1.0))).isFalse();
    }

    @Test
    void boolEqualsNumericFollowsPythonSubclassing() {
        // Python: bool 是 int 子类 —— True == 1 → True、False == 0 → True、True == "true" → False
        assertThat(ConditionEvaluator.matches("${b} == 1", Map.of("b", Boolean.TRUE))).isTrue();
        assertThat(ConditionEvaluator.matches("${b} == 0", Map.of("b", Boolean.FALSE))).isTrue();
        assertThat(ConditionEvaluator.matches("${b} == 2", Map.of("b", Boolean.TRUE))).isFalse();
        assertThat(ConditionEvaluator.matches("${b} != 1", Map.of("b", Boolean.TRUE))).isFalse();
    }

    @Test
    void eqNeverMatchesNullButNotEqFollowsNativePython() {
        // oracle _compare_values: Eq 为 `left == right and left is not None`（None==None → False）、
        // NotEq 为原生 `left != right`（None!=None → False、None!=5 → True）。
        // String 形态的 ${var} 值为 null 走 H9 unresolved-ref 面，故用 map 算子形态触达比较器。
        Map<String, Object> fields = new HashMap<>();
        fields.put("a", null);
        assertThat(ConditionEvaluator.matches(
                Map.of("variable", "a", "operator", "eq", "value", 5), fields)).isFalse();
        assertThat(ConditionEvaluator.matches(
                Map.of("variable", "a", "operator", "neq", "value", 5), fields)).isTrue();
        // 双侧 null: Eq → False、NotEq → False（neq 非 eq 的反相，None 的 oracle 特例）
        assertThat(ConditionEvaluator.matches(
                Map.of("variable", "a", "operator", "eq"), fields)).isFalse();
        assertThat(ConditionEvaluator.matches(
                Map.of("variable", "a", "operator", "neq"), fields)).isFalse();
    }

    @Test
    void stringRelationalCompareIsLexicographic() {
        // Python 3: 两个 str 可排序（字典序）；str 与 int 不可排序（TypeError）
        assertThat(ConditionEvaluator.matches("${a} < ${b}", Map.of("a", "abc", "b", "abd"))).isTrue();
        assertThat(ConditionEvaluator.matches("${a} >= ${b}", Map.of("a", "abc", "b", "abd"))).isFalse();
    }

    @Test
    void bigIntegerComparisonIsExactBeyondDoublePrecision() {
        // PR#756 复审 P1: Python int 比较是精确的 —— 2**53+1 == 2**53 → False、> → True，
        // 而 double 会把 2**53+1 舍入到 2**53。ID / 时间戳 / 大计数分支路由依赖此精度。
        assertThat(ConditionEvaluator.matches("${a} == 9007199254740992", Map.of("a", 9007199254740993L)))
                .isFalse();
        assertThat(ConditionEvaluator.matches("${a} == 9007199254740993", Map.of("a", 9007199254740993L)))
                .isTrue();
        assertThat(ConditionEvaluator.matches("${a} != 9007199254740992", Map.of("a", 9007199254740993L)))
                .isTrue();
        assertThat(ConditionEvaluator.matches("${a} > 9007199254740992", Map.of("a", 9007199254740993L)))
                .isTrue();
        assertThat(ConditionEvaluator.matches("${a} < 9007199254740993", Map.of("a", 9007199254740992L)))
                .isTrue();
        assertThat(ConditionEvaluator.matches("${a} <= 9007199254740992", Map.of("a", 9007199254740993L)))
                .isFalse();
        // Python 3 的 int-float 混合比较同样精确（float 按其精确二进制值参与）:
        // 9007199254740993 == 9007199254740992.0 → False
        assertThat(ConditionEvaluator.matches("${a} == 9007199254740992.0", Map.of("a", 9007199254740993L)))
                .isFalse();
        // 小数值跨精度仍按数值: 1 == 1.0 → True
        assertThat(ConditionEvaluator.matches("${v} == 1", Map.of("v", 1.0))).isTrue();
    }

    @Test
    void hugeBigIntegerDoesNotOverflowToInfinity() {
        // PR#756 复审 r3: 10^400 超出 double 范围，doubleValue() 溢出成 Infinity，
        // 两个不同大整数曾被误判相等。Python: 10**400 == 10**400+1 → False、+1 更大 → True。
        BigInteger big = BigInteger.TEN.pow(400);
        Map<String, Object> ab = Map.of("a", big, "b", big.add(BigInteger.ONE));
        assertThat(ConditionEvaluator.matches("${a} == ${b}", ab)).isFalse();
        assertThat(ConditionEvaluator.matches("${a} != ${b}", ab)).isTrue();
        assertThat(ConditionEvaluator.matches("${a} > ${b}", ab)).isFalse();
        assertThat(ConditionEvaluator.matches("${a} < ${b}", ab)).isTrue();
        assertThat(ConditionEvaluator.matches("${a} == ${b}", Map.of("a", big, "b", big))).isTrue();
        // ±Inf 与超大整数: Python float('inf') == 10**400 → False、> → True（有限整数不因
        // doubleValue() 溢出而被当成 Infinity）
        assertThat(ConditionEvaluator.matches("${a} == ${b}",
                Map.of("a", Double.POSITIVE_INFINITY, "b", big))).isFalse();
        assertThat(ConditionEvaluator.matches("${a} > ${b}",
                Map.of("a", Double.POSITIVE_INFINITY, "b", big))).isTrue();
        assertThat(ConditionEvaluator.matches("${a} < ${b}",
                Map.of("a", Double.NEGATIVE_INFINITY, "b", big))).isTrue();
    }

    @Test
    void nanRelationalIsAlwaysFalseLikePython() {
        // PR#756 复审 r3: Python 中 NaN 与任何值的 < > <= >= 均为 False（!= 为 True），
        // Double.compare 的全序（NaN 最大）会误判 NaN > 1.0 为 true。
        assertThat(ConditionEvaluator.matches("${a} > 1.0", Map.of("a", Double.NaN))).isFalse();
        assertThat(ConditionEvaluator.matches("${a} >= 1.0", Map.of("a", Double.NaN))).isFalse();
        assertThat(ConditionEvaluator.matches("${a} < 1.0", Map.of("a", Double.NaN))).isFalse();
        assertThat(ConditionEvaluator.matches("${a} <= 1.0", Map.of("a", Double.NaN))).isFalse();
        // 双 NaN / 布尔与 NaN 混合同样不可排序
        assertThat(ConditionEvaluator.matches("${a} > ${b}", Map.of("a", Double.NaN, "b", Double.NaN)))
                .isFalse();
        assertThat(ConditionEvaluator.matches("${a} > ${b}", Map.of("a", Boolean.TRUE, "b", Double.NaN)))
                .isFalse();
        // 等值语义不变: NaN == x → False、NaN != x → True
        assertThat(ConditionEvaluator.matches("${a} == 1.0", Map.of("a", Double.NaN))).isFalse();
        assertThat(ConditionEvaluator.matches("${a} != 1.0", Map.of("a", Double.NaN))).isTrue();
        // ±Inf 排序不受影响: Inf > 1.0 → True、-Inf < 1.0 → True
        assertThat(ConditionEvaluator.matches("${a} > 1.0", Map.of("a", Double.POSITIVE_INFINITY)))
                .isTrue();
        assertThat(ConditionEvaluator.matches("${a} < 1.0", Map.of("a", Double.NEGATIVE_INFINITY)))
                .isTrue();
    }

    @Test
    void boolNotEqualStringTrue() {
        // Python: True == "true" → False
        assertThat(ConditionEvaluator.matches("${b} == \"true\"", Map.of("b", Boolean.TRUE))).isFalse();
        assertThat(ConditionEvaluator.matches("${b} == true", Map.of("b", Boolean.TRUE))).isTrue();
    }

    @Test
    void mixedTypeRelationalThrows() {
        // Python: "abc" > 5 → TypeError → JiuWenBaseException(EXPRESSION_CONDITION_EVAL_ERROR=101624)
        // （oracle util.py _evaluate_ast 的 except Exception 包装，非 WORKFLOW_BRANCH_EVALUATE_ERROR）
        assertThatThrownBy(() -> ConditionEvaluator.matches("${s} > 5", Map.of("s", "abc")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining(
                        "Expression condition eval error, as Error evaluating AST: "
                                + "'>' not supported between instances of 'str' and 'int'")
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.errorCode() : -1)
                .isEqualTo(EXPRESSION_CONDITION_EVAL_ERROR);
        // Python: "10" > 5 同样 TypeError —— 可解析为数字的字符串不参与数值排序（PR#756 评审）
        assertThatThrownBy(() -> ConditionEvaluator.matches("${s} > 5", Map.of("s", "10")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("'>' not supported between instances of 'str' and 'int'")
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.errorCode() : -1)
                .isEqualTo(EXPRESSION_CONDITION_EVAL_ERROR);
        // map 算子形态同样按 Python 运算符符号与类型名报错
        assertThatThrownBy(() -> ConditionEvaluator.matches(
                        Map.of("variable", "s", "operator", "gte", "value", 5), Map.of("s", "abc")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("'>=' not supported between instances of 'str' and 'int'");
    }

    @Test
    void mixedTypeRelationalCarriesCallerNodeId() {
        // 调用点（FlowBranchNode.select / 路由求值器）把真实节点 id 交给条件求值，失败面可定位。
        assertThatThrownBy(() -> ConditionEvaluator.matches("${s} > 5", Map.of("s", "abc"), "branch_1"))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("nodeId=branch_1")
                .hasMessageContaining("nodeType=jiuwen.branch");
    }

    @Test
    void inIsMembershipNotSubstring() {
        // Python: "a" in ["ab"] → False; "a" in ["a"] → True; "k" in {"k":1} → True
        // 变量形态给出集合（字面量 [..] 的解析见 listLiteralMembershipIsElementEquality）。
        assertThat(ConditionEvaluator.matches(
                        "${x} in ${items}", Map.of("x", "a", "items", List.of("ab"))))
                .isFalse();
        assertThat(ConditionEvaluator.matches(
                        "${x} in ${items}", Map.of("x", "a", "items", List.of("a"))))
                .isTrue();
        assertThat(ConditionEvaluator.matches(
                        "${x} not_in ${items}", Map.of("x", "a", "items", List.of("ab"))))
                .isTrue();
        // dict 成员按键判定: 键命中 True，值命中 False（Python in 不遍历 values）
        assertThat(ConditionEvaluator.matches("${x} in ${m}", Map.of("x", "k", "m", Map.of("k", 1))))
                .isTrue();
        assertThat(ConditionEvaluator.matches("${x} in ${m}", Map.of("x", "v", "m", Map.of("k", "v"))))
                .isFalse();
    }

    @Test
    void listLiteralMembershipIsElementEquality() {
        // Python: "a" in ["ab"] → False（列表字面量按元素判等，不做子串匹配）
        assertThat(ConditionEvaluator.matches("${x} in [\"ab\"]", Map.of("x", "a"))).isFalse();
        assertThat(ConditionEvaluator.matches("${x} in ['ab']", Map.of("x", "a"))).isFalse();
        assertThat(ConditionEvaluator.matches("${x} in [\"a\",\"b\"]", Map.of("x", "a"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} in ['a', 'b']", Map.of("x", "b"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} in [\"a\"]", Map.of("x", "a"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} in []", Map.of("x", "a"))).isFalse();
        assertThat(ConditionEvaluator.matches("${n} in [1,2]", Map.of("n", 2))).isTrue();
        assertThat(ConditionEvaluator.matches("${n} in [1,2]", Map.of("n", 3))).isFalse();
    }

    @Test
    void listLiteralNotInIsTheDual() {
        assertThat(ConditionEvaluator.matches("${x} not_in [\"ab\"]", Map.of("x", "a"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} not_in [\"a\",\"b\"]", Map.of("x", "a"))).isFalse();
    }

    @Test
    void stringContainersKeepSubstringSemantics() {
        // 单元素字符串容器仍走子串语义（Python: "ab" in "abc" → True），列表字面量识别不得回归
        assertThat(ConditionEvaluator.matches("${x} in \"abc\"", Map.of("x", "ab"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} in ${s}", Map.of("x", "ab", "s", "abc"))).isTrue();
        assertThat(ConditionEvaluator.matches("'你' in ${query}", Map.of("query", "你好"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} not_in ${s}", Map.of("x", "z", "s", "abc"))).isTrue();
    }

    @Test
    void unparsableBracketOperandsKeepStringSemantics() {
        // brief: 列表字面量解析失败必须保持字符串语义，且不得崩溃（未闭合 / 空 / 嵌套 / 裸标识符 / 表达式）
        assertThatCode(() -> ConditionEvaluator.matches("${x} in [\"ab\"", Map.of("x", "a")))
                .doesNotThrowAnyException();
        assertThatCode(() -> ConditionEvaluator.matches("${x} in [", Map.of("x", "a")))
                .doesNotThrowAnyException();
        assertThatCode(() -> ConditionEvaluator.matches("${x} in [[\"a\"]]", Map.of("x", "a")))
                .doesNotThrowAnyException();
        assertThatCode(() -> ConditionEvaluator.matches("${x} in [a, b]", Map.of("x", "a")))
                .doesNotThrowAnyException();
        assertThatCode(() -> ConditionEvaluator.matches("${x} in [\"a\" + \"b\"]", Map.of("x", "ab")))
                .doesNotThrowAnyException();
        // 回退证据：右值整体按字符串处理（非列表字面量），与解析引入前的语义一致
        assertThat(ConditionEvaluator.matches("${x} in [\"a\",]", Map.of("x", "a"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} in [a, b]", Map.of("x", "a"))).isTrue();
        assertThat(ConditionEvaluator.matches("${x} in [\"a\" + \"b\"]", Map.of("x", "b"))).isTrue();
    }

    @Test
    void mapOperatorMembershipParsesListLiteralContainer() {
        // 无 variable 的 map 形态: container = right，列表字面量同样按元素判等
        assertThat(ConditionEvaluator.matches(
                        Map.of("operator", "in", "left", "${x}", "right", "[\"ab\"]"), Map.of("x", "a")))
                .isFalse();
        assertThat(ConditionEvaluator.matches(
                        Map.of("operator", "in", "left", "${x}", "right", "[\"a\",\"b\"]"), Map.of("x", "a")))
                .isTrue();
        // 真实 List 容器与变量容器的既有语义不变
        assertThat(ConditionEvaluator.matches(
                        Map.of("operator", "in", "left", "b", "right", List.of("a", "b", "c")), Map.of()))
                .isTrue();
        assertThat(ConditionEvaluator.matches(
                        Map.of("operator", "not_in", "left", "${x}", "right", "[\"ab\"]"), Map.of("x", "a")))
                .isTrue();
    }

    @Test
    void containsOnDictChecksKeysOnly() {
        // compare() 的 contains/not_contains 复用 membership → Map 左值同样仅查键（Python in 语义，
        // 不遍历 values）。字符串表达式形态不支持 contains，故用 map 算子形态驱动。
        assertThat(ConditionEvaluator.matches(
                        Map.of("variable", "m", "operator", "contains", "value", "k"),
                        Map.of("m", Map.of("k", 1))))
                .isTrue();
        assertThat(ConditionEvaluator.matches(
                        Map.of("variable", "m", "operator", "contains", "value", "v"),
                        Map.of("m", Map.of("k", "v"))))
                .isFalse();
        assertThat(ConditionEvaluator.matches(
                        Map.of("variable", "m", "operator", "not_contains", "value", "v"),
                        Map.of("m", Map.of("k", "v"))))
                .isTrue();
        assertThat(ConditionEvaluator.matches(
                        Map.of("variable", "m", "operator", "not_contains", "value", "k"),
                        Map.of("m", Map.of("k", 1))))
                .isFalse();
    }
}
