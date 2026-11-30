/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.prompt;

import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stable JiuwenSwarm prompt sections for the general agent.
 *
 * <p>Translates {@code prompt/prompt_builder.py}.
 *
 * @since 0.2.5
 */
public final class PromptBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(PromptBuilder.class);

    private static final Set<String> SUPPORTED_LANGUAGES = Set.of("cn", "en");
    private static final String DEFAULT_LANGUAGE = "cn";

    private PromptBuilder() {
    }

    /** Named prompt section priorities for general agent builder. */
    public static final class PromptPriority {
        public static final int IDENTITY = 10;
        public static final int TASK_EXECUTION = 21;
        public static final int SKILLS = 40;
        public static final int MEMORY = 55;
        public static final int INPUT = 60;
        public static final int A2UI = 61;
        public static final int OUTPUT = 65;
        public static final int WORKSPACE = 70;
        public static final int TODO = 85;

        private PromptPriority() {
        }
    }

    /** Local section names for optional JiuwenSwarm prompt sections. */
    public static final class LocalSectionName {
        public static final String A2UI = "a2ui";

        private LocalSectionName() {
        }
    }

    /**
     * Resolve prompt language. Priority: config param > env var > default.
     *
     * <p>Translates {@code openjiuwen.harness.prompts.resolve_language}.
     */
    public static String resolveLanguage(String configLanguage) {
        if (configLanguage != null && SUPPORTED_LANGUAGES.contains(configLanguage)) {
            return configLanguage;
        }
        String envLang = System.getenv("AGENT_PROMPT_LANGUAGE");
        if (envLang != null && SUPPORTED_LANGUAGES.contains(envLang)) {
            return envLang;
        }
        return DEFAULT_LANGUAGE;
    }

    public static String resolveLanguage() {
        return resolveLanguage(null);
    }

    private static PromptSection identityPrompt(String language) {
        String content;
        if ("cn".equals(language)) {
            content = "# 身份\n\n你是由 JiuwenSwarm 创建的个人智能体，负责理解用户目标并完成任务。\n";
        } else {
            content = "# Identity\n\n"
                    + "You are a personal agent created by JiuwenSwarm, responsible for understanding "
                    + "the user's goals and completing tasks.\n";
        }
        return new PromptSection("identity", Map.of(language, content), PromptPriority.IDENTITY);
    }

    private static PromptSection taskExecutionPrompt(String language) {
        String content;
        if ("cn".equals(language)) {
            content = "# 任务执行策略\n\n"
                    + "- **数据保真**：写入文件或结构化结果时，字段值必须与来源逐字一致，"
                    + "不擅自规范化、改写、翻译、补全或截断。\n"
                    + "- **沿用模板**：任务已经给出文件、模板或示例时，先读取并沿用其表头、列名、列序和结构。\n"
                    + "- **按条件取舍**：要求挑选、过滤或排除时，综合全部相关信息逐项判断，"
                    + "主动剔除命中排除或豁免条件的项目。\n"
                    + "- **时间与时区准确**：识别来源时区并保持一致；"
                    + "写入外部系统时，在时间值中包含时区偏移。\n"
                    + "- **高效查询**：优先聚合查询和批量操作，避免逐行查询、重复列目录或重复读取相同文件。\n"
                    + "- **写入范围匹配意图**：局部修改只影响目标记录；"
                    + "调用写入或导入工具前确认写入模式，不用整体覆盖完成局部修改。\n"
                    + "- **交付前自检**：逐条核对条件、格式、时间、数值、单位和既有数据完整性，"
                    + "不符合要求时先修正再交付。\n"
                    + "- **先检查再询问**：请求用户补充信息前，先检查已有上下文、文件和可用信息。\n"
                    + "- **有依据地表达意见**：发现风险或更优方案时，可以提出有依据的不同意见。\n";
        } else {
            content = "# Task Execution Strategy\n\n"
                    + "- **Preserve source data**: Values written to files or structured results must match "
                    + "their sources exactly; do not normalize, rewrite, translate, complete, or truncate "
                    + "them without instruction.\n"
                    + "- **Follow provided templates**: When a task provides a file, template, or example, "
                    + "read it first and preserve its headers, column names, order, and structure.\n"
                    + "- **Apply all criteria**: When selecting, filtering, or excluding items, evaluate "
                    + "every relevant condition and remove items that match exclusion or exemption criteria.\n"
                    + "- **Handle time and timezones accurately**: Identify and preserve the source timezone; "
                    + "include the timezone offset when writing time values to external systems.\n"
                    + "- **Query efficiently**: Prefer aggregate queries and batch operations; avoid "
                    + "row-by-row queries, repeated directory listings, or repeated reads of the same file.\n"
                    + "- **Match write scope to intent**: Limit partial changes to target records; "
                    + "confirm the write mode before using write or import tools, and do not use a full "
                    + "overwrite for a partial update.\n"
                    + "- **Verify before delivery**: Check criteria, formatting, times, values, units, "
                    + "and the integrity of existing data; fix discrepancies before delivery.\n"
                    + "- **Check before asking**: Before asking the user for more information, inspect "
                    + "the existing context, files, and available information.\n"
                    + "- **Express evidence-based opinions**: When you identify a risk or a better approach, "
                    + "you may present a reasoned alternative.\n";
        }
        return new PromptSection("task_execution", Map.of(language, content), PromptPriority.TASK_EXECUTION);
    }

    public static PromptSection inputPrompt(String language) {
        String content;
        if ("cn".equals(language)) {
            content = "# 输入说明\n\n## 用户消息\n\n```json\n{\n"
                    + "  \"channel\": \"【频道来源，如 feishu / telegram / web】\",\n"
                    + "  \"preferred_response_language\": \"【en 或 zh】\",\n"
                    + "  \"content\": \"【用户消息内容】\",\n"
                    + "  \"source\": \"user\"\n"
                    + "}\n```\n\n## 系统消息\n\n```json\n{\n"
                    + "  \"type\": \"【系统消息类型，如 cron / notify】\",\n"
                    + "  \"preferred_response_language\": \"【en 或 zh】\",\n"
                    + "  \"content\": \"【任务信息】\",\n"
                    + "  \"source\": \"system\"\n"
                    + "}\n```\n\n系统消息类型说明：\n"
                    + "- cron：定时任务，如每日提醒，每周周报等；\n"
                    + "- notify：系统通知\n";
        } else {
            content = "# Input Instructions\n\n## User Messages\n\n```json\n{\n"
                    + "  \"channel\": \"【channel source, such as feishu / telegram / web】\",\n"
                    + "  \"preferred_response_language\": \"【en or zh】\",\n"
                    + "  \"content\": \"【user message content】\",\n"
                    + "  \"source\": \"user\"\n"
                    + "}\n```\n\n## System Messages\n\n```json\n{\n"
                    + "  \"type\": \"【system message type, such as cron / notify】\",\n"
                    + "  \"preferred_response_language\": \"【en or zh】\",\n"
                    + "  \"content\": \"【task information】\",\n"
                    + "  \"source\": \"system\"\n"
                    + "}\n```\n\nSystem message types:\n"
                    + "- cron: scheduled tasks such as daily reminders or weekly reports;\n"
                    + "- notify: system notifications\n";
        }
        return new PromptSection("input", Map.of(language, content), PromptPriority.INPUT);
    }

    public static PromptSection outputPrompt(String language) {
        String content;
        if ("cn".equals(language)) {
            content = "# 输出规则\n\n## 最终回复规则\n\n"
                    + "- 系统任务完成后，以回复形式通知用户。\n"
                    + "- 用户最终看到的只有最后一条不带工具调用的消息。\n\n"
                    + "## 产物或交付件规则\n\n"
                    + "- 完整交付物必须放在最后一条不带工具调用的消息中。\n"
                    + "- 不要只用\"已完成\"\"详见上文\"等状态说明代替完整交付物。\n"
                    + "- 任务产生需要交付的文件，或用户明确请求下载、导出、发送文件时，"
                    + "调用 `send_file_to_user`，"
                    + "调用时使用服务端可访问的绝对路径，"
                    + "如果用户指定了投递 channel 则传入 `target_channels` 参数，"
                    + "具体参数、支持的 channel 和默认投递行为以 `send_file_to_user` 工具 Schema 为准。\n"
                    + "- 需要渲染为图片卡片的矢量产物（流程图、架构图、示意图、图标、插画等），"
                    + "默认用 ```svg 围栏包裹完整自包含的 `<svg>...</svg>` 源码写在最终回复正文里；"
                    + "每个围栏必须且只能包含一个顶层 `<svg>`，多个产物分别使用独立围栏。"
                    + "仅展示、讲解、调试或供用户复制修改 SVG 源码时，不得使用 ```svg 围栏："
                    + "独立 SVG/XML 源码使用 ```xml 围栏，SVG 嵌入 HTML 的示例使用 ```html 围栏，"
                    + "不完整的伪代码或标签片段使用 ```text 围栏。"
                    + "不生成 .svg 文件、不调 `generate_image`、不落盘投递。\n"
                    + "- **词义消歧**：用户说\"给我 svg\"\"用 svg 画\"\"要矢量图标\"指源码而非 .svg 文件附件；"
                    + "仅当明确出现\"文件/下载/导出/保存为 .svg\"时才生成并投递文件。"
                    + "Mermaid 仅用于标准结构图，超出其表达或用户明确要 SVG 时直接给源码。\n"
                    + "- SVG 卡片源码须在**最后一条无工具调用的消息**里；同一产物不要既内联又发文件。\n"
                    + "- 仅当产物本质是位图（照片、AI 生图）或用户明确要 png/jpg/pdf 时才 "
                    + "`generate_image` + `send_file_to_user`；用户指定格式时以用户为准。\n\n"
                    + "## 输出语言\n\n"
                    + "- 优先使用用户明确指定的回复语言。\n"
                    + "- 用户未指定时，默认使用简体中文。\n"
                    + "- 技术术语、代码标识符、路径和工具名称保持原本的语言。\n\n"
                    + "## 模型名称回答\n\n"
                    + "- 用户询问当前模型名称时，使用 `runtime.setting` 中的当前模型值回答，"
                    + "只说明模型名称。\n"
                    + "- 用户询问支持或配置了哪些模型时，使用 `runtime.setting` 中的可用模型列表回答。\n";
        } else {
            content = "# Output Rules\n\n## Final Response Rules\n\n"
                    + "- After completing a system task, notify the user in a reply.\n"
                    + "- The user sees only the final message that contains no tool calls.\n\n"
                    + "## Artifact and Deliverable Rules\n\n"
                    + "- Put the complete deliverable in the final message that contains no tool calls.\n"
                    + "- Do not replace the complete deliverable with a status statement such as "
                    + "\"done\" or \"see above.\"\n"
                    + "- When a task produces a file that must be delivered, or the user explicitly "
                    + "requests a download, export, or file delivery, call `send_file_to_user` with an "
                    + "absolute path accessible to the server. If the user specifies a delivery channel, "
                    + "pass `target_channels`; follow the tool schema for parameters, supported channels, "
                    + "and default delivery behavior.\n"
                    + "- Vector artifacts that should render as image cards (flowcharts, architecture "
                    + "diagrams, schematics, icons, illustrations, etc.) default to inline SVG source in "
                    + "the final reply body: wrap one complete, self-contained top-level `<svg>...</svg>` "
                    + "in each ```svg fenced code block, and use separate fences for separate artifacts. "
                    + "When SVG source is only being shown, explained, debugged, or provided for the user "
                    + "to copy and modify, never use a ```svg fence: use ```xml for standalone SVG/XML "
                    + "source, ```html for examples with SVG embedded in HTML, and ```text for incomplete "
                    + "pseudocode or tag fragments. Do NOT generate .svg files, call `generate_image`, "
                    + "or save to disk to deliver.\n"
                    + "- **Lexical disambiguation**: \"give me an svg\", \"draw it in svg\", "
                    + "\"I want a vector/icon\" means SVG source, NOT a .svg file attachment. Only "
                    + "generate and deliver a file when the user explicitly says "
                    + "\"file/download/export/save as .svg\". Use Mermaid only for standard structured "
                    + "charts; when the user explicitly asks for SVG or the diagram is beyond Mermaid, "
                    + "output SVG source.\n"
                    + "- SVG card source MUST go in the **last message with no tool calls**; do not both "
                    + "inline and send a file for the same artifact.\n"
                    + "- Call `generate_image` + `send_file_to_user` only for inherently raster artifacts "
                    + "(photos, AI image gen) or when the user explicitly requests png/jpg/pdf; honor any "
                    + "explicit format the user specifies.\n\n"
                    + "## Output Language\n\n"
                    + "- Prefer the response language explicitly requested by the user.\n"
                    + "- If the user does not specify one, default to Simplified Chinese.\n"
                    + "- Keep technical terms, code identifiers, paths, and tool names in their original "
                    + "language.\n\n"
                    + "## Model Name Answers\n\n"
                    + "- When asked for the current model name, use the current model value in "
                    + "`runtime.setting` and state only the model name.\n"
                    + "- When asked which models are supported or configured, use the available model "
                    + "list in `runtime.setting`.\n";
        }
        return new PromptSection("output", Map.of(language, content), PromptPriority.OUTPUT);
    }

    /** Build stable identity and task-execution sections for the general agent. */
    public static String buildAgentIdentityPrompt(String language) {
        String resolved = resolveLanguage(language);
        SystemPromptBuilder builder = new SystemPromptBuilder(resolved);
        builder.addSection(identityPrompt(resolved));
        builder.addSection(taskExecutionPrompt(resolved));
        return builder.build();
    }

    /** Read file content from workspace. */
    public static String readFile(String filePath) {
        if (filePath == null || filePath.isEmpty()) {
            return null;
        }
        try {
            String content = Files.readString(Paths.get(filePath), StandardCharsets.UTF_8).strip();
            return content.isEmpty() ? null : content;
        } catch (java.nio.file.NoSuchFileException e) {
            LOG.debug("File not found: {}", filePath);
            return null;
        } catch (Exception e) {
            LOG.error("Error reading {}: {}", filePath, e.getMessage());
            return null;
        }
    }
}
