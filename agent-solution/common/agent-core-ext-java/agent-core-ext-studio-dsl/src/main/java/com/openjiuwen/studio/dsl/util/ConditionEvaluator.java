/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serial;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight branch / loop condition evaluator aligned with Studio + Python ExpressionCondition.
 * Supports map operators and expression strings ({@code &&}, {@code length()}, {@code in}/{@code not_in},
 * {@code is_empty}/{@code is_not_empty}, comparisons).
 *
 * @since 2026-08-17
 */
public final class ConditionEvaluator {
    private static final Logger LOG = LoggerFactory.getLogger(ConditionEvaluator.class);

    /** Node id used when a caller does not own the evaluated condition (e.g. loop break adapter). */
    private static final String DEFAULT_BRANCH_NODE_ID = "branch";

    /** Canonical IR type of the branch component owning boolExpression conditions. */
    private static final String BRANCH_NODE_TYPE = "jiuwen.branch";

    /** Sentinel for a bracketed element the oracle AST would not read as a literal. */
    private static final Object NOT_LITERAL = new Object();

    private static final Pattern IN_OP =
            Pattern.compile("^(.+?)\\s+not_in\\s+(.+)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern IN_OP_POS =
            Pattern.compile("^(.+?)\\s+in\\s+(.+)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern IS_EMPTY =
            Pattern.compile("^is_empty\\s*\\((.+)\\)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern IS_NOT_EMPTY =
            Pattern.compile("^is_not_empty\\s*\\((.+)\\)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern LENGTH_FN =
            Pattern.compile("^length\\s*\\((.+)\\)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern COMPARE =
            Pattern.compile(
                    "^(.+?)\\s*(==|!=|>=|<=|>|<)\\s*(.+)$", Pattern.DOTALL);

    private ConditionEvaluator() {}

    /**
     * Evaluate a Studio branch condition against userFields.
     *
     * @param condition condition
     * @param userFields userFields
     * @return true when the condition matches
     * @throws NodeExecutionException when a relational operand ({@code >}, {@code >=}, {@code <},
     *     {@code <=}) is numeric and the other operand is not — Python raises TypeError for the
     *     same expression, which the oracle surfaces as {@code EXPRESSION_CONDITION_EVAL_ERROR}
     */
    public static boolean matches(Object condition, Map<String, Object> userFields) {
        return matches(condition, userFields, null);
    }

    /**
     * Evaluate a Studio branch condition, attributing failures to the owning node.
     *
     * @param condition condition
     * @param userFields userFields
     * @param nodeId owning branch node id ({@code null} when the caller owns no branch node)
     * @return true when the condition matches
     * @throws NodeExecutionException when a relational operand is numeric and the other is not —
     *     Python raises TypeError for the same expression, which the oracle wraps as
     *     {@code EXPRESSION_CONDITION_EVAL_ERROR} (101624)
     * @since 0.1.2
     */
    public static boolean matches(Object condition, Map<String, Object> userFields, String nodeId) {
        try {
            return matchesInternal(condition, userFields);
        } catch (BranchTypeError e) {
            throw branchEvaluateError(nodeId, e.getMessage());
        }
    }

    private static boolean matchesInternal(Object condition, Map<String, Object> userFields) {
        if (condition == null) {
        return true;
    }
        if (condition instanceof Boolean b) {
            return b;
        }
        if (condition instanceof String s) {
            return matchString(s, userFields);
        }
        if (condition instanceof Map<?, ?> m) {
            return matchMap(m, userFields);
        }
        if (condition instanceof List<?> list) {
            return matchAll(list, userFields);
        }
        return false;
    }

    /**
     * Build the oracle failure surface for a branch type error.
     *
     * @param nodeId owning branch node id (nullable)
     * @param errorMsg Python-style error detail
     * @return node failure carrying the branch business code
     */
    private static NodeExecutionException branchEvaluateError(String nodeId, String errorMsg) {
        return new NodeExecutionException(
                nodeId == null || nodeId.isBlank() ? DEFAULT_BRANCH_NODE_ID : nodeId,
                BRANCH_NODE_TYPE,
                NodeCauseCode.NODE_INVOKE_FAILED,
                BranchEvaluateStatusCode.EXPRESSION_CONDITION_EVAL_ERROR.message(errorMsg),
                BranchEvaluateStatusCode.EXPRESSION_CONDITION_EVAL_ERROR.code());
    }

    private static boolean matchString(String raw, Map<String, Object> userFields) {
        String s = stripOuterParens(raw == null ? "" : raw.trim());
        if (s.isBlank() || "true".equalsIgnoreCase(s) || "default".equalsIgnoreCase(s)) {
            return true;
        }
        if (containsTopLevel(s, "&&")) {
            for (String part : splitTopLevel(s, "&&")) {
                if (!matchString(part.trim(), userFields)) {
                    return false;
                }
            }
            return true;
        }
        if (containsTopLevel(s, "||")) {
            for (String part : splitTopLevel(s, "||")) {
                if (matchString(part.trim(), userFields)) {
                    return true;
                }
            }
            return false;
        }
        return matchAtomic(s, userFields);
    }

    private static boolean matchAtomic(String s, Map<String, Object> userFields) {
        Matcher empty = IS_EMPTY.matcher(s);
        if (empty.matches()) {
            Object v = resolveExprValue(empty.group(1).trim(), userFields).orElse(null);
            return v == null || "".equals(stringify(v)) || (v instanceof List<?> l && l.isEmpty());
        }
        Matcher notEmpty = IS_NOT_EMPTY.matcher(s);
        if (notEmpty.matches()) {
            Object v = resolveExprValue(notEmpty.group(1).trim(), userFields).orElse(null);
            return v != null && !"".equals(stringify(v)) && !(v instanceof List<?> l && l.isEmpty());
        }
        Matcher notIn = IN_OP.matcher(s);
        if (notIn.matches()) {
            Object member = resolveExprValue(notIn.group(1).trim(), userFields).orElse(null);
            String token = notIn.group(2).trim();
            Object hay = membershipContainer(token, resolveExprValue(token, userFields).orElse(null));
            return !membership(hay, member);
        }
        Matcher in = IN_OP_POS.matcher(s);
        if (in.matches() && !s.toLowerCase(Locale.ROOT).contains("not_in")) {
            Object member = resolveExprValue(in.group(1).trim(), userFields).orElse(null);
            String token = in.group(2).trim();
            Object hay = membershipContainer(token, resolveExprValue(token, userFields).orElse(null));
            return membership(hay, member);
        }
        Matcher cmp = COMPARE.matcher(s);
        if (cmp.matches()) {
            Object left = resolveExprValue(cmp.group(1).trim(), userFields).orElse(null);
            String op = cmp.group(2);
            Object right = resolveExprValue(cmp.group(3).trim(), userFields).orElse(null);
            return compare(op, left, right);
        }
        Optional<Object> v = PathResolver.get(userFields, stripRef(s));
        return v.isPresent() && !"".equals(v.get()) && !Boolean.FALSE.equals(v.get());
    }

    private static boolean matchMap(Map<?, ?> m, Map<String, Object> userFields) {
        String op = String.valueOf(first(m, "operator", "op", "eq"));
        Object left = resolveSide(m.get("left"), userFields);
        if (left == null && m.containsKey("variable")) {
            left = PathResolver.get(userFields, String.valueOf(m.get("variable"))).orElse(null);
        }
        Object right = resolveSide(m.get("right"), userFields);
        if (right == null) {
            right = firstObj(m, "value", "compareValue");
        }
        String opLower = op.toLowerCase(Locale.ROOT);
        if ("in".equals(opLower)) {
            if (m.containsKey("variable")) {
                return membership(left, right);
            }
            return membership(membershipContainer(m.get("right"), right), left);
        }
        if ("not_in".equals(opLower)) {
            if (m.containsKey("variable")) {
                return !membership(left, right);
            }
            return !membership(membershipContainer(m.get("right"), right), left);
        }
        return compare(op, left, right);
    }

    private static boolean matchAll(List<?> list, Map<String, Object> userFields) {
        for (Object c : list) {
            if (!matchesInternal(c, userFields)) {
        return false;
    }
        }
        return true;
    }

    private static Object resolveSide(Object side, Map<String, Object> uf) {
        if (side instanceof Map<?, ?> m) {
        return resolveMapSide(m, uf);
    }
        if (side instanceof String s) {
            return resolveExprValue(s, uf).orElse(null);
        }
        return side;
    }

    private static Object resolveMapSide(Map<?, ?> m, Map<String, Object> uf) {
        if (m.containsKey("value")) {
        return resolveValueSide(m, uf);
    }
        if (m.containsKey("variable")) {
            return PathResolver.get(uf, String.valueOf(m.get("variable"))).orElse(null);
        }
        return m;
    }

    private static Object resolveValueSide(Map<?, ?> m, Map<String, Object> uf) {
        Object src = m.get("sourceType");
        Object val = m.get("value");
        String vs = String.valueOf(val);
        if ("reference".equals(String.valueOf(src)) || vs.startsWith("${")) {
            return resolveExprValue(vs, uf).orElse(null);
        }
        if (uf != null && uf.containsKey(vs)) {
            return uf.get(vs);
        }
        return val;
    }

    private static Optional<Object> resolveExprValue(String token, Map<String, Object> uf) {
        String t = stripOuterParens(token == null ? "" : token.trim());
        Matcher len = LENGTH_FN.matcher(t);
        if (len.matches()) {
            Object inner = resolveExprValue(len.group(1).trim(), uf).orElse(null);
            return Optional.of(lengthOf(inner));
        }
        if ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\""))) {
            return Optional.of(strip(t));
        }
        boolean fieldRef = false;
        if (t.startsWith("${") && t.endsWith("}")) {
            fieldRef = true;
            t = t.substring(2, t.length() - 1).trim();
        } else if (looksLikeStudioFieldPath(t)) {
            fieldRef = true;
        } else {
            fieldRef = false;
        }
        // Prefer full Studio path (node_start.userFields.X) when nested bags are present.
        Optional<Object> nestedPath = PathResolver.get(uf, t);
        if (nestedPath.isPresent()) {
            return nestedPath;
        }
        String stripped = stripStudioFieldPrefixes(t);
        Optional<Object> fromPath = PathResolver.get(uf, stripped);
        if (fromPath.isPresent()) {
            return fromPath;
        }
        if (uf != null && uf.containsKey(stripped)) {
            return Optional.ofNullable(uf.get(stripped));
        }
        if (uf != null && uf.containsKey(t)) {
            return Optional.ofNullable(uf.get(t));
        }
        if (fieldRef) {
            return resolveMissingRef(t, stripped, uf);
        }
        // Python RULES rewrite bare true/false into the True/False constants (M1 / #406).
        return resolveLiteral(stripped);
    }

    /**
     * Resolve a field-ref token without a direct value on the evaluation map.
     *
     * <p>Session-memory refs and paths that exist but resolve to {@code null} evaluate to Python
     * {@code None} ({@link Optional#empty()}); a genuinely missing ref is still an unresolved
     * reference (H9).
     *
     * @param t full (stripped) path
     * @param stripped path with Studio prefixes removed
     * @param uf evaluation map
     * @return no value ({@code None}) — never null
     * @throws IllegalArgumentException when the reference is unresolved
     */
    private static Optional<Object> resolveMissingRef(String t, String stripped, Map<String, Object> uf) {
        // 会话记忆引用（{@code MEMORY_VARIABLE.*} / {@code node_start.memory.*}）未设值时
        // Python 求值为 None（start 只写入 schema 内的 memory key，表达式可以引用未在当前
        // 工作流 schema 中声明的键）——不能按 H9 的 EXPRESSION_EVAL_ERROR 处理。
        if (isMemoryRef(t) || isMemoryRef(stripped)) {
            return Optional.empty();
        }
        // 路径存在但中间/末端值为 null：Python 求值得到 None（如 start memory 的
        // MEMORY_VARIABLE.payee_ext 为 None 时，`payee_ext.payeeStatus` 取值为 None），
        // 不是"引用缺失"——不能按 H9 的 EXPRESSION_EVAL_ERROR 处理。
        if (pathResolvesToNull(uf, t) || pathResolvesToNull(uf, stripped)) {
            return Optional.empty();
        }
        // H9 / oracle expression._evaluate_name: missing ref → EXPRESSION_EVAL_ERROR,
        // never silently evaluate as empty string (would mis-route branches).
        throw unresolvedFieldRef(t);
    }

    /**
     * Resolve a non-reference token as a Python literal (booleans, numbers, plain strings).
     *
     * @param stripped token with Studio prefixes removed
     * @return the literal value (never empty)
     */
    private static Optional<Object> resolveLiteral(String stripped) {
        // Python RULES rewrite bare true/false into the True/False constants (M1 / #406).
        if ("true".equalsIgnoreCase(stripped)) {
            return Optional.of(Boolean.TRUE);
        }
        if ("false".equalsIgnoreCase(stripped)) {
            return Optional.of(Boolean.FALSE);
        }
        try {
            if (stripped.contains(".")) {
                return Optional.of(Double.parseDouble(stripped));
            }
            return Optional.of(Long.parseLong(stripped));
        } catch (NumberFormatException ignored) {
            return Optional.of(strip(stripped));
        }
    }

    /**
     * Whether {@code path} looks like a Studio cross-node / bag field path (not a bare literal).
     *
     * @param path expression path (with or without {@code ${…}})
     * @return true when the path should be treated as a field ref on miss
     */
    static boolean looksLikeStudioFieldPath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String t = path.trim();
        return t.contains(".userFields.")
                || t.contains(".systemFields.")
                || t.startsWith("userFields.")
                || t.startsWith("systemFields.")
                || t.startsWith("start.")
                || t.startsWith("node_")
                || t.startsWith("node.");
    }

    /**
     * Build / log an unresolved field-ref failure (oracle {@code EXPRESSION_EVAL_ERROR} /
     * {@code WORKFLOW_BRANCH_EVALUATE_ERROR} semantics).
     *
     * @param path unresolved Studio path
     * @return exception to throw
     */
    static IllegalArgumentException unresolvedFieldRef(String path) {
        LOG.warn("Branch condition field ref unresolved; aborting eval. path={}", path);
        return new IllegalArgumentException(
                "Branch condition expression eval error: field ref unresolved: " + path);
    }

    /**
     * Whether {@code path} is a session-memory reference ({@code MEMORY_VARIABLE.*} or the Studio
     * {@code node_start.memory.*} spelling). Such refs evaluate to {@code None} when unset.
     *
     * @param path stripped {@code ${…}} inner path
     * @return true for memory references
     */
    static boolean isMemoryRef(String path) {
        if (path == null) {
            return false;
        }
        String t = path.trim();
        return "MEMORY_VARIABLE".equals(t)
                || t.startsWith("MEMORY_VARIABLE.")
                || "node_start.memory".equals(t)
                || t.startsWith("node_start.memory.")
                || "start.memory".equals(t)
                || t.startsWith("start.memory.");
    }

    /**
     * Whether {@code path} is present on the evaluation map but resolves to {@code null} — either
     * the leaf itself is null or an intermediate bag is null. Python evaluates such references to
     * {@code None}; only a genuinely missing key is an unresolved reference.
     *
     * @param root evaluation map (userFields + memory bags)
     * @param path dotted Studio path
     * @return true when every segment key exists and the resolved value is null
     */
    static boolean pathResolvesToNull(Map<String, Object> root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return false;
        }
        Object current = root;
        for (String segment : path.split("\\.")) {
            if (segment.isEmpty()) {
                return false;
            }
            if (current == null) {
                return true;
            }
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(segment)) {
                return false;
            }
            current = map.get(segment);
        }
        return current == null;
    }

    /**
     * Drop Studio path prefixes so refs resolve against branch {@code userFields} (flat or nested).
     *
     * <p>Supports {@code userFields.X}, {@code start.userFields.X}, {@code node_*.userFields.X},
     * and the matching {@code systemFields} forms.
     *
     * @param path stripped {@code ${…}} inner path
     * @return field-relative path
     */
    static String stripStudioFieldPrefixes(String path) {
        String t = path == null ? "" : path.trim();
        if (t.startsWith("userFields.")) {
            t = t.substring("userFields.".length());
        }
        if (t.startsWith("start.systemFields.")) {
            return t.substring("start.systemFields.".length());
        }
        if (t.startsWith("start.userFields.")) {
            return t.substring("start.userFields.".length());
        }
        // Studio export: ${node_start.userFields.loginFlag} / ${node_xxx.systemFields.query}
        if (t.startsWith("node_") || t.startsWith("node.")) {
            int uf = t.indexOf(".userFields.");
            if (uf >= 0) {
                return t.substring(uf + ".userFields.".length());
            }
            int sf = t.indexOf(".systemFields.");
            if (sf >= 0) {
                return t.substring(sf + ".systemFields.".length());
            }
            int mem = t.indexOf(".memory.");
            if (mem >= 0) {
                // keep node_start.memory.X for PathResolver / enrichUserFieldsWithMemory nesting
                return t;
            }
        }
        return t;
    }

    private static int lengthOf(Object o) {
        if (o == null) {
        return 0;
    }
        if (o instanceof List<?> list) {
            return list.size();
        }
        if (o instanceof Map<?, ?> map) {
            return map.size();
        }
        return String.valueOf(o).length();
    }

    private static boolean compare(String op, Object left, Object right) {
        String o = op.toLowerCase(Locale.ROOT);
        return switch (o) {
            case "eq", "equals", "==", "equal" -> pythonEquals(left, right);
            case "neq", "!=", "not_equals" -> pythonNotEquals(left, right);
            case "empty", "is_empty" -> left == null || "".equals(stringify(left));
            case "not_empty", "is_not_empty" -> left != null && !"".equals(stringify(left));
            case "contains" -> membership(left, right);
            case "in" -> membership(right, left);
            case "not_in" -> !membership(right, left);
            case "not_contains" -> !membership(left, right);
            case "gt", ">" -> relationalCompare(left, right, ">").orElse(-1) > 0;
            case "gte", ">=" -> relationalCompare(left, right, ">=").orElse(-1) >= 0;
            case "lt", "<" -> relationalCompare(left, right, "<").orElse(1) < 0;
            case "lte", "<=" -> relationalCompare(left, right, "<=").orElse(1) <= 0;
            case "true", "always" -> true;
            default -> pythonEquals(left, right);
        };
    }

    /**
     * Python {@code ==} semantics for Studio condition operands (M1 / #406, PR#756 review):
     * operands compare by their actual runtime type — never by re-interpreting numeric strings.
     *
     * <p>Oracle {@code _compare_values} evaluates the AST with the raw context values
     * ({@code evaluate_expression} maps {@code ${var}} to a safe name bound to the original
     * object), so {@code "10" == 10} is False in Python and stays False here. Numbers compare by
     * value across precisions ({@code 1} vs {@code 1.0}); {@code bool} is an {@code int} subclass
     * ({@code True == 1}), but a boolean never equals its string spelling. The {@code Eq}
     * operator additionally follows the oracle's {@code left == right and left is not None}
     * guard, so {@code None == None} is False here (and True for element equality in
     * {@link #pythonNativeEquals}, which backs {@code in} / {@code !=}).
     *
     * @param left left operand
     * @param right right operand
     * @return true when both operands are equal under Python-like typing
     */
    static boolean pythonEquals(Object left, Object right) {
        // oracle Eq: left == right and left is not None
        return left != null && pythonNativeEquals(left, right);
    }

    /**
     * Oracle {@code NotEq}: {@code left != right} with native Python equality — no
     * {@code None} exclusion, so {@code None != None} is False while {@code None != 5} is True.
     *
     * @param left left operand
     * @param right right operand
     * @return true when the operands differ under Python-like typing
     */
    static boolean pythonNotEquals(Object left, Object right) {
        return !pythonNativeEquals(left, right);
    }

    /**
     * Native Python {@code ==} (no {@code None} guard) — the element equality behind
     * {@code in}/{@code not_in} membership and the {@code !=} operator.
     *
     * @param left left operand
     * @param right right operand
     * @return true when the operands are equal under Python-like typing
     */
    static boolean pythonNativeEquals(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left instanceof Boolean lb && right instanceof Boolean rb) {
            return lb == rb;
        }
        if (left instanceof Boolean lb && right instanceof Number rn) {
            // Python bool is an int subclass: True == 1, False == 0, never a string spelling.
            return numericEquals(lb ? 1 : 0, rn);
        }
        if (right instanceof Boolean rb && left instanceof Number ln) {
            return numericEquals(rb ? 1 : 0, ln);
        }
        if (left instanceof Boolean || right instanceof Boolean) {
            return false;
        }
        if (left instanceof Number ln && right instanceof Number rn) {
            return numericEquals(ln, rn);
        }
        return Objects.equals(left, right);
    }

    /**
     * Exact numeric equality (PR#756 re-review): Python compares ints as integers —
     * {@code 2**53+1 == 2**53} is False — and an int/float mix compares the float as its
     * exact binary value ({@code 9007199254740993 == 9007199254740992.0} is False in CPython),
     * so nothing may be routed through {@code double} first. NaN equals nothing (not even
     * itself); ±Infinity equals only the same infinity — never a finite value, not even a
     * huge integer whose {@code doubleValue()} overflows to Infinity.
     *
     * @param a left number
     * @param b right number
     * @return true when the two numbers are equal under exact Python semantics
     */
    static boolean numericEquals(Number a, Number b) {
        OptionalDouble na = nonFiniteValue(a);
        OptionalDouble nb = nonFiniteValue(b);
        if (na.isPresent() && nb.isPresent()) {
            // NaN / ±Inf against another NaN / ±Inf: NaN equals nothing, same-sign infinities equal
            return na.getAsDouble() == nb.getAsDouble();
        }
        if (na.isPresent() || nb.isPresent()) {
            // NaN / ±Inf never equals a finite value (including huge integers)
            return false;
        }
        return toExactBigDecimal(a).compareTo(toExactBigDecimal(b)) == 0;
    }

    /**
     * Exact numeric ordering (see {@link #numericEquals}) — a plain {@code Double.compare}
     * would collapse adjacent integers above 2^53. Callers must exclude NaN first: NaN is
     * unordered against everything in Python ({@code nan > 1.0} is False), which no int can
     * express. ±Infinity sorts by sign without going through {@code doubleValue()} — a huge
     * integer overflows there and must not be mistaken for Infinity.
     *
     * @param a left number (not NaN)
     * @param b right number (not NaN)
     * @return negative / zero / positive when a is less / equal / greater than b
     */
    private static int numericCompare(Number a, Number b) {
        OptionalDouble na = nonFiniteValue(a);
        OptionalDouble nb = nonFiniteValue(b);
        if (na.isPresent() && nb.isPresent()) {
            return Double.compare(na.getAsDouble(), nb.getAsDouble());
        }
        if (na.isPresent()) {
            return na.getAsDouble() > 0 ? 1 : -1;
        }
        if (nb.isPresent()) {
            return nb.getAsDouble() > 0 ? -1 : 1;
        }
        return toExactBigDecimal(a).compareTo(toExactBigDecimal(b));
    }

    /**
     * NaN / ±Infinity can only originate from an actual floating-point type ({@code Double} /
     * {@code Float}). An integral {@code doubleValue()} overflow (10^400 → {@code Infinity})
     * does not make the value non-finite — only a real NaN / ±Infinity is reported.
     *
     * @param n number to inspect
     * @return the non-finite double value, or empty when the number is finite
     */
    private static OptionalDouble nonFiniteValue(Number n) {
        if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
            return OptionalDouble.of(d);
        }
        if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
            return OptionalDouble.of(f.doubleValue());
        }
        return OptionalDouble.empty();
    }

    /**
     * Exact value of a number: integral types by their integer value ({@code long} /
     * {@code BigInteger} — never through {@code double}), floating point as the exact binary
     * value of its {@code double}. Callers must exclude NaN / Infinity first
     * ({@code BigDecimal(double)} rejects them).
     *
     * @param n number to convert
     * @return exact value as a {@code BigDecimal}
     */
    private static BigDecimal toExactBigDecimal(Number n) {
        if (n instanceof BigInteger bi) {
            return new BigDecimal(bi);
        }
        if (n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long) {
            return BigDecimal.valueOf(n.longValue());
        }
        return new BigDecimal(n.doubleValue());
    }

    /**
     * {@code left in right} with Python {@code in} semantics: element equality for lists, key
     * lookup for maps, substring for string containers.
     *
     * @param container container
     * @param member member
     * @return result
     * @since 0.1.0
     */
    private static boolean membership(Object container, Object member) {
        if (container instanceof List<?> list) {
            for (Object item : list) {
                if (pythonNativeEquals(item, member)) {
                    return true;
                }
            }
            return false;
        }
        if (container instanceof Map<?, ?> map) {
            // Python `in` on a dict scans keys only — values are never membership targets.
            for (Object key : map.keySet()) {
                if (pythonNativeEquals(key, member)) {
                    return true;
                }
            }
            return false;
        }
        return stringify(container).contains(stringify(member));
    }

    /**
     * Container operand of an {@code in} / {@code not_in} test.
     *
     * <p>Python reads a bracketed operand as a list literal, so {@code "a" in ["ab"]} is element
     * equality — never a substring hit. Only literals written in the condition are parsed: an
     * operand resolved from a variable keeps its real type, and a bracket form that does not parse
     * keeps the previous string semantics.
     *
     * @param raw raw condition operand
     * @param resolved resolved operand
     * @return parsed list literal, or the resolved operand
     */
    private static Object membershipContainer(Object raw, Object resolved) {
        if (raw instanceof String s) {
            List<Object> literal = new ArrayList<>();
            if (tryParseListLiteral(s, literal)) {
                return literal;
            }
        }
        return resolved;
    }

    /**
     * Parse a list literal written in a condition ({@code ["a","b"]} / {@code [1, 2]} / {@code []}).
     *
     * <p>Both Studio's single quotes and JSON double quotes are accepted, matching the Python AST
     * the oracle evaluates. A bracket form that does not parse leaves the caller on the string
     * semantics.
     *
     * @param token raw operand
     * @param out parsed elements on success (empty for {@code []}); contents undefined on failure
     * @return true when the token is a list literal
     */
    private static boolean tryParseListLiteral(Object token, List<Object> out) {
        if (!(token instanceof String raw)) {
            return false;
        }
        String t = stripOuterParens(raw.trim());
        if (t.length() < 2 || t.charAt(0) != '[' || t.charAt(t.length() - 1) != ']') {
            return false;
        }
        String body = t.substring(1, t.length() - 1).trim();
        if (body.isEmpty()) {
            return true;
        }
        for (String part : splitTopLevel(body, ",")) {
            Optional<Object> item = parseListElement(part.trim());
            if (item.isPresent() && item.get() == NOT_LITERAL) {
                return false;
            }
            out.add(item.orElse(null));
        }
        return true;
    }

    /**
     * Parse one element of a list literal.
     *
     * @param element trimmed element text
     * @return element value ({@link Optional#empty()} for {@code None} / {@code null}), or
     *     {@link #NOT_LITERAL}
     */
    private static Optional<Object> parseListElement(String element) {
        if (element.length() >= 2) {
            char quote = element.charAt(0);
            if ((quote == '\'' || quote == '"') && element.charAt(element.length() - 1) == quote) {
                String inner = element.substring(1, element.length() - 1);
                // A quote left inside means this element is an expression ("a" + "b"), not a literal.
                if (inner.indexOf(quote) < 0) {
                    return Optional.of(inner);
                }
                return Optional.of(NOT_LITERAL);
            }
        }
        if ("true".equalsIgnoreCase(element)) {
            return Optional.of(Boolean.TRUE);
        }
        if ("false".equalsIgnoreCase(element)) {
            return Optional.of(Boolean.FALSE);
        }
        if ("None".equals(element) || "null".equals(element)) {
            return Optional.empty();
        }
        try {
            if (element.contains(".")) {
                return Optional.of(Double.parseDouble(element));
            }
            return Optional.of(Long.parseLong(element));
        } catch (NumberFormatException ignored) {
            return Optional.of(NOT_LITERAL);
        }
    }

    private static String stringify(Object o) {
        if (o instanceof Optional<?> opt) {
        return opt.map(String::valueOf).orElse("");
    }
        return o == null ? "" : String.valueOf(o);
    }

    private static String strip(String s) {
        if ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\""))) {
        return s.substring(1, s.length() - 1);
    }
        return s;
    }

    private static String stripRef(String s) {
        String t = s.trim();
        if (t.startsWith("${") && t.endsWith("}")) {
            return t.substring(2, t.length() - 1).trim();
        }
        return t;
    }

    private static String stripOuterParens(String s) {
        String t = s.trim();
        while (t.startsWith("(") && t.endsWith(")") && balanced(t.substring(1, t.length() - 1))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        return t;
    }

    private static boolean balanced(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth < 0) {
                    return false;
                }
            } else {
                String.valueOf(Boolean.FALSE);
            }
        }
        return depth == 0;
    }

    private static boolean containsTopLevel(String s, String op) {
        return !splitTopLevel(s, op).isEmpty() && splitTopLevel(s, op).size() > 1;
    }
    private static List<String> splitTopLevel(String s, String op) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean inQuote = false;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == quote) {
                    inQuote = false;
                }
                i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                inQuote = true;
                quote = c;
                i++;
                continue;
            }
            if (c == '(') {
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                depth--;
                i++;
                continue;
            }
            if (depth == 0 && s.startsWith(op, i)) {
                parts.add(s.substring(start, i));
                i += op.length();
                start = i;
                continue;
            }
            i++;
        }
        parts.add(s.substring(start));
        return parts;
    }

    private static Object firstObj(Map<?, ?> m, String a, String b) {
        Object v = m.get(a);
        return v != null ? v : m.get(b);
    }

    private static Object first(Map<?, ?> m, String a, String b, Object def) {
        Object v = firstObj(m, a, b);
        return v != null ? v : def;
    }

    /**
     * Python 3 ordering: two numbers (bool counts — it is an {@code int} subclass) compare
     * numerically, two strings compare lexicographically. Every other combination — a string
     * against a number (even a numeric-looking one like {@code "10"}), {@code None}, containers —
     * is a type error in Python and raises here (PR#756 review: no numeric reinterpretation of
     * strings in the comparator). NaN is unordered against everything in Python
     * ({@code nan > 1.0} is False), so a NaN operand yields {@link OptionalInt#empty()} — the
     * orElse sentinels at the call sites turn every ordering operator false.
     *
     * @param left left operand
     * @param right right operand
     * @param pyOp Python operator symbol used in the TypeError message
     * @return compare result, or empty when either operand is NaN
     * @throws BranchTypeError when the operand types are not orderable in Python
     */
    private static OptionalInt relationalCompare(Object left, Object right, String pyOp) {
        Optional<Number> ld = pyNumeric(left);
        Optional<Number> rd = pyNumeric(right);
        if (ld.isPresent() && rd.isPresent()) {
            if (isNan(ld.get()) || isNan(rd.get())) {
                return OptionalInt.empty();
            }
            return OptionalInt.of(numericCompare(ld.get(), rd.get()));
        }
        if (left instanceof String ls && right instanceof String rs) {
            return OptionalInt.of(ls.compareTo(rs));
        }
        // Python: TypeError("'<' not supported between instances of 'str' and 'int'")
        throw new BranchTypeError("Error evaluating AST: '" + pyOp
                + "' not supported between instances of '" + pythonTypeName(left)
                + "' and '" + pythonTypeName(right) + "'");
    }

    /**
     * NaN test for an ordering operand — only an actual floating-point value can be NaN.
     *
     * @param n operand
     * @return true when the operand is NaN
     */
    private static boolean isNan(Number n) {
        OptionalDouble nf = nonFiniteValue(n);
        return nf.isPresent() && Double.isNaN(nf.getAsDouble());
    }

    /**
     * Numeric view of an operand for ordering — Python orders {@code bool} as an {@code int}
     * subclass, so {@code True > 0} holds. Strings are never numeric here: the oracle binds the
     * raw runtime value to the variable name, so a string stays a string even when it parses as
     * a number. The original {@code Number} is kept (not its {@code double}) so exact
     * comparison survives integers above 2^53.
     *
     * @param o operand
     * @return the numeric value, or empty when the operand is not orderable as a number
     */
    private static Optional<Number> pyNumeric(Object o) {
        if (o instanceof Boolean b) {
            return Optional.of(b ? 1 : 0);
        }
        if (o instanceof Number n) {
            return Optional.of(n);
        }
        return Optional.empty();
    }

    /**
     * Python type name of an operand — the oracle's TypeError text names the runtime types.
     *
     * @param value operand
     * @return Python type name ({@code str} / {@code int} / {@code float} / {@code bool} / …)
     */
    private static String pythonTypeName(Object value) {
        if (value == null) {
            return "NoneType";
        }
        if (value instanceof Boolean) {
            return "bool";
        }
        if (value instanceof Long || value instanceof Integer) {
            return "int";
        }
        if (value instanceof Number) {
            return "float";
        }
        if (value instanceof String) {
            return "str";
        }
        if (value instanceof Map) {
            return "dict";
        }
        if (value instanceof List) {
            return "list";
        }
        return "object";
    }

    /**
     * Python {@code TypeError} equivalent raised by a mixed-type relational compare.
     *
     * <p>Internal marker: {@link #matches(Object, Map, String)} converts it into the
     * {@link NodeExecutionException} the oracle raises, so the evaluator itself stays free of node
     * identity.
     */
    private static final class BranchTypeError extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        BranchTypeError(String message) {
            super(message);
        }
    }
}
