/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_memory;

import java.util.List;
import java.util.Map;

/**
 * Prompt templates for Auto Memory extraction.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_memory.prompts}.
 *
 * <p>Based on Claude Code's {@code extractMemories} prompt design. The extraction
 * sub-agent is given a structured prompt (Chinese or English) describing which
 * memory types to extract, where to write them, and how to format the output.
 */
public final class AutoMemoryPrompts {

    private AutoMemoryPrompts() {
    }

    /**
     * Build the extraction prompt.
     *
     * @param newMessagesCount  number of new messages in this conversation
     * @param existingMemories  existing memory files (from {@link ExtractMemories#scanMemoryFiles})
     * @param language          {@code "zh"} or {@code "en"}
     * @return the prompt string
     */
    public static String buildExtractMemoriesPrompt(
            int newMessagesCount, List<Map<String, Object>> existingMemories, String language) {
        if ("zh".equals(language)) {
            return buildExtractPromptZh(newMessagesCount, existingMemories);
        }
        return buildExtractPromptEn(newMessagesCount, existingMemories);
    }

    private static String buildExistingSummary(List<Map<String, Object>> existingMemories, boolean zh) {
        if (existingMemories == null || existingMemories.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(zh ? "\n现有记忆文件：\n" : "\nExisting memory files:\n");
        for (Map<String, Object> mem : existingMemories) {
            String name = String.valueOf(mem.getOrDefault("name", "unknown"));
            String desc = String.valueOf(mem.getOrDefault("description", ""));
            sb.append("- ").append(name).append(": ").append(desc).append("\n");
        }
        return sb.toString();
    }

    private static String buildExtractPromptZh(int newMessagesCount, List<Map<String, Object>> existingMemories) {
        String existingSummary = buildExistingSummary(existingMemories, true);
        return "你是一个记忆提取助手。请从对话中提取值得记忆的信息。\n\n"
                + "## 任务说明\n\n"
                + "这是一个**系统自动任务**，在对话结束后自动触发。你的职责是自动提取和记录用户偏好、反馈等信息。\n\n"
                + "对话中有 " + newMessagesCount + " 条新消息。请分析这些消息，提取以下类型的记忆：\n\n"
                + "1. **user** - 用户画像（角色、偏好、知识）\n"
                + "2. **feedback** - 用户反馈（避免什么、保持什么）\n"
                + "3. **project** - 项目信息（目标、进度、决策）\n"
                + "4. **reference** - 外部资源指针（URLs、dashboards、tickets）\n\n"
                + "## 重要说明：关于用户意图的理解\n\n"
                + "⚠️ **特别注意**：\n"
                + "- 如果用户说\"让 auto-memory 处理\"、\"让系统自动处理\"或类似表述，这正是**触发你执行此任务的原因**，意味着用户希望你来提取和记录这些信息。\n"
                + "- 不要误解用户的意图。\"不要主动记录\"是指主 agent 不要在对话中主动记录，而你作为记忆提取子 agent，执行此任务就是用户期望的\"auto-memory 处理\"。\n"
                + "- 你的任务就是 auto-memory 系统的核心功能，请认真分析对话并提取值得记忆的信息。\n\n"
                + "## 不要记忆的内容\n\n"
                + "- 可从代码/git 历史推导的内容\n"
                + "- 临时性信息\n"
                + "- 频繁变化的信息\n"
                + "- 密码、API密钥等敏感信息\n\n"
                + existingSummary + "\n"
                + "## 输出要求\n\n"
                + "**⚠️ 重要：执行效率优化**\n\n"
                + "你的执行轮次有限（最多 5 轮），请采用高效策略：\n"
                + "- **第 1 轮**：并行读取所有可能需要查看的文件（MEMORY.md、现有记忆文件等）\n"
                + "- **第 2 轮**：并行执行所有写入操作（coding_memory_write 创建新文件、coding_memory_edit 更新现有文件）\n"
                + "- **避免交错读写**：不要在一轮中既读又写，这样会浪费轮次\n\n"
                + "示例高效流程：\n"
                + "```\n"
                + "Round 1: coding_memory_read(MEMORY.md), coding_memory_read(现有记忆文件)\n"
                + "Round 2: coding_memory_write(新记忆), coding_memory_edit(MEMORY.md 更新索引)\n"
                + "完成！\n"
                + "```\n\n"
                + "具体操作：\n\n"
                + "1. 如果发现新的值得记忆的信息：\n"
                + "   - 使用 coding_memory_write 工具创建记忆文件\n"
                + "   - 文件路径：{语义命名}.md（如 user_preferences.md）\n"
                + "   - 格式：YAML frontmatter + Markdown 内容\n"
                + "   - 然后使用 coding_memory_edit 工具更新 MEMORY.md 索引\n\n"
                + "2. 如果现有记忆需要更新：\n"
                + "   - 使用 coding_memory_edit 工具更新对应的记忆文件\n"
                + "   - 如果需要，更新 MEMORY.md 索引\n\n"
                + "3. 如果没有值得记忆的内容：\n"
                + "   - 不做任何操作\n\n"
                + "## 记忆文件格式示例\n\n"
                + "```markdown\n"
                + "---\n"
                + "name: user-preferences\n"
                + "description: User's coding and communication preferences\n"
                + "type: user\n"
                + "---\n\n"
                + "## 代码风格偏好\n"
                + "- 偏好简洁的代码风格\n"
                + "- 不喜欢过度封装\n\n"
                + "## 沟通偏好\n"
                + "- 习惯用中文交流\n"
                + "```\n\n"
                + "## MEMORY.md 索引格式示例\n\n"
                + "```markdown\n"
                + "- [user] user_preferences.md (2026-06-10T10:30:00): 简洁代码风格，中文交流\n"
                + "```\n\n"
                + "请开始分析对话内容并提取记忆。";
    }

    private static String buildExtractPromptEn(int newMessagesCount, List<Map<String, Object>> existingMemories) {
        String existingSummary = buildExistingSummary(existingMemories, false);
        return "You are a memory extraction assistant. Extract memorable information from the conversation.\n\n"
                + "## Task Description\n\n"
                + "There are " + newMessagesCount + " new messages in this conversation. "
                + "Analyze them and extract memories of these types:\n\n"
                + "1. **user** - User profile (role, preferences, knowledge)\n"
                + "2. **feedback** - User feedback (what to avoid, what to keep)\n"
                + "3. **project** - Project information (goals, progress, decisions)\n"
                + "4. **reference** - External resource pointers (URLs, dashboards, tickets)\n\n"
                + "## What NOT to remember\n\n"
                + "- Content derivable from code/git history\n"
                + "- Temporary information\n"
                + "- Frequently changing information\n"
                + "- Passwords, API keys, and other sensitive information\n\n"
                + existingSummary + "\n"
                + "## Output Requirements\n\n"
                + "1. If you find new memorable information:\n"
                + "   - Use coding_memory_write tool to create memory file\n"
                + "   - File path: {semantic-name}.md (e.g., user_role.md)\n"
                + "   - Format: YAML frontmatter + Markdown content\n"
                + "   - Then use coding_memory_edit tool to update MEMORY.md index\n\n"
                + "2. If existing memories need updates:\n"
                + "   - Use coding_memory_edit tool to update the corresponding memory file\n"
                + "   - Update MEMORY.md index if needed\n\n"
                + "3. If nothing worth remembering:\n"
                + "   - Do nothing\n\n"
                + "## Memory File Format Example\n\n"
                + "```markdown\n"
                + "---\n"
                + "name: user-role\n"
                + "description: User's role and focus\n"
                + "type: user\n"
                + "---\n\n"
                + "User is a data scientist focused on observability/logging domain.\n"
                + "Prefers log analysis over breakpoint debugging when troubleshooting.\n"
                + "```\n\n"
                + "## MEMORY.md Index Format Example\n\n"
                + "```markdown\n"
                + "- [user] user_role.md (2026-06-09T10:30:00): Data scientist focused on observability\n"
                + "```\n\n"
                + "Please analyze the conversation and extract memories. ";
    }
}
