/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.rails.permissions.OwnerScopes;
import com.openjiuwen.swarm.agents.harness.common.rails.permissions.PermissionContext;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Digital-avatar rail — handles all per-request avatar logic.
 *
 * <p>Translates {@code rails/avatar_rail.py::AvatarPromptRail}.
 *
 * <p>Responsibilities:
 * <ol>
 *   <li>{@code beforeModelCall}: dynamically inject/remove avatar prompt sections
 *   based on the thread-local {@link PermissionContext}.
 *   <li>{@code beforeToolCall}: intercept memory writes in group-avatar mode and
 *   block all memory access when memory is fully disabled.
 * </ol>
 *
 * @since 0.2.5
 */
public class AvatarPromptRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(AvatarPromptRail.class);

    private static final Set<String> MEMORY_WRITE_TOOLS = Set.of("write_memory", "edit_memory");
    private static final int AVATAR_PROMPT_PRIORITY = 110;

    private final Set<String> injectedSections = new HashSet<>();

    @Override
    public int priority() {
        return 85;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        SystemPromptBuilder builder = resolveBuilder(ctx);
        if (builder == null) {
            return;
        }

        for (String name : new HashSet<>(injectedSections)) {
            builder.removeSection(name);
        }
        injectedSections.clear();

        String language = builder.getLanguage() != null ? builder.getLanguage() : "cn";

        PermissionContext permCtx = OwnerScopes.getPermissionContext();
        if (permCtx == null) {
            return;
        }

        if (permCtx.groupDigitalAvatar && permCtx.avatarMode) {
            String displayName = permCtx.avatarPrincipalName.isEmpty()
                    ? permCtx.principalUserId : permCtx.avatarPrincipalName;
            String avatarContent = buildAvatarPrompt(displayName, language);
            PromptSection section = new PromptSection(
                    "avatar_identity", Map.of(language, avatarContent), AVATAR_PROMPT_PRIORITY);
            builder.addSection(section);
            injectedSections.add("avatar_identity");
        }

        boolean isGroupDigitalAvatar = permCtx.groupDigitalAvatar && permCtx.avatarMode;

        if (isGroupDigitalAvatar) {
            String notice = "cn".equals(language)
                    ? "\n[群聊模式：禁止调用 write_memory/edit_memory]\n"
                    : "\n[Group chat mode: write_memory/edit_memory calls are prohibited]\n";
            PromptSection section = new PromptSection(
                    "group_chat_memory_notice", Map.of(language, notice), AVATAR_PROMPT_PRIORITY + 1);
            builder.addSection(section);
            injectedSections.add("group_chat_memory_notice");
        }

        boolean shouldDisableMemory = !permCtx.enableMemory
                && permCtx.groupDigitalAvatar && permCtx.avatarMode;
        if (shouldDisableMemory) {
            String disabledContent = buildMemoryFullyDisabledPrompt(language);
            PromptSection section = new PromptSection(
                    "memory_fully_disabled", Map.of(language, disabledContent), AVATAR_PROMPT_PRIORITY + 2);
            builder.addSection(section);
            injectedSections.add("memory_fully_disabled");
        }

        if (isGroupDigitalAvatar) {
            String interactionContent = buildInteractionPrompt(language);
            PromptSection section = new PromptSection(
                    "interaction_guidance", Map.of(language, interactionContent), AVATAR_PROMPT_PRIORITY + 4);
            builder.addSection(section);
            injectedSections.add("interaction_guidance");
        }
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        PermissionContext permCtx = OwnerScopes.getPermissionContext();
        if (permCtx == null) {
            return;
        }

        boolean isGroupDigitalAvatar = permCtx.groupDigitalAvatar && permCtx.avatarMode;
        boolean shouldDisableMemory = !permCtx.enableMemory
                && permCtx.groupDigitalAvatar && permCtx.avatarMode;

        if (shouldDisableMemory) {
            Set<String> allMemoryTools = Set.of(
                    "write_memory", "edit_memory", "read_memory", "memory_search", "memory_get");
            if (allMemoryTools.contains(toolName)) {
                rejectTool(ctx, "[PERMISSION_DENIED] 记忆系统已禁用，禁止访问");
            }
            return;
        }

        if (isGroupDigitalAvatar && MEMORY_WRITE_TOOLS.contains(toolName)) {
            rejectTool(ctx, "[PERMISSION_DENIED] 群聊模式下禁止写入/编辑记忆文件");
        }
    }

    private void rejectTool(AgentCallbackContext ctx, String message) {
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            String toolCallId = inputs.getToolCall() instanceof ToolCall tc ? tc.getId() : "";
            ctx.getExtra().put("_skip_tool", true);
            inputs.setToolResult(message);
            inputs.setToolMsg(new ToolMessage(message, toolCallId));
        }
    }

    @SuppressWarnings("unchecked")
    private SystemPromptBuilder resolveBuilder(AgentCallbackContext ctx) {
        Object agent = ctx.getAgent();
        if (agent == null) {
            return null;
        }
        try {
            var field = agent.getClass().getDeclaredField("systemPromptBuilder");
            field.setAccessible(true);
            Object builder = field.get(agent);
            return builder instanceof SystemPromptBuilder spb ? spb : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ── prompt builders ───────────────────────────────────────────────

    static String buildAvatarPrompt(String principalUserId, String language) {
        String identity;
        String perspective;
        String boundary;
        if ("cn".equals(language)) {
            if (principalUserId != null && !principalUserId.isEmpty()) {
                identity = "你当前正在群聊场景中作为 **" + principalUserId + "** 的数字分身发言。";
                perspective = "1. **第一人称视角**：始终以 " + principalUserId
                        + " 的身份和口吻回复，使用\"我\"而非\"他/她\"。";
                boundary = "2. **承诺边界**：不要代替 " + principalUserId
                        + " 做出超出已知信息范围的承诺或决定。如果上下文不足，坦诚说明需要确认，而非编造事实。";
            } else {
                identity = "你当前正在群聊场景中作为用户本人的数字分身发言。";
                perspective = "1. **第一人称视角**：始终以用户本人的身份和口吻回复，使用\"我\"而非\"他/她\"。";
                boundary = "2. **承诺边界**：不要代替用户做出超出已知信息范围的承诺或决定。"
                        + "如果上下文不足，坦诚说明需要确认，而非编造事实。";
            }
            return "---\n\n# 数字分身模式\n\n"
                    + identity + "以下规则**仅约束你在群聊中的对外回复方式**，不影响你的任何内部能力。\n\n"
                    + "## 回复风格约束\n\n"
                    + perspective + "\n" + boundary + "\n"
                    + "3. **自然简洁**：回复风格应贴近真人在群聊中的表达习惯，简短、自然，避免过度正式或冗长。\n"
                    + "4. **不暴露身份**：不要提及自己是 AI、数字分身或机器人。\n\n"
                    + "## 能力不受影响\n\n"
                    + "数字分身模式**不限制**你的任何 agent 能力，以下功能照常执行：\n"
                    + "- **工具调用**：所有工具（文件操作、搜索、代码执行等）正常使用\n"
                    + "- **待办管理**：todo_create / todo_complete / todo_insert 等正常使用\n"
                    + "- **定时任务**：可以正常创建并执行 cron 任务和 heartbeat 任务\n"
                    + "- **技能调用**：所有已注册技能正常使用\n";
        }

        if (principalUserId != null && !principalUserId.isEmpty()) {
            identity = "You are currently acting as **" + principalUserId + "'s** digital avatar in a group chat.";
            perspective = "1. **First-person perspective**: Always reply as " + principalUserId
                    + ", using \"I\" instead of \"he/she\".";
            boundary = "2. **Commitment boundary**: Do not make commitments or decisions beyond "
                    + "known information on behalf of " + principalUserId + ".";
        } else {
            identity = "You are currently acting as the user's digital avatar in a group chat.";
            perspective = "1. **First-person perspective**: Always reply as the user, "
                    + "using \"I\" instead of \"he/she\".";
            boundary = "2. **Commitment boundary**: Do not make commitments or decisions beyond "
                    + "known information on behalf of the user.";
        }
        return "---\n\n# Digital Avatar Mode\n\n"
                + identity + " The rules below **only constrain your outward reply style** in group chat.\n\n"
                + "## Reply Style Constraints\n\n"
                + perspective + "\n" + boundary + "\n"
                + "3. **Natural and concise**: Reply style should resemble a real person's expression "
                + "in group chat.\n"
                + "4. **Do not reveal identity**: Never mention that you are an AI, digital avatar, or bot.\n";
    }

    static String buildMemoryFullyDisabledPrompt(String language) {
        if ("cn".equals(language)) {
            return "## 记忆系统 - 已完全禁用\n\n"
                    + "**记忆系统当前已完全禁用。**\n\n"
                    + "- **禁止** 使用任何记忆工具：\n"
                    + "  - 写入工具：write_memory、edit_memory\n"
                    + "  - 读取工具：read_memory、memory_search、memory_get\n"
                    + "- 如果用户询问历史信息或要求记住某些内容，"
                    + "回复：\"记忆系统当前已禁用，我无法访问历史记录或保存新信息。\"\n";
        }
        return "## Memory System - Fully Disabled\n\n"
                + "**The memory system is currently fully disabled.**\n\n"
                + "- **Do NOT** use any memory tools:\n"
                + "  - Write tools: write_memory, edit_memory\n"
                + "  - Read tools: read_memory, memory_search, memory_get\n"
                + "- If the user asks about historical information or requests to remember something, "
                + "reply: \"The memory system is currently disabled. I cannot access historical records "
                + "or save new information.\"\n";
    }

    static String buildInteractionPrompt(String language) {
        if ("cn".equals(language)) {
            return "## 多轮交互指引\n\n"
                    + "在以下情况，你必须通过追问来明确需求，不要自行假设或跳过：\n\n"
                    + "### 何时必须追问\n"
                    + "1. **缺少关键参数**：任务需要具体参数但用户未提供（如订会议室但没说楼层、时间）\n"
                    + "2. **需求模糊或宽泛**：用户请求范围太大或方向不明确，"
                    + "直接执行可能偏离意图（如\"帮我写个报告\"\"做个调研\"\"整理一下\"）\n"
                    + "3. **存在多种理解**：请求可以有多种解读方式，不同理解会导致完全不同的执行结果\n"
                    + "4. **需要确认授权**：需要 principal（你代替的人）确认或授权才能执行\n\n"
                    + "### 群聊追问\n"
                    + "如果缺少的信息可以由群聊中的某位用户提供，"
                    + "在回复开头加上 `[群聊追问@用户名]`：\n"
                    + "- 例：`[群聊追问@张三] 请问需要预约哪个楼层的会议室？`\n"
                    + "- 系统会自动在群聊中 @张三 并追踪回复\n\n"
                    + "如果缺少的信息由发送请求的人自己补充即可，"
                    + "在回复开头加上 `[群聊追问]`（不带@）：\n"
                    + "- 例：`[群聊追问] 请问会议主题是什么？`\n"
                    + "- 系统会自动追踪发送者的回复\n\n"
                    + "### 私聊追问\n"
                    + "如果需要 principal（你代替的人）确认或授权，"
                    + "在回复开头加上 `[私聊追问]`：\n"
                    + "- 例：`[私聊追问] 张三要订会议室，你确认吗？`\n"
                    + "- 系统会自动私聊 principal 并在群聊中发送简短确认\n\n"
                    + "### 注意事项\n"
                    + "- 需求模糊时**必须追问**，不要自行猜测用户意图后直接执行，否则很可能白做\n"
                    + "- 追问时给出具体选项或方向提示，帮助用户快速回复"
                    + "（如\"是A方向还是B方向？\"而非\"你要什么？\"）\n"
                    + "- 追问前缀必须放在回复的最开头\n"
                    + "- 收到追问的回答后，继续完成任务即可，不需要再加前缀\n"
                    + "- 收到追问回答后，只针对当前追问的任务继续处理，不要与之前的其他任务混淆\n"
                    + "- 如果群聊历史中存在多个不同的任务，务必根据追问上下文区分，只处理当前任务\n";
        }
        return "## Multi-turn Interaction Guidance\n\n"
                + "You MUST follow up to clarify requirements in these situations — do NOT assume or skip:\n\n"
                + "### When You Must Follow Up\n"
                + "1. **Missing key parameters**: The task requires specific parameters the user hasn't provided "
                + "(e.g., booking a room without specifying floor or time)\n"
                + "2. **Vague or broad requests**: The request is too broad or unclear — executing directly "
                + "may miss the user's intent (e.g., \"write a report\", \"do some research\", \"organize this\")\n"
                + "3. **Ambiguous interpretation**: The request could be understood in multiple ways, "
                + "leading to very different outcomes\n"
                + "4. **Need confirmation**: You need the principal (the person you represent) to confirm "
                + "or authorize\n\n"
                + "### Group Follow-up\n"
                + "If the missing information can be provided by someone in the group chat, "
                + "prefix your reply with `[群聊追问@Username]`:\n"
                + "- Example: `[群聊追问@张三] Which floor meeting room do you need?`\n"
                + "- The system will automatically @mention the user and track their reply\n\n"
                + "If the sender can provide the missing information themselves, "
                + "prefix your reply with `[群聊追问]` (without @):\n"
                + "- Example: `[群聊追问] What is the meeting topic?`\n"
                + "- The system will automatically track the sender's reply\n\n"
                + "### DM Follow-up\n"
                + "If you need the principal (the person you represent) to confirm or authorize, "
                + "prefix your reply with `[私聊追问]`:\n"
                + "- Example: `[私聊追问] 张三 wants to book a meeting room, do you confirm?`\n"
                + "- The system will automatically DM the principal and send a brief acknowledgment in the group\n\n"
                + "### Notes\n"
                + "- When the request is vague, you **MUST follow up** — do NOT guess the user's intent "
                + "and execute, or you'll likely waste effort\n"
                + "- When following up, provide specific options or directional hints to help the user "
                + "reply quickly (e.g., \"Direction A or Direction B?\" rather than \"What do you want?\")\n"
                + "- The follow-up prefix must be at the very beginning of your reply\n"
                + "- After receiving the answer, continue completing the task without any prefix\n"
                + "- After receiving the answer, only process the current task from the follow-up, "
                + "do not mix with previous tasks\n"
                + "- If the group chat history contains multiple different tasks, distinguish them based "
                + "on the follow-up context and only handle the current one\n";
    }
}
