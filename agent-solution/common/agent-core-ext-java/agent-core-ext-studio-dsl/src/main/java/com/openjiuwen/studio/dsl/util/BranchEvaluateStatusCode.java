/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

/**
 * Python {@code StatusCode} branch-component codes (101621-101650) produced by
 * {@link ConditionEvaluator}.
 *
 * <p>Oracle {@code util.py}: {@code evaluate_expression} delegates to {@code _evaluate_ast}, whose
 * {@code except Exception} wraps every failure raised while evaluating the AST — a mixed-type
 * relational compare ({@code "abc" > 5} → {@code TypeError}) included — in
 * {@code EXPRESSION_CONDITION_EVAL_ERROR} (101624). The outer handler of {@code evaluate_expression}
 * ({@code WORKFLOW_BRANCH_EVALUATE_ERROR}, 101622) is shadowed by that inner one and only fires for
 * failures outside AST evaluation; the sibling codes 101621/101623 have no Java producer either.
 *
 * @since 2026-09-29
 */
public enum BranchEvaluateStatusCode {
    /** {@code Expression condition eval error, as {error_msg}}. */
    EXPRESSION_CONDITION_EVAL_ERROR(101624, "Expression condition eval error, as {error_msg}");

    private final int code;
    private final String template;

    BranchEvaluateStatusCode(int code, String template) {
        this.code = code;
        this.template = template;
    }

    /**
     * code.
     *
     * @return result
     * @since 0.1.0
     */
    public int code() {
        return code;
    }

    /**
     * message.
     *
     * @param errorMsg Python-style error detail
     * @return rendered oracle message
     * @since 0.1.0
     */
    public String message(String errorMsg) {
        return template.replace("{error_msg}", errorMsg == null ? "" : errorMsg);
    }
}
