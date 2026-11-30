/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.prompt.ShellEnvironmentPrompt;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * RuntimePromptRail — Inject dynamic time/runtime info per model call.
 *
 * <p>Translates {@code rails/runtime_prompt_rail.py::RuntimePromptRail}.
 *
 * <p>Time and runtime state (model, mode, language, etc.) are injected fresh on
 * every model call by reading the per-session {@code runtime_state.yaml}, so the
 * LLM always sees the current values without needing to call any tool.
 *
 * <p>The Python original also routes the runtime-setting, git-status and
 * directory-boundary sections through a {@code prompt_attachment_manager}
 * ({@code PromptAttachmentKind}). That manager does not exist in the Java
 * agent-core yet, so the corresponding upsert/clear calls are stubbed (they log a
 * warning and skip). The core behaviour — injecting the runtime state, shell
 * environment and directory-boundary sections through {@link SystemPromptBuilder}
 * — is fully translated and works without the attachment manager.
 *
 * @since 0.2.5
 */
public class RuntimePromptRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(RuntimePromptRail.class);

    /** High priority — ensures this rail runs before others. */
    private static final int PRIORITY = 5;

    private static final Set<String> CODE_MODES =
            new HashSet<>(Arrays.asList("code", "code.normal", "code.plan"));

    // Section names managed by this rail.
    private static final String SECTION_TIME = "time";
    private static final String SECTION_MODEL_ANSWER_POLICY = "runtime.model_answer_policy";
    private static final String SECTION_LANGUAGE_OUTPUT = "language_output";
    private static final String SECTION_ENV = "env";
    private static final String SECTION_DIRECTORY_BOUNDARIES = "directory_boundaries";
    private static final String SECTION_TUI_PROJECT_POLICY = "tui_current_project_policy";
    private static final String SECTION_TRUSTED_DIRS = "trusted_dirs_policy";

    // Attachment-section names (stubbed until the attachment manager exists).
    private static final String ATTACHMENT_RUNTIME_SETTING = "runtime.setting";
    private static final String ATTACHMENT_GIT_STATUS = "git_status";

    // Mutable per-request configuration state.
    private Object agent;
    private SystemPromptBuilder systemPromptBuilder;
    private Object attachmentManager;
    private String language = "cn";
    private String channel = "web";
    private List<String> trustedDirs;
    private String cwd;
    private String projectDir;
    private String workspaceDir;
    private String modelName = "";
    private String mode = "";
    private String sessionId;
    private boolean forceEnglish = false;

    public RuntimePromptRail() {
        this("cn", "web");
    }

    public RuntimePromptRail(String language, String channel) {
        this(language, channel, 8);
    }

    public RuntimePromptRail(String language, String channel, int timezoneOffset) {
        // timezoneOffset is accepted for API parity with the Python constructor;
        // time injection is handled by a separate TimePromptRail in the Java port,
        // so it is intentionally unused here.
        this.language = language;
        this.channel = channel;
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    @Override
    public int priority() {
        return PRIORITY;
    }

    /** Grab a reference to the agent's {@code systemPromptBuilder} via reflection. */
    @Override
    public void init(Object agent) {
        this.agent = agent;
        this.systemPromptBuilder = resolveField(agent, "systemPromptBuilder");
        this.attachmentManager = resolveField(agent, "promptAttachmentManager");
    }

    /** Remove injected sections and release references. */
    @Override
    public void uninit(Object agent) {
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection(SECTION_TIME);
            systemPromptBuilder.removeSection(SECTION_MODEL_ANSWER_POLICY);
            systemPromptBuilder.removeSection(SECTION_LANGUAGE_OUTPUT);
            systemPromptBuilder.removeSection(SECTION_ENV);
            systemPromptBuilder.removeSection(SECTION_DIRECTORY_BOUNDARIES);
            systemPromptBuilder.removeSection(SECTION_TUI_PROJECT_POLICY);
            systemPromptBuilder.removeSection(SECTION_TRUSTED_DIRS);
        }
        this.agent = null;
        this.systemPromptBuilder = null;
        this.attachmentManager = null;
    }

    // ── Per-request setters ─────────────────────────────────────────────

    /** Per-request language update. */
    public void setLanguage(String language) {
        this.language = language;
    }

    /** Per-request channel update. */
    public void setChannel(String channel) {
        this.channel = channel;
    }

    /** Per-request trusted-directory list update. */
    public void setTrustedDirs(List<String> trustedDirs) {
        this.trustedDirs = trustedDirs;
    }

    /**
     * Per-request stable project identity, dynamic cwd and own workspace.
     *
     * @param cwd          working directory the shell runs in and relative paths resolve against
     * @param projectDir   project root, when the request is bound to one
     * @param workspaceDir this agent's own workspace (artifacts, memory, skills view).
     *                      Team members each have their own; falls back to the process-wide
     *                      agent workspace when unset.
     */
    public void setRuntimePaths(String cwd, String projectDir, String workspaceDir) {
        this.cwd = stripOrBlank(cwd);
        this.projectDir = stripOrBlank(projectDir);
        this.workspaceDir = stripOrBlank(workspaceDir);
    }

    /** Per-request model-name update, used as a fallback when file read fails. */
    public void setModelName(String modelName) {
        this.modelName = modelName != null ? modelName : "";
    }

    /** Per-request run-mode update, used as a fallback when file read fails. */
    public void setMode(String mode) {
        this.mode = mode != null ? mode : "";
    }

    /** Per-request session-id update, used to read per-session runtime_state files. */
    public void setSessionId(String sessionId) {
        this.sessionId = stripOrBlank(sessionId);
    }

    /** Force English for runtime scaffolding in code mode. */
    public void setForceEnglish(boolean force) {
        this.forceEnglish = force;
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private static String stripOrBlank(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /** Return normalized existing directories, preserving order. */
    static List<String> existingDirs(List<String> paths) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (paths == null) {
            return result;
        }
        for (String item : paths) {
            if (!(item instanceof String) || item.strip().isEmpty()) {
                continue;
            }
            Path path = resolveAbsolute(item.strip());
            String key = normalizeCase(path.toString());
            if (seen.contains(key) || !Files.isDirectory(path)) {
                continue;
            }
            seen.add(key);
            result.add(path.toString());
        }
        return result;
    }

    static String existingDir(String path) {
        if (path == null || path.strip().isEmpty()) {
            return null;
        }
        Path resolved = resolveAbsolute(path.strip());
        return Files.isDirectory(resolved) ? resolved.toString() : null;
    }

    static boolean samePath(String left, String right) {
        return normalizeCase(resolveAbsolute(left).toString())
                .equals(normalizeCase(resolveAbsolute(right).toString()));
    }

    /**
     * Read configured model names from {@code config.yaml} as a runtime fallback.
     */
    static List<String> configuredModelNames() {
        try {
            List<String> names = Config.getModelNames();
            List<String> result = new ArrayList<>();
            for (String name : names) {
                String trimmed = name == null ? "" : name.strip();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return result;
        } catch (Exception exc) {
            LOG.debug("Failed to read configured model names: {}", exc.toString());
            return new ArrayList<>();
        }
    }

    /**
     * Resolve the live agent mode for code requests by reading the DeepAgent
     * session state. Non-code modes are returned unchanged.
     */
    @SuppressWarnings("unchecked")
    private String resolveCurrentMode(AgentCallbackContext ctx, String configuredMode) {
        if (!CODE_MODES.contains(configuredMode)) {
            return configuredMode;
        }
        Object agentObj = this.agent != null ? this.agent : ctx.getAgent();
        Object session = ctx.getSession();
        if (agentObj == null || session == null) {
            return configuredMode;
        }
        Object state;
        try {
            var method = agentObj.getClass().getDeclaredMethod("loadState", session.getClass());
            method.setAccessible(true);
            state = method.invoke(agentObj, session);
        } catch (Exception e) {
            LOG.debug("[RuntimePromptRail] agent has no loadState(Session): {}", e.toString());
            return configuredMode;
        }
        if (state == null) {
            return configuredMode;
        }
        Object planState;
        try {
            var field = state.getClass().getDeclaredField("planMode");
            field.setAccessible(true);
            planState = field.get(state);
        } catch (Exception e) {
            LOG.debug("[RuntimePromptRail] Failed to resolve live agent mode: {}", e.toString());
            return configuredMode;
        }
        String planMode;
        if (planState instanceof Map<?, ?> m) {
            Object value = ((Map<String, Object>) m).get("mode");
            planMode = value == null ? "" : String.valueOf(value);
        } else if (planState != null) {
            try {
                var field = planState.getClass().getDeclaredField("mode");
                field.setAccessible(true);
                Object value = field.get(planState);
                planMode = value == null ? "" : String.valueOf(value);
            } catch (Exception e) {
                LOG.debug("[RuntimePromptRail] Failed to read plan mode: {}", e.toString());
                return configuredMode;
            }
        } else {
            return configuredMode;
        }
        String normalized = planMode.strip().toLowerCase(Locale.ROOT);
        if ("plan".equals(normalized)) {
            return "code.plan";
        }
        if ("normal".equals(normalized) || "auto".equals(normalized)) {
            return "code.normal";
        }
        return configuredMode;
    }

    // ── Main hook ───────────────────────────────────────────────────────

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (systemPromptBuilder == null) {
            return;
        }

        for (String name : new String[]{
                SECTION_TIME,
                SECTION_MODEL_ANSWER_POLICY,
                SECTION_LANGUAGE_OUTPUT,
                SECTION_ENV,
                SECTION_TUI_PROJECT_POLICY,
                SECTION_TRUSTED_DIRS}) {
            systemPromptBuilder.removeSection(name);
        }

        // ── runtime ──
        Map<String, Object> runtimeState = new LinkedHashMap<>();
        Path statePath = Paths.getRuntimeStatePath(sessionId);
        try {
            String text = Files.readString(statePath);
            if (!text.isBlank()) {
                Yaml yaml = new Yaml();
                Object loaded = yaml.load(text);
                if (loaded instanceof Map<?, ?> m) {
                    runtimeState = toStringObjectMap(m);
                }
            }
        } catch (IOException e) {
            // FileNotFoundError — missing runtime_state file is a normal condition; pass through.
            LOG.debug("runtime_state file not found at {}: {}", statePath, e.getMessage());
        } catch (Exception e) {
            LOG.warn("Failed to read runtime state file {}: {}", statePath, e.getMessage());
        }

        List<String> configuredModels = new ArrayList<>();
        Object rawAvailableModels = runtimeState.get("available_models");
        List<String> availableModels = new ArrayList<>();
        if (rawAvailableModels instanceof List<?> list) {
            for (Object item : list) {
                String trimmed = String.valueOf(item).strip();
                if (!trimmed.isEmpty()) {
                    availableModels.add(trimmed);
                }
            }
        }
        Object runtimeModel = runtimeState.get("model");
        if (availableModels.isEmpty() || runtimeModel == null
                || String.valueOf(runtimeModel).isEmpty()) {
            configuredModels = configuredModelNames();
        }
        if (availableModels.isEmpty()) {
            availableModels = configuredModels;
        }
        String fallbackModel = !configuredModels.isEmpty() ? configuredModels.get(0) : "";

        String model = String.valueOf(
                runtimeModel != null && !String.valueOf(runtimeModel).isEmpty()
                        ? runtimeModel
                        : (!modelName.isEmpty() ? modelName
                                : (!fallbackModel.isEmpty() ? fallbackModel : "unknown"))).strip();
        String availableModelsStr = !availableModels.isEmpty()
                ? String.join(", ", availableModels) : model;
        String configuredMode = String.valueOf(
                runtimeState.get("mode") != null && !String.valueOf(runtimeState.get("mode")).isEmpty()
                        ? runtimeState.get("mode")
                        : (!mode.isEmpty() ? mode : "unknown")).strip();
        String resolvedMode = resolveCurrentMode(ctx, configuredMode);
        String languageVal = String.valueOf(
                (language != null && !language.isEmpty())
                        ? language
                        : (runtimeState.get("language") != null
                                ? runtimeState.get("language") : "unknown")).strip();
        Object runtimeChannel = runtimeState.get("channel");
        String channelVal = String.valueOf(
                runtimeChannel != null && !String.valueOf(runtimeChannel).isEmpty()
                        ? runtimeChannel
                        : (!channel.isEmpty() ? channel : "unknown")).strip();

        String runtimeContent;
        if (!forceEnglish && "cn".equals(language)) {
            runtimeContent = "# 运行时状态\n\n"
                    + "- 当前模型：" + model + "\n"
                    + "- 可用模型：" + availableModelsStr + "\n"
                    + "- 当前模式：" + resolvedMode + "\n"
                    + "- 当前语言：" + languageVal + "\n"
                    + "- 当前渠道：" + channelVal;
        } else {
            runtimeContent = "# Runtime State\n\n"
                    + "- Current model: " + model + "\n"
                    + "- Available models: " + availableModelsStr + "\n"
                    + "- Current mode: " + resolvedMode + "\n"
                    + "- Current language: " + languageVal + "\n"
                    + "- Current channel: " + channelVal;
        }
        clearPromptAttachment(ctx, ATTACHMENT_RUNTIME_SETTING);
        upsertPromptAttachment(ctx, ATTACHMENT_RUNTIME_SETTING, runtimeContent, 95);

        // ── Platform, shell, encoding, time-query and channel rules ──
        String osType = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String shellPath = System.getenv("SHELL");
        if (shellPath == null) {
            shellPath = "";
        }
        String shellName;
        if (osType.startsWith("win")) {
            // Windows normally has no SHELL variable. Prefer the actual
            // PowerShell executable so the prompt does not report unknown.
            String pwsh = which("pwsh");
            if (pwsh == null) {
                pwsh = which("powershell");
            }
            shellPath = pwsh != null ? pwsh : "";
            shellName = !shellPath.isEmpty() ? "PowerShell" : "unknown";
        } else {
            shellName = !shellPath.isEmpty()
                    ? java.nio.file.Paths.get(shellPath).getFileName().toString() : "unknown";
        }
        String osVersion = System.getProperty("os.name", "") + " "
                + System.getProperty("os.version", "");
        String envLanguage = (!forceEnglish && "cn".equals(language)) ? "cn" : "en";
        String shellEnvPrompt = ShellEnvironmentPrompt.buildShellEnvironmentPrompt(envLanguage, osType);

        String envContent;
        if (!forceEnglish && "cn".equals(language)) {
            envContent = "# 运行环境\n\n"
                    + "## 平台与 Shell\n\n"
                    + "- 当前运行平台：`" + osType + "`\n"
                    + "- OS 版本：" + osVersion + "\n"
                    + "- Shell：" + shellName + "\n\n"
                    + shellEnvPrompt + "\n\n"
                    + "## 编码兼容性\n\n"
                    + "- 代码将在 GBK 控制台或仅支持 GBK 的工具中运行时，避免直接使用 GBK 无法编码的 Emoji 和特殊字符。\n"
                    + "- 必须使用这些字符时，选择明确支持 UTF-8 的执行工具或显式配置 UTF-8 编码。\n\n"
                    + "## 时间相关查询\n\n"
                    + "- 用户询问“最新、当前、今年、实时、近期”等信息并需要搜索时，搜索 query 应优先包含当前年份或日期。\n\n"
                    + "## 当前渠道\n\n"
                    + "- 当前渠道：`" + channelVal + "`";
        } else {
            envContent = "# Runtime Environment\n\n"
                    + "## Platform and Shell\n\n"
                    + "- Current platform: `" + osType + "`\n"
                    + "- OS version: " + osVersion + "\n"
                    + "- Shell: " + shellName + "\n\n"
                    + shellEnvPrompt + "\n\n"
                    + "## Encoding Compatibility\n\n"
                    + "- When code will run in a GBK console or a tool that supports only GBK, avoid Emoji and "
                    + "special characters that GBK cannot encode.\n"
                    + "- If those characters are required, use a tool that explicitly supports UTF-8 or "
                    + "configure UTF-8 encoding.\n\n"
                    + "## Time-sensitive Queries\n\n"
                    + "- When the user asks for the latest, current, this year's, real-time, or recent information "
                    + "and search is needed, prefer including the current year or date in the query.\n\n"
                    + "## Current Channel\n\n"
                    + "- Current channel: `" + channelVal + "`";
        }

        systemPromptBuilder.addSection(new PromptSection(
                SECTION_ENV, Map.of("cn", envContent, "en", envContent), 89));

        // ── Git status section ──
        String gitBranch = String.valueOf(runtimeState.get("git_branch") == null
                ? "" : runtimeState.get("git_branch")).strip();
        if (!gitBranch.isEmpty() && !"N/A".equals(gitBranch)) {
            String gitMainBranch = String.valueOf(runtimeState.get("git_main_branch") == null
                    ? "" : runtimeState.get("git_main_branch")).strip();
            String gitStatusText = String.valueOf(runtimeState.get("git_status") == null
                    ? "" : runtimeState.get("git_status")).strip();
            String gitRecentCommits = String.valueOf(runtimeState.get("git_recent_commits") == null
                    ? "" : runtimeState.get("git_recent_commits")).strip();
            String gitUser = String.valueOf(runtimeState.get("git_user") == null
                    ? "" : runtimeState.get("git_user")).strip();

            List<String> gitLines = new ArrayList<>();
            gitLines.add("This is the git status at the start of the conversation. "
                    + "Note that this status is a snapshot in time, and will not update during the conversation. "
                    + "Run git yourself when you need the current state — for example before staging or "
                    + "committing, or after anything may have changed the working tree.");
            gitLines.add("Current branch: " + gitBranch);
            if (!gitMainBranch.isEmpty()) {
                gitLines.add("Main branch (you will usually use this for PRs): " + gitMainBranch);
            }
            if (!gitUser.isEmpty()) {
                gitLines.add("Git user: " + gitUser);
            }
            gitLines.add("Status:\n" + (gitStatusText.isEmpty() ? "(clean)" : gitStatusText));
            gitLines.add("Recent commits:\n" + (gitRecentCommits.isEmpty() ? "(none)" : gitRecentCommits));

            String gitContent = String.join("\n\n", gitLines);
            upsertPromptAttachment(ctx, ATTACHMENT_GIT_STATUS, gitContent, 87);
        } else {
            clearPromptAttachment(ctx, ATTACHMENT_GIT_STATUS);
        }

        // ── Channel: directory and file-operation boundaries ──
        // Remove both the consolidated section and legacy sections first so
        // switching away from TUI/Web cannot leave stale directory guidance.
        systemPromptBuilder.removeSection(SECTION_DIRECTORY_BOUNDARIES);
        systemPromptBuilder.removeSection(SECTION_TUI_PROJECT_POLICY);
        systemPromptBuilder.removeSection(SECTION_TRUSTED_DIRS);
        if ("tui".equals(channel) || "web".equals(channel) || "ws_client".equals(channel)) {
            // This agent's own workspace. Team members each own one; without
            // it (single-agent runs) the process-wide agent workspace is the
            // same directory anyway.
            String agentWorkspaceDir = existingDir(this.workspaceDir);
            if (agentWorkspaceDir == null) {
                agentWorkspaceDir = String.valueOf(Paths.getAgentWorkspaceDir());
            }
            String configDir = String.valueOf(
                    Paths.getUserWorkspaceDir().resolve("config"));
            String projectDirResolved = existingDir(this.projectDir);
            String runtimeCwd = existingDir(this.cwd);
            if (runtimeCwd == null) {
                runtimeCwd = projectDirResolved;
            }
            if (runtimeCwd == null) {
                runtimeCwd = agentWorkspaceDir;
            }
            boolean hasProject = projectDirResolved != null;
            // The prompt consistently calls the active path the project
            // directory. When no explicit project is bound, cwd is the
            // project directory shown to the model.
            String promptProjectDir = projectDirResolved != null ? projectDirResolved : runtimeCwd;

            String directoryContent;
            if (!forceEnglish && "cn".equals(language)) {
                String projectPath = hasProject ? projectDirResolved : runtimeCwd;
                directoryContent = "# 目录与文件操作边界\n\n"
                        + "## 项目目录\n\n"
                        + "### 项目目录说明\n\n"
                        + "- 项目目录是你当前的工作空间，"
                        + "当前项目目录是：`" + projectPath + "`\n\n"
                        + "### 项目目录规则\n\n"
                        + "- 用户任务中的相对路径必须相对于当前项目目录路径去解析。\n"
                        + "- Bash 未显式传入 `workdir` 时，默认在当前项目目录执行。\n"
                        + "- read_file、write_file、list_files 只接受当前工作空间的相对路径，例如 `game.js`、"
                        + "`tests/logic.test.js`；列根目录用 `.`，不要重复添加项目目录名。\n"
                        + "- 用户给出项目内绝对路径时，先转为相对路径；项目外路径不得借此绕过权限边界。\n"
                        + "- 新文件夹不一定是 Git 仓库；先检查，未初始化时仍可编辑和测试文件。"
                        + "仅在用户授权后初始化 Git，不要向父目录寻找仓库，也不要掩盖失败退出码。\n"
                        + "- 只有任务确实需要操作某个项目、且现有上下文无法确定项目位置时，才询问项目路径。\n"
                        + "- 用户明确指定保存位置时，优先使用用户指定位置；否则，项目代码、测试、配置、构建文件、项目文档、报告、导出文件、图片和数据文件等放在当前工作目录的合理位置。\n\n"
                        + "## JiuwenSwarm 内部目录\n\n"
                        + "- 智能体内部数据目录：`" + agentWorkspaceDir + "`\n"
                        + "- JiuwenSwarm 启动配置目录：`" + configDir + "`\n\n"
                        + "以下资源由 JiuwenSwarm 提供，路径相对于运行时给出的智能体内部数据目录：\n\n"
                        + "- `IDENTITY.md`：用户为智能体指定的身份信息。\n"
                        + "- `skills/`：当前已安装并启用的技能。\n"
                        + "- `todo/`：任务和待办状态。\n\n"
                        + "目录规则：\n\n"
                        + "- 智能体内部数据目录只保存智能体自身数据，不是用户项目目录。\n"
                        + "- 智能体身份、记忆、技能、待办和运行状态只能保存在对应的内部数据目录。\n"
                        + "- 技能执行产生的内部技能资产放在 `" + agentWorkspaceDir + "/skills/{skill_name}/`。\n"
                        + "- JiuwenSwarm 启动配置目录不得用于保存普通任务产物。\n"
                        + "- 用户任务中的 `config/`、`memory/`、`skills/`、`todo/` 或 `workspace/` 不自动映射到 JiuwenSwarm 内部目录。";
            } else {
                directoryContent = "# Directory and File-Operation Boundaries\n\n"
                        + "## Project Directory\n\n"
                        + "### Project Directory Description\n\n"
                        + "- The project directory is your current workspace; "
                        + "the current project directory is: `" + promptProjectDir + "`\n\n"
                        + "### Project Directory Rules\n\n"
                        + "- Resolve relative paths in user tasks against the current project directory.\n"
                        + "- When Bash is called without an explicit `workdir`, run it in the current project "
                        + "directory.\n"
                        + "- read_file, write_file and list_files accept workspace-relative paths only, such as "
                        + "`game.js` or `tests/logic.test.js`. List the root with `.`; do not repeat the project prefix.\n"
                        + "- Convert an absolute path inside the project to a relative path; never use this "
                        + "conversion to bypass permissions for paths outside the workspace.\n"
                        + "- A new folder is not necessarily a Git repository. Check first; files and tests work "
                        + "without Git. Initialize only with user authorization; do not search ancestor directories "
                        + "or hide a failing exit code.\n"
                        + "- Ask for a project path only when the task truly requires a project and its location "
                        + "cannot be determined from the existing context.\n"
                        + "- Prefer a user-specified save location. Otherwise, place project code, tests, "
                        + "configuration, build files, project documentation, reports, exports, images, and data "
                        + "files in an appropriate location under the current working directory.\n\n"
                        + "## JiuwenSwarm Internal Directories\n\n"
                        + "- Agent internal data directory: `" + agentWorkspaceDir + "`\n"
                        + "- JiuwenSwarm startup configuration directory: `" + configDir + "`\n\n"
                        + "The following resources are provided by JiuwenSwarm. Their paths are relative to the "
                        + "Agent internal data directory supplied at runtime:\n\n"
                        + "- `IDENTITY.md`: identity information assigned to the Agent by the user.\n"
                        + "- `skills/`: currently installed and enabled skills.\n"
                        + "- `todo/`: task and to-do state.\n\n"
                        + "Directory rules:\n\n"
                        + "- The Agent internal data directory stores only the Agent's own data; it is not a user "
                        + "project directory.\n"
                        + "- Agent identity, memory, skills, to-dos, and runtime state must be stored only in their "
                        + "corresponding internal data directories.\n"
                        + "- Internal skill assets produced by skill execution belong in "
                        + "`" + agentWorkspaceDir + "/skills/{skill_name}/`.\n"
                        + "- Do not use the JiuwenSwarm startup configuration directory for ordinary task deliverables.\n"
                        + "- `config/`, `memory/`, `skills/`, `todo/`, or `workspace/` in a user task do not "
                        + "automatically refer to JiuwenSwarm internal directories.";
            }
            systemPromptBuilder.addSection(new PromptSection(
                    SECTION_DIRECTORY_BOUNDARIES,
                    Map.of("cn", directoryContent, "en", directoryContent), 89));
        }
    }

    // ── Prompt attachment (stubbed until the manager exists) ───────────

    /**
     * Add (or replace) a prompt attachment section.
     *
     * <p>The Java agent-core does not yet ship {@code PromptAttachmentKind} nor a
     * {@code prompt_attachment_manager}; this is a stub that logs a warning and
     * skips. Once the manager is translated, route the call through
     * {@code attachmentManager.bindContext(ctx).addSection(...)}.
     */
    private void upsertPromptAttachment(
            AgentCallbackContext ctx, String section, String content, int priority) {
        if (attachmentManager == null) {
            LOG.warn("[RuntimePromptRail] prompt attachment manager unavailable; "
                    + "skip dynamic section={}", section);
            return;
        }
        // The Python original calls:
        //   writer = attachment_manager.bind_context(ctx)
        //   await writer.add_section(section, content, kind,
        //       "jiuwenswarm.runtime_prompt_rail", priority=priority,
        //       content_kind="text/markdown")
        // The manager API is not available in Java agent-core yet; keep this a no-op.
        LOG.debug("[RuntimePromptRail] upsert prompt attachment stubbed: section={}", section);
    }

    /**
     * Clear a prompt attachment section.
     *
     * <p>Stubbed — see {@link #upsertPromptAttachment}. The Python original calls
     * {@code attachment_manager.bind_context(ctx).clear_section(section)}.
     */
    private void clearPromptAttachment(AgentCallbackContext ctx, String section) {
        if (attachmentManager == null) {
            return;
        }
        LOG.debug("[RuntimePromptRail] clear prompt attachment stubbed: section={}", section);
    }

    // ── Reflection / path utilities ─────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static SystemPromptBuilder resolveField(Object agent, String fieldName) {
        if (agent == null) {
            return null;
        }
        try {
            var field = agent.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            Object value = field.get(agent);
            return value instanceof SystemPromptBuilder spb ? spb : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void resolveField(Object agent, String fieldName, java.util.function.Consumer<Object> sink) {
        if (agent == null) {
            return;
        }
        try {
            var field = agent.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            sink.accept(field.get(agent));
        } catch (Exception ignored) {
            // field not present
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toStringObjectMap(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : source.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static Path resolveAbsolute(String path) {
        String expanded = expandUser(path);
        return java.nio.file.Paths.get(expanded).toAbsolutePath().normalize();
    }

    /** Expand a leading {@code ~} to the user home directory. */
    private static String expandUser(String path) {
        if (path == null) {
            return "";
        }
        if (path.startsWith("~")) {
            String home = System.getProperty("user.home", "");
            if (path.equals("~")) {
                return home;
            }
            if (path.startsWith("~/") || path.startsWith("~\\")) {
                return home + path.substring(1);
            }
        }
        return path;
    }

    private static String normalizeCase(String path) {
        return path.toLowerCase(Locale.ROOT);
    }

    /**
     * Minimal {@code which} replacement — searches PATH for an executable.
     * Mirrors {@code shutil.which} and the {@link ShellEnvironmentPrompt#which}
     * helper (kept here so the rail is self-contained).
     */
    private static String which(String command) {
        if (command == null || command.isEmpty()) {
            return null;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) {
            return null;
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win");
        String pathSep = isWindows ? ";" : ":";
        Set<Path> seen = new LinkedHashSet<>();
        for (String dir : pathEnv.split(pathSep)) {
            if (dir.isBlank()) {
                continue;
            }
            Path dirPath = java.nio.file.Paths.get(dir);
            Path candidate = dirPath.resolve(command + (isWindows ? ".exe" : ""));
            if (Files.isExecutable(candidate) && seen.add(candidate)) {
                return candidate.toString();
            }
            Path bareCandidate = dirPath.resolve(command);
            if (Files.isExecutable(bareCandidate) && seen.add(bareCandidate)) {
                return bareCandidate.toString();
            }
        }
        return null;
    }
}
