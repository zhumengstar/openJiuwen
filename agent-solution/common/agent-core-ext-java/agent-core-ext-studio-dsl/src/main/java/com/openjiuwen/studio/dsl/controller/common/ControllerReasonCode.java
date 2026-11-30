/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import java.util.regex.Matcher;

/**
 * Controller runtime reason codes, mirroring the Python
 * {@code jiuwen/common/exception/status_code.py} entries consumed by this port.
 *
 * @since 0.1.1
 */
public enum ControllerReasonCode {
    /**
     * status_code.py:693 — max task iterations reached.
     */
    WORKFLOW_REACH_MAX_ITERATION(101908, "Task {task_id} reached max iterations {max_iteration}"),

    /**
     * status_code.py:474 — intent detection produced no usable output.
     */
    WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR(101093,
            "Intent detection output has error with error message={error_msg}"),

    /**
     * status_code.py:1015 — controller intent detection failed.
     */
    CONTROLLER_INTENT_DETECTION_ERROR(103104, "Controller intent detection--Error {}");

    private final int code;
    private final String errmsg;

    ControllerReasonCode(int code, String errmsg) {
        this.code = code;
        this.errmsg = errmsg;
    }

    /**
     * Numeric code (Python {@code StatusCode.code}).
     *
     * @return code
     * @since 0.1.1
     */
    public int getCode() {
        return code;
    }

    /**
     * Template text (Python {@code StatusCode.errmsg}).
     *
     * @return template
     * @since 0.1.1
     */
    public String errmsg() {
        return errmsg;
    }

    /**
     * Fill the {@code {}} placeholders sequentially.
     *
     * @param args args
     * @return formatted message
     * @since 0.1.1
     */
    public String format(String... args) {
        String result = errmsg;
        for (String arg : args) {
            // 注入安全:实参来自宿主异常文本(如 ControllerPlanner:427 的 e.getMessage()),
            // 其中的 $/\ 在 replaceFirst 里会被当作替换引用解析并抛 IAE/IndexOutOfBounds
            result = result.replaceFirst("\\{}", Matcher.quoteReplacement(arg == null ? "null" : arg));
        }
        return result;
    }
}
