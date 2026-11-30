/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import java.util.Optional;

/**
 * Pre-check of an exact-match edit, run before asking the user to confirm it.
 *
 * <p>An edit whose old text is missing, or appears more than once without replace-all, fails anyway; asking
 * for a confirmation first only makes the user approve a call that then errors. The messages match the edit tool's
 * own errors.</p>
 *
 * @since 0.1.3
 */
public final class EditPrecheck {
    private EditPrecheck() {
    }

    /**
     * Why the edit cannot succeed, if it cannot.
     *
     * @param content current file text
     * @param oldString text to replace
     * @param isReplaceAll whether every occurrence is replaced
     * @param path path as the model gave it (for the message)
     * @return error text; empty when the edit can apply
     */
    public static Optional<String> problem(final String content, final String oldString, final boolean isReplaceAll,
            final String path) {
        if (content == null || oldString == null || oldString.isEmpty()) {
            return Optional.empty();
        }
        int first = content.indexOf(oldString);
        if (first < 0) {
            return Optional.of("old_string not found in " + path);
        }
        if (!isReplaceAll && content.indexOf(oldString, first + oldString.length()) >= 0) {
            int count = 0;
            for (int at = first; at >= 0; at = content.indexOf(oldString, at + oldString.length())) {
                count++;
            }
            return Optional.of("old_string appears multiple times (" + count + ") in " + path
                    + "—provide more context to make it unique, or set replace_all=true");
        }
        return Optional.empty();
    }
}
