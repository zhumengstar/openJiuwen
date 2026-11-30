/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 以子 Agent 方式执行技能的公共部分（对齐原版 skill_invoke 的 sub_agent / fork / inline 三种模式）。
 *
 * <p>原版的技能本质是“带自定义提示词和工具集的子 Agent”：子 Agent 的系统提示词 = 基础提示词 +
 * 技能指导段，工具 = 技能声明的工具；fork 另外继承父对话；inline 把技能正文作为指令放进当前对话。
 * 本类负责解析 SKILL.md（YAML frontmatter + 正文）、拼技能指导段、算出可用工具、渲染 fork 的父对话。</p>
 *
 * @since 0.1.3
 */
public final class SkillSubAgents {
    /** fork 继承的父对话条数上限。 */
    static final int FORK_MAX_MESSAGES = 20;

    /** fork 继承的单条消息字数上限。 */
    static final int FORK_MAX_MESSAGE_CHARS = 2000;

    /** fork 继承的父对话总字数上限。 */
    static final int FORK_MAX_TOTAL_CHARS = 12000;

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private SkillSubAgents() {
    }

    /**
     * 解析后的 SKILL.md。
     *
     * @param frontmatter frontmatter 字段（无或解析失败时为空）
     * @param body 正文（不含 frontmatter）
     */
    public record SkillDoc(Map<String, Object> frontmatter, String body) {
        /**
         * 技能声明的工具：{@code allowed-tools}（标准格式）或 {@code tools}（DA 格式），列表或逗号 / 空格分隔的字符串。
         *
         * @return 工具名（未声明时为空）
         */
        public List<String> declaredTools() {
            Object raw = frontmatter.containsKey("allowed-tools") ? frontmatter.get("allowed-tools")
                    : frontmatter.get("tools");
            Set<String> tools = new LinkedHashSet<>();
            if (raw instanceof List<?> list) {
                list.forEach(item -> addNames(tools, String.valueOf(item)));
            } else if (raw != null) {
                addNames(tools, String.valueOf(raw));
            } else {
                return List.of();
            }
            return List.copyOf(tools);
        }

        private static void addNames(final Set<String> tools, final String text) {
            Arrays.stream(text.split("[,\\s]+")).map(String::trim).filter(name -> !name.isEmpty())
                    .forEach(tools::add);
        }
    }

    /**
     * 解析 SKILL.md。
     *
     * @param skillMd SKILL.md 全文
     * @return frontmatter 与正文
     */
    public static SkillDoc parse(final String skillMd) {
        String text = skillMd == null ? "" : skillMd.replace("\r\n", "\n");
        if (!text.startsWith("---\n")) {
            return new SkillDoc(Map.of(), text.strip());
        }
        int end = text.indexOf("\n---", 4);
        if (end < 0) {
            return new SkillDoc(Map.of(), text.strip());
        }
        Map<String, Object> frontmatter;
        try {
            frontmatter = YAML.readValue(text.substring(4, end), new TypeReference<Map<String, Object>>() {
            });
        } catch (IOException ex) {
            frontmatter = null;
        }
        int bodyStart = text.indexOf('\n', end + 4);
        String body = bodyStart < 0 ? "" : text.substring(bodyStart + 1);
        return new SkillDoc(frontmatter == null ? Map.of() : frontmatter, body.strip());
    }

    /**
     * 子 Agent 可用的工具：技能未声明或声明了 {@code *} 时用宿主允许的全部；否则取声明与允许的交集。
     *
     * @param declared 技能声明的工具
     * @param allowed 宿主允许子 Agent 使用的工具
     * @return 可用工具（保持声明顺序）
     */
    public static List<String> toolsFor(final List<String> declared, final List<String> allowed) {
        if (declared == null || declared.isEmpty() || declared.contains("*")) {
            return List.copyOf(allowed);
        }
        return declared.stream().filter(allowed::contains).toList();
    }

    /**
     * 技能声明了、但子 Agent 拿不到的工具（写文件、执行命令等不对子 Agent 开放）。
     *
     * @param declared 技能声明的工具
     * @param allowed 宿主允许子 Agent 使用的工具
     * @return 拿不到的工具
     */
    public static List<String> unavailableTools(final List<String> declared, final List<String> allowed) {
        if (declared == null) {
            return List.of();
        }
        return declared.stream().filter(name -> !"*".equals(name) && !allowed.contains(name)).toList();
    }

    /**
     * 技能指导段：追加在子 Agent 基础提示词之后（不替换基础提示词）。
     *
     * @param skillName 技能名
     * @param body 技能正文
     * @return 指导段文本
     */
    public static String guidance(final String skillName, final String body) {
        return "# 技能指导（Skill Guidance）\n\n以下是当前激活的技能「" + skillName
                + "」提供的专门指导，在上述通用能力基础上遵循：\n\n" + body;
    }

    /**
     * inline 模式交给模型的指令文本。
     *
     * @param skillName 技能名
     * @param body 技能正文
     * @param task 任务描述
     * @return 指令文本
     */
    public static String inlineText(final String skillName, final String body, final String task) {
        return "技能「" + skillName + "」已作为内联指令加载，请在当前对话中按以下技能指令完成任务。\n\n"
                + "<skill name=\"" + skillName + "\">\n" + body + "\n</skill>\n\nTask: " + task;
    }

    /**
     * fork 模式交给子 Agent 的输入：父对话（最近若干条用户 / 助手消息）+ 任务。
     *
     * @param task 任务描述
     * @param history 父对话（旧在前）
     * @return 子 Agent 输入
     */
    public static String forkInput(final String task, final List<BaseMessage> history) {
        List<String> lines = new ArrayList<>();
        int total = 0;
        List<BaseMessage> source = history == null ? List.of() : history;
        for (int i = source.size() - 1; i >= 0 && lines.size() < FORK_MAX_MESSAGES; i--) {
            BaseMessage message = source.get(i);
            String text = message.getContentAsString();
            if (text == null || text.isBlank()) {
                continue;
            }
            String clipped = text.length() > FORK_MAX_MESSAGE_CHARS
                    ? text.substring(0, FORK_MAX_MESSAGE_CHARS) + "…" : text;
            if (total + clipped.length() > FORK_MAX_TOTAL_CHARS && !lines.isEmpty()) {
                break;
            }
            total += clipped.length();
            lines.add(0, ("assistant".equals(message.getRole()) ? "助手：" : "用户：") + clipped);
        }
        if (lines.isEmpty()) {
            return task;
        }
        return "[父对话（最近 " + lines.size() + " 条）]\n" + String.join("\n\n", lines) + "\n\n---\n\n[任务]\n" + task;
    }
}
