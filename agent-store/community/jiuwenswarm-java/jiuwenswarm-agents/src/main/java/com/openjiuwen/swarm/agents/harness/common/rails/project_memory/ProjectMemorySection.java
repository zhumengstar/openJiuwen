/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.project_memory;

import com.openjiuwen.core.singleagent.prompts.PromptSection;

import java.util.Map;

/**
 * Build the {@code project_memory} prompt section.
 *
 * <p>Translates {@code rails/project_memory/section.py}. Always populates both
 * {@code cn} and {@code en} content keys.
 *
 * @since 0.2.5
 */
public final class ProjectMemorySection {

    public static final String SECTION_NAME = "project_memory";

    private ProjectMemorySection() {
    }

    /**
     * Build the project-memory prompt section.
     *
     * @param mergedContent the merged memory file text
     * @param priority      section priority
     * @return a {@link PromptSection} with both {@code cn} and {@code en} content
     */
    public static PromptSection buildProjectMemorySection(String mergedContent, int priority) {
        String body = mergedContent != null ? mergedContent.strip() : "";
        String cnHeader = "# 项目记忆\n\n";
        String cnNote = body.isEmpty()
                ? "（暂无项目记忆文件）\n"
                : body + "\n";
        String enHeader = "# Project Memory\n\n";
        String enNote = body.isEmpty()
                ? "(No project memory files yet)\n"
                : body + "\n";

        return new PromptSection(
                SECTION_NAME,
                Map.of("cn", cnHeader + cnNote, "en", enHeader + enNote),
                priority);
    }
}
