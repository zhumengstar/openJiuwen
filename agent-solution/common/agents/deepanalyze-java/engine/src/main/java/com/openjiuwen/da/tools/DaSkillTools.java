/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.orchestration.OutputArchive;
import com.openjiuwen.agents.orchestration.SkillSubAgents;
import com.openjiuwen.agents.reactrails.toolkit.DialogueSnapshotRail;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.singleagent.skills.Skill;
import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 本地技能工具族——对已注册技能的检索、调用与生命周期管理。
 *
 * <p>检索与调用面向进程内技能注册表（技能披露段落由宿主侧自动维护，本族
 * 不重造）；管理三件（创建/更新/删除）落本地技能目录并热刷新注册表，
 * 产出物为目录契约文件（含 frontmatter 名称/描述 + 指令正文）。</p>
 *
 * <p>调用模式与原版一致：sub_agent（缺省）起子 agent 执行，fork 另带父对话，inline 把技能指令
 * 交给模型就地遵循。</p>
 *
 * @since 0.1.3
 */
public final class DaSkillTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DaSkillTools() {
    }

    /**
     * 按关键词检索技能。
     */
    public static final class SkillSearchTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_search";

        private final SkillManager manager;

        /**
         * 构造工具。
         *
         * @param manager 技能注册表
         */
        public SkillSearchTool(final SkillManager manager) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Search registered skills by keyword (name and description); "
                            + "without query, list all. Returns name/description/status per skill "
                            + "with an invocation hint.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of("query", Map.of("type", "string",
                                    "description", "Keyword to filter by name/description (optional)"))))
                    .build());
            this.manager = manager;
        }

        /**
         * 执行检索：无关键词返回全部，有则按名称/描述包含过滤（大小写不敏感）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=total/skills/hint）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String query = ToolArgs.str(args.get("query")).toLowerCase(Locale.ROOT).trim();
            List<Map<String, Object>> skills = manager.getAll().stream()
                    .filter(skill -> query.isBlank()
                            || skill.getName().toLowerCase(Locale.ROOT).contains(query)
                            || skill.getDescription().toLowerCase(Locale.ROOT).contains(query))
                    .map(skill -> Map.<String, Object>of(
                            "name", skill.getName(),
                            "description", skill.getDescription(),
                            "isActive", true))
                    .toList();
            return ToolOutput.builder().success(true)
                    .data(Map.of("total", skills.size(), "skills", skills,
                            "hint", skills.isEmpty()
                                    ? "No skills found. Use skill_create to create a new skill."
                                    : "Use skill_invoke with the skill name to activate it."))
                    .build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 列出全部已注册技能。
     */
    public static final class ListSkillsTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "list_skills";

        private final SkillManager manager;

        /**
         * 构造工具。
         *
         * @param manager 技能注册表
         */
        public ListSkillsTool(final SkillManager manager) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("List all registered skills with name, description, and status. "
                            + "Invoke a specific skill with skill_invoke.")
                    .inputParams(Map.of("type", "object", "properties", Map.of()))
                    .build());
            this.manager = manager;
        }

        /**
         * 执行列举：按名称序返回全部技能。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=total/skills）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            List<Map<String, Object>> skills = manager.getAll().stream()
                    .sorted(Comparator.comparing(Skill::getName))
                    .map(skill -> Map.<String, Object>of(
                            "name", skill.getName(),
                            "description", skill.getDescription(),
                            "status", "active"))
                    .toList();
            return ToolOutput.builder().success(true)
                    .data(Map.of("total", skills.size(), "skills", skills))
                    .build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 技能子 agent 执行面（sub_agent / fork 模式；生产实现见 {@code DaWorkflowRunner.skillRunner}）。
     */
    @FunctionalInterface
    public interface SubAgentRunner {
        /**
         * 以子 agent 执行技能。
         *
         * @param guidance 技能指导段（追加在子 agent 基础提示词后）
         * @param declaredTools 技能声明的工具
         * @param task 子 agent 输入
         * @param archiveName 长输出落盘的文件名（不含扩展名）
         * @return 结果字段（output 等）；发起方被取消时为空
         */
        java.util.Optional<Map<String, Object>> run(String guidance, List<String> declaredTools, String task,
                String archiveName);
    }

    /**
     * 调用已注册技能。
     */
    public static final class SkillInvokeTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_invoke";

        /** 高成本技能的描述前缀标记（触发用户确认闸）。 */
        public static final String HIGH_COST_PREFIX = "[高成本/按需触发]";

        private static final List<String> MODES = List.of("inline", "fork", "sub_agent");

        private final SkillManager manager;

        private final SubAgentRunner subAgents;

        /**
         * 构造工具（无子 agent 执行面：只支持 inline）。
         *
         * @param manager 技能注册表
         */
        public SkillInvokeTool(final SkillManager manager) {
            this(manager, null);
        }

        /**
         * 构造工具。
         *
         * @param manager 技能注册表
         * @param subAgents 技能子 agent 执行面（null 时只支持 inline）
         */
        public SkillInvokeTool(final SkillManager manager, final SubAgentRunner subAgents) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Invoke a registered skill for a task. mode=sub_agent (default) runs the skill as an "
                            + "independent sub-agent guided by the skill and returns its result; fork does the same "
                            + "but also hands the sub-agent the recent conversation; inline loads the skill "
                            + "instructions into the current conversation for you to follow. High-cost skills "
                            + "(description prefix tag) first return a confirmation request; re-invoke with "
                            + "confirm=true only after the user agrees.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "skill_name", Map.of("type", "string",
                                            "description", "Skill name to invoke (alias: name)"),
                                    "input", Map.of("type", "string",
                                            "description", "Task description passed to the skill"),
                                    "mode", Map.of("type", "string", "enum", MODES,
                                            "description", "inline | fork | sub_agent (default sub_agent)"),
                                    "confirm", Map.of("type", "boolean",
                                            "description", "Set true to execute a high-cost skill after "
                                                    + "user confirmation (ignored for normal skills)")),
                            "required", List.of("skill_name", "input")))
                    .build());
            this.manager = manager;
            this.subAgents = subAgents;
        }

        /**
         * 执行调用：高成本技能未确认先返回确认请求；inline 把技能指令作为工具结果文本交给模型，
         * sub_agent / fork 起子 agent 执行并返回其结果。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String name = skillName(args);
            String input = ToolArgs.str(args.get("input"));
            String mode = ToolArgs.str(args.get("mode"));
            mode = mode.isBlank() ? (subAgents == null ? "inline" : "sub_agent") : mode;
            if (name.isBlank() || input.isBlank()) {
                return ToolArgs.fail("skill_name and input are required");
            }
            if (!MODES.contains(mode) || (subAgents == null && !"inline".equals(mode))) {
                return ToolArgs.fail("mode " + mode + " is not supported here; use " + (subAgents == null ? "inline"
                        : String.join(" | ", MODES)));
            }
            Optional<Skill> found = findSkill(manager, name);
            if (found.isEmpty()) {
                return ToolArgs.fail("Skill \"" + name
                        + "\" not found or inactive. Use list_skills to see available skills.");
            }
            Skill skill = found.get();
            boolean isConfirmed = args.get("confirm") instanceof Boolean b && b;
            if (skill.getDescription().startsWith(HIGH_COST_PREFIX) && !isConfirmed) {
                String clean = skill.getDescription().replace(HIGH_COST_PREFIX, "").split("⚠️")[0].trim();
                return ToolOutput.builder().success(true).data(Map.of("confirmationRequired", true,
                        "skillName", skill.getName(), "message", "技能 \"" + skill.getName() + "\" 是高成本操作。功能："
                                + clean + "。请先向用户确认是否执行；确认后携带 confirm=true 重新调用。")).build();
            }
            java.util.Optional<String> instructions = readSkillInstructions(skill);
            if (instructions.isEmpty()) {
                return ToolArgs.fail("skill content not readable for: " + name);
            }
            SkillSubAgents.SkillDoc doc = SkillSubAgents.parse(instructions.orElseThrow());
            if ("inline".equals(mode)) {
                return ToolOutput.builder().success(true).data(Map.of(
                        "content", SkillSubAgents.inlineText(skill.getName(), doc.body(), input),
                        "skill", Map.of("name", skill.getName(), "description", skill.getDescription()),
                        "input", input, "mode", mode)).build();
            }
            String task = "fork".equals(mode) ? SkillSubAgents.forkInput(input,
                    DialogueSnapshotRail.latest(DaSessionWorkspace.currentSessionId().orElse(null))) : input;
            java.util.Optional<Map<String, Object>> result = subAgents.run(SkillSubAgents.guidance(skill.getName(),
                    doc.body()), doc.declaredTools(), task, OutputArchive.safeSegment(skill.getName()) + "-"
                    + System.currentTimeMillis());
            if (result.isEmpty()) {
                return ToolArgs.fail("skill_invoke cancelled by user; the skill sub-agent stops before its next "
                        + "model call");
            }
            Map<String, Object> data = new java.util.LinkedHashMap<>(
                    Map.of("skillName", skill.getName(), "mode", mode));
            data.putAll(result.orElseThrow());
            return ToolOutput.builder().success(true).data(data).build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }

        /**
         * 技能名取值口径（技能调用入参与 skill_usage 遥测共用的唯一维护点）：skill_name 优先，
         * 空时退回 name。
         *
         * @param args 工具入参（已归一的 Map）
         * @return 技能名（两键皆缺或非字符串为空串）
         */
        public static String skillName(final Map<?, ?> args) {
            String name = ToolArgs.str(args.get("skill_name"));
            return name.isBlank() ? ToolArgs.str(args.get("name")) : name;
        }

        private static java.util.Optional<String> readSkillInstructions(final Skill skill) {
            Path file = skill.getDirectory().resolve("SKILL.md");
            if (!Files.isRegularFile(file)) {
                return java.util.Optional.empty();
            }
            try {
                return java.util.Optional.of(Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException ex) {
                return java.util.Optional.empty();
            }
        }
    }

    /**
     * 创建本地技能。
     */
    public static final class SkillCreateTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_create";

        /** 新建技能的名称规则（原版 skill-manage-tool.ts 同规则：字母开头，只用 ASCII 字母、数字、- 和 _）。 */
        static final String CREATE_NAME_PATTERN = "[a-zA-Z][a-zA-Z0-9_-]*";

        private final SkillManager manager;

        private final Path skillsRoot;

        /**
         * 构造工具。
         *
         * @param manager 技能注册表（创建后热刷新）
         * @param skillsRoot 本地技能目录（产出物落此）
         */
        public SkillCreateTool(final SkillManager manager, final Path skillsRoot) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Create a local skill from name, description, and prompt. "
                            + "Writes the skill directory contract file and hot-registers it; "
                            + "the skill is immediately invokable.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "name", Map.of("type", "string", "description",
                                            "Skill name: starts with an ASCII letter, then ASCII letters, digits, "
                                                    + "underscore and dash only (e.g. battery-data-check); Chinese "
                                                    + "names are not accepted - put the Chinese title at the start "
                                                    + "of description"),
                                    "description", Map.of("type", "string",
                                            "description", "One-line description (shown in listings)"),
                                    "prompt", Map.of("type", "string",
                                            "description", "Skill instructions body")),
                            "required", List.of("name", "description", "prompt")))
                    .build());
            this.manager = manager;
            this.skillsRoot = skillsRoot;
        }

        /**
         * 注定建不成的入参（缺字段、名称不合规则、同名已存在）：返回与执行时相同的报错。权限钩子在确认前调用，
         * 免得先弹确认、允许后才报“已存在”（与 tool_create 同样做法）。
         *
         * @param args 工具入参
         * @return 报错文字；能建时为空
         */
        public Optional<String> precheck(final Map<String, Object> args) {
            String name = ToolArgs.str(args.get("name"));
            String description = ToolArgs.str(args.get("description"));
            String prompt = ToolArgs.str(args.get("prompt"));
            if (name.isBlank() || description.isBlank() || prompt.isBlank()) {
                return Optional.of("name, description, and prompt are required");
            }
            if (!name.matches(CREATE_NAME_PATTERN)) {
                return Optional.of("Skill name must start with an ASCII letter and contain only ASCII letters, digits, "
                        + "hyphens and underscores (Chinese names are not accepted). Use a name such as "
                        + "number-caliber-check and put the Chinese title at the start of description, "
                        + "e.g. \"数字口径核对：...\"");
            }
            if (findSkill(manager, name).isPresent()) {
                return Optional.of("skill already exists: " + name + " (use skill_update)");
            }
            return Optional.empty();
        }

        /**
         * 执行创建：同名已存在则拒绝；落盘后热注册。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=name/directory）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String name = ToolArgs.str(args.get("name"));
            String description = ToolArgs.str(args.get("description"));
            String prompt = ToolArgs.str(args.get("prompt"));
            Optional<String> problem = precheck(args);
            if (problem.isPresent()) {
                return ToolArgs.fail(problem.orElseThrow());
            }
            Path dir = skillsRoot.resolve(name);
            try {
                writeSkillFile(dir, name, description, prompt);
                manager.register(dir);
            } catch (IOException ex) {
                return ToolOutput.builder().success(false)
                        .error("write failed: " + ex.getMessage()).build();
            }
            return ToolOutput.builder().success(true)
                    .data(Map.of("name", name, "directory", dir.getFileName().toString()))
                    .build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 更新本地技能。
     */
    public static final class SkillUpdateTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_update";

        private final SkillManager manager;

        private final Path skillsRoot;

        /**
         * 构造工具。
         *
         * @param manager 技能注册表（更新后热刷新）
         * @param skillsRoot 本地技能目录
         */
        public SkillUpdateTool(final SkillManager manager, final Path skillsRoot) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Update an existing local skill's description and/or prompt, "
                            + "then hot-reload the registry. Only the provided fields change.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "name", Map.of("type", "string", "description", "Skill name"),
                                    "description", Map.of("type", "string",
                                            "description", "New description (optional)"),
                                    "prompt", Map.of("type", "string",
                                            "description", "New instructions body (optional)")),
                            "required", List.of("name")))
                    .build());
            this.manager = manager;
            this.skillsRoot = skillsRoot;
        }

        /**
         * 执行更新：技能不存在则拒绝；至少提供一个可更字段。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=name）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String name = ToolArgs.str(args.get("name"));
            String description = ToolArgs.str(args.get("description"));
            String prompt = ToolArgs.str(args.get("prompt"));
            if (name.isBlank()) {
                return ToolOutput.builder().success(false).error("name is required").build();
            }
            Optional<Skill> found = findSkill(manager, name);
            if (found.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("skill not found: " + name).build();
            }
            Skill existing = found.get();
            if (description.isBlank() && prompt.isBlank()) {
                return ToolOutput.builder().success(false)
                        .error("nothing to update: provide description or prompt").build();
            }
            Path dir = existing.getDirectory();
            String registered = existing.getName();
            try {
                writeSkillFile(dir, registered,
                        description.isBlank() ? existing.getDescription() : description,
                        prompt.isBlank() ? readBody(dir) : prompt);
                manager.unregister(registered);
                // 按 SKILL.md 头部的 name 重新登记：中文名技能的目录是安全化的名字，按目录名登记会丢掉原名
                manager.register(dir, false, true);
            } catch (IOException | IllegalArgumentException ex) {
                return ToolOutput.builder().success(false)
                        .error("write failed: " + ex.getMessage()).build();
            }
            return ToolOutput.builder().success(true).data(Map.of("name", registered)).build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 删除本地技能。
     */
    public static final class SkillDeleteTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_delete";

        private final SkillManager manager;

        private final Path skillsRoot;

        private final DaAgentSkillStore skillStore;

        /**
         * 构造工具。
         *
         * @param manager 技能注册表（删除后注销）
         * @param skillStore agent_skills 仓储（删除联动清 hub 行；可 null）
         * @param skillsRoot 本地技能目录（目录边界校验）
         */
        public SkillDeleteTool(final SkillManager manager, final Path skillsRoot,
                DaAgentSkillStore skillStore) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Delete a local skill: unregister it and remove its directory "
                            + "from the local skills root.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of("name", Map.of("type", "string",
                                    "description", "Skill name to delete")),
                            "required", List.of("name")))
                    .build());
            this.manager = manager;
            this.skillsRoot = skillsRoot;
            this.skillStore = skillStore;
        }

        /**
         * 执行删除：仅允许删除技能目录内的条目（注册表内其它来源只注销不删盘）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=name/deleted）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String name = ToolArgs.str(args.get("name"));
            if (name.isBlank()) {
                return ToolOutput.builder().success(false).error("name is required").build();
            }
            Optional<Skill> found = findSkill(manager, name);
            if (found.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("skill not found: " + name).build();
            }
            Skill existing = found.get();
            Path dir = existing.getDirectory().normalize();
            boolean onDiskRemoved = false;
            if (dir.startsWith(skillsRoot.normalize())) {
                try {
                    deleteRecursively(dir);
                    onDiskRemoved = true;
                } catch (IOException ex) {
                    return ToolOutput.builder().success(false)
                            .error("delete failed: " + ex.getMessage()).build();
                }
            }
            manager.unregister(existing.getName());
            deleteHubRow(existing.getName());
            return ToolOutput.builder().success(true)
                    .data(Map.of("name", existing.getName(), "directoryRemoved", onDiskRemoved))
                    .build();
        }

        private void deleteHubRow(final String name) {
            // FEAT-069 §3.5：本地删除同步清 (name,'hub') 行——防对账周期用
            // 空壳行复活目录；缺席（数据面未启用）静默跳过
            if (skillStore == null) {
                return;
            }
            try {
                skillStore.deleteHubRow(name);
            } catch (org.springframework.dao.DataAccessException ex) {
                org.slf4j.LoggerFactory.getLogger(SkillDeleteTool.class)
                        .warn("agent_skills hub-row delete failed: {}", ex.getMessage());
            }
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 按名找技能：先按登记名（物化技能已改用行原名登记，见
     * {@link com.openjiuwen.da.skill.DaSkillMaterializer#adoptOriginalNames}），再按目录名——模型可能还拿着旧的
     * 安全化名字（如 {@code ____-2adbc83b}）；原名登记没成功时，按原名算出的安全化目录名也能找到。
     *
     * @param manager 技能注册表
     * @param name 技能名（原名、登记名或目录名）
     * @return 技能；找不到为 Optional.empty()
     */
    static Optional<Skill> findSkill(final SkillManager manager, final String name) {
        Skill registered = manager.get(name);
        if (registered != null) {
            return Optional.of(registered);
        }
        String safeDir = com.openjiuwen.da.skill.DaSkillMaterializer.safeName(name);
        for (Skill skill : manager.getAll()) {
            Path dir = skill.getDirectory();
            String dirName = dir == null || dir.getFileName() == null ? "" : dir.getFileName().toString();
            if (dirName.equals(name) || dirName.equals(safeDir)) {
                return Optional.of(skill);
            }
        }
        return Optional.empty();
    }

    private static void writeSkillFile(final Path dir, final String name,
            final String description, final String body) throws IOException {
        Files.createDirectories(dir);
        // 名字只含 ASCII 字母、数字、- 和 _ 时照旧不加引号；中文等其余名字加引号（JSON 字符串即 YAML 双引号标量）
        String yamlName = name.matches("[a-zA-Z0-9_-]+") ? name : JSON.writeValueAsString(name);
        Files.writeString(dir.resolve("SKILL.md"),
                "---\nname: " + yamlName + "\ndescription: "
                        + JSON.writeValueAsString(description.replace('\n', ' ')) + "\n---\n\n"
                        + body + "\n",
                StandardCharsets.UTF_8);
    }

    private static String readBody(final Path dir) throws IOException {
        String content = Files.readString(dir.resolve("SKILL.md"), StandardCharsets.UTF_8);
        int end = content.indexOf("---\n", 4);
        return end >= 0 ? content.substring(end + 4).trim() : content.trim();
    }

    private static void deleteRecursively(final Path dir) throws IOException {
        try (var paths = Files.walk(dir)) {
            List<Path> toDelete = paths.sorted(Comparator.reverseOrder()).toList();
            for (Path path : toDelete) {
                Files.deleteIfExists(path);
            }
        }
    }
}
