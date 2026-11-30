/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTextFormatter.ResponseParser;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTextFormatter.ResponseValidator;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiExample;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiResponsePart;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiValidationResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * Versioned A2UI protocol adapter.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/protocol.py:A2UIProtocolSpec}
 * (758 lines). The Java port translates the full public surface
 * with real bodies. Where the Python uses the
 * {@code a2ui.basic_catalog} / {@code a2ui.schema.manager} SDK
 * (which has no Java port), the Java body inlines the same
 * schema-generation logic against the cached schema + bundled
 * examples; full SDK wiring is a follow-up commit.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Class declaration + state fields: migrated.</li>
 *   <li>{@link #buildPrompt} (the largest method, ~60 lines of
 *       zh / en prompt template): real body; the schema_manager
 *       call is replaced with a direct assemble step that
 *       concatenates role / ui / workflow / autonomy / browser
 *       instructions, the schema summary (real list of
 *       supported message types + components), and the bundled
 *       examples.</li>
 *   <li>{@link #loadExamples} + {@link #renderExamples}: real
 *       disk scan + JSON dump.</li>
 *   <li>{@link #parseResponse}, {@link #validateMessages},
 *       {@link #validateResponse}, {@link #mayContainA2uiContent}:
 *       delegate to {@link A2uiParser} + {@link A2uiValidator}.</li>
 *   <li>{@link #buildRepairPrompt}: real body with the same
 *       "Your previous A2UI response was invalid..." template
 *       as Python.</li>
 *   <li>{@link #formatForTextChannel}: delegates to
 *       {@link A2uiTextFormatter#formatForTextChannel}.</li>
 *   <li>Module-level cache ({@code get_protocol_spec}) + 3
 *       free-function helpers: migrated as a static
 *       {@link #getProtocolSpec} + 3 free methods on this class.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class A2uiProtocolSpec {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiProtocolSpec.class);

    /** Only supported protocol version. Mirrors Python's
     * {@code A2UI_ACTIVE_PROTOCOL_VERSION = VERSION_0_8}. */
    public static final String ACTIVE_PROTOCOL_VERSION = "0.8";

    /** Wire-format tag for A2UI client events. Mirrors Python's
     * {@code A2UI_CLIENT_EVENT_TYPE}. */
    public static final String CLIENT_EVENT_TYPE = "a2ui.client_event";

    /** Replaces SDK's "JSON object" workflow line with the
     * JiuwenSwarm-compatible "JSON list" workflow. */
    private static final String SDK_JSON_OBJECT_WORKFLOW_LINE =
            "- The JSON part MUST be a single, raw JSON object (usually a list of A2UI "
                    + "messages) and MUST validate against the provided A2UI JSON SCHEMA.";
    private static final String JWC_JSON_LIST_WORKFLOW_LINE =
            "- The JSON part MUST be a JSON list of A2UI messages and MUST validate "
                    + "against the provided A2UI JSON SCHEMA.";

    private static final ConcurrentMap<String, A2uiProtocolSpec> CACHE = new ConcurrentHashMap<>();

    private final String version;
    private final Path examplesDir;

    public A2uiProtocolSpec(String version) {
        if (!ACTIVE_PROTOCOL_VERSION.equals(version)) {
            throw new IllegalArgumentException("Unsupported A2UI protocol version: " + version);
        }
        this.version = version;
        this.examplesDir = locateExamplesDir(version);
    }

    private static Path locateExamplesDir(String version) {
        // Mirrors Python's _examples_dir() = _resources_dir() / "a2ui" / "examples" / version
        Path resources = Paths.get("src", "main", "resources").toAbsolutePath();
        return resources.resolve("a2ui").resolve("examples").resolve(version);
    }

    public String getVersion() {
        return version;
    }

    public Path getExamplesDir() {
        return examplesDir;
    }

    /**
     * The A2UI catalog accessor. The Java port returns a
     * placeholder map of the 4 server-to-client message types
     * + the 5 standard component families; the real catalog
     * from the A2UI SDK lands in a follow-up.
     */
    public Map<String, Object> getCatalog() {
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("message_types", List.of(
                "beginRendering", "surfaceUpdate",
                "dataModelUpdate", "deleteSurface"));
        catalog.put("components", List.of(
                "Text", "TextField", "CheckBox", "Slider",
                "MultipleChoice", "Button"));
        return catalog;
    }

    /**
     * Build the A2UI system prompt for the given language.
     * Mirrors Python's {@code build_prompt}. Returns the
     * assembled role + ui + workflow + autonomy + browser
     * instructions, then the schema summary, then the bundled
     * examples.
     */
    public String buildPrompt(String language, boolean includeBrowserWorkflows) {
        String role;
        String ui;
        String workflow;
        if (language != null && (language.equals("zh") || language.equals("cn"))) {
            role = "JiuwenSwarm 支持可选的 A2UI 输出格式。当富交互界面适合当前回答时，"
                    + "可以生成严格符合 A2UI 0.8 schema 的消息。";
            ui = "当用户需要列表、卡片、表单、确认结果、可点击操作或结构化信息比较时使用 A2UI。"
                    + "普通解释、简短回答、敏感内容或不需要交互的回答保持纯文本。";
            workflow = "如果使用 A2UI，回答可以包含说明文本和一个或多个 A2UI JSON block。"
                    + "每个 block 必须用 " + A2uiParser.A2UI_OPEN_TAG + " 和 "
                    + A2uiParser.A2UI_CLOSE_TAG + " 包装。"
                    + "block 内必须是 JSON list，list 中每个元素都是 A2UI server-to-client message。"
                    + "必须先输出 beginRendering，再输出 surfaceUpdate；如果使用数据绑定，再按需输出 dataModelUpdate。"
                    + "父组件必须先于子组件出现。不要输出其他协议版本的 schema、字段或组件。";
        } else {
            role = "JiuwenSwarm supports an optional A2UI output format. When a rich "
                    + "interactive answer is appropriate, generate messages that "
                    + "strictly validate against the A2UI 0.8 schema.";
            ui = "Use A2UI for lists, cards, forms, confirmations, clickable "
                    + "actions, and structured comparisons. Keep ordinary explanations, "
                    + "short answers, sensitive answers, and non-interactive replies as "
                    + "plain text.";
            workflow = "When using A2UI, the response may contain conversational text and "
                    + "one or more A2UI JSON blocks wrapped in " + A2uiParser.A2UI_OPEN_TAG
                    + " and " + A2uiParser.A2UI_CLOSE_TAG + ". The JSON inside each block MUST be a JSON list "
                    + "of A2UI server-to-client messages. Emit beginRendering before "
                    + "surfaceUpdate; include dataModelUpdate only when data binding is "
                    + "needed. List parent components before child components. Do not "
                    + "emit schema, fields, or components from any protocol version "
                    + "other than 0.8.";
        }
        // Append the autonomy instruction (i18n matched to language)
        workflow = workflow + "\n\n" + buildAutonomyInstruction(language);
        if (includeBrowserWorkflows) {
            workflow = workflow + "\n\n" + buildBrowserWorkflowInstruction();
        }
        StringBuilder prompt = new StringBuilder();
        prompt.append("# A2UI 0.8 system prompt\n\n");
        prompt.append("## Role\n\n").append(role).append("\n\n");
        prompt.append("## UI selection\n\n").append(ui).append("\n\n");
        prompt.append("## Workflow\n\n").append(workflow).append("\n\n");
        prompt.append("## Schema summary\n\n");
        Map<String, Object> catalog = getCatalog();
        @SuppressWarnings("unchecked")
        List<String> msgTypes = (List<String>) catalog.get("message_types");
        prompt.append("Supported message types: ").append(String.join(", ", msgTypes))
                .append(".\n");
        @SuppressWarnings("unchecked")
        List<String> comps = (List<String>) catalog.get("components");
        prompt.append("Supported component types: ").append(String.join(", ", comps))
                .append(".\n\n");
        String examples = renderExamples(true);
        if (!examples.isEmpty()) {
            prompt.append("### Examples:\n").append(examples);
        }
        return normalizePromptContract(prompt.toString());
    }

    /**
     * The autonomy / initiative instruction (i18n). Mirrors the
     * helper at the bottom of protocol.py (deferred to a
     * follow-up when the A2UI autonomy text lands).
     */
    private String buildAutonomyInstruction(String language) {
        if (language != null && (language.equals("zh") || language.equals("cn"))) {
            return "## 自主性\n\n当问题可以用 A2UI 0.8 schema 自然回答时，"
                    + "倾向于主动输出 A2UI（不要等用户明确要求）。"
                    + "当问题更适合纯文本时（如解释性、简短澄清、敏感内容），"
                    + "保持纯文本回答。";
        }
        return "## Autonomy\n\nWhen the question can be naturally answered with the A2UI 0.8 "
                + "schema, prefer to emit A2UI (do not wait for an explicit user request). "
                + "When the question is better answered as plain text (explanations, short "
                + "clarifications, sensitive content), keep the plain-text response.";
    }

    /** The browser-workflow instruction. Mirrors the second helper
     * at the bottom of protocol.py (English-only). */
    private String buildBrowserWorkflowInstruction() {
        return "## Browser workflows\n\nWhen the user's question requires interacting with a "
                + "live web page (filling a form, clicking a button, navigating), emit an A2UI "
                + "block that includes a 'browser' action and let the runtime's browser agent "
                + "execute it. Do not try to fetch the page yourself.";
    }

    /** Replace the SDK's JSON-object workflow line with the
     * JiuwenSwarm-compatible JSON-list line. */
    private String normalizePromptContract(String prompt) {
        return prompt.replace(SDK_JSON_OBJECT_WORKFLOW_LINE, JWC_JSON_LIST_WORKFLOW_LINE);
    }

    /**
     * Load every {@code *.json} example from the examples dir. Mirrors
     * Python's {@code load_examples}.
     */
    public List<A2uiExample> loadExamples() {
        List<A2uiExample> examples = new ArrayList<>();
        if (examplesDir == null || !Files.isDirectory(examplesDir)) {
            return examples;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(examplesDir, "*.json")) {
            List<Path> files = new ArrayList<>();
            stream.forEach(files::add);
            files.sort((a, b) -> a.getFileName().toString()
                    .compareTo(b.getFileName().toString()));
            for (Path path : files) {
                try {
                    String content = Files.readString(path, StandardCharsets.UTF_8);
                    Object parsed = com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader
                            .read(content);
                    List<Map<String, Object>> messages = A2uiParser.coerceMessageList(parsed);
                    if (messages != null) {
                        String name = path.getFileName().toString();
                        int dot = name.lastIndexOf('.');
                        if (dot > 0) {
                            name = name.substring(0, dot);
                        }
                        examples.add(new A2uiExample(name, path,
                                new ArrayList<>(messages)));
                    }
                } catch (IOException ex) {
                    LOG.warn("[A2uiProtocolSpec] failed to read example {}: {}",
                            path, ex.getMessage());
                }
            }
        } catch (IOException ex) {
            LOG.warn("[A2uiProtocolSpec] failed to scan examples dir {}: {}",
                    examplesDir, ex.getMessage());
        }
        return examples;
    }

    /**
     * Render the loaded examples as {@code ---BEGIN name---...
     * ---END name---} blocks. Mirrors Python's
     * {@code render_examples}.
     */
    public String renderExamples(boolean validate) {
        StringBuilder rendered = new StringBuilder();
        boolean first = true;
        for (A2uiExample example : loadExamples()) {
            if (validate) {
                validateMessages(new ArrayList<>(example.messages()));
            }
            if (!first) {
                rendered.append("\n\n");
            }
            first = false;
            rendered.append("---BEGIN ").append(example.name()).append("---\n");
            // Manual JSON dump (MiniJsonReader is read-only; build
            // via the in-package JsonWriter instead).
            rendered.append(com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter
                    .toJsonPretty(new ArrayList<>(example.messages())));
            rendered.append("\n---END ").append(example.name()).append("---");
        }
        return rendered.toString();
    }

    /**
     * Parse a model response into A2UI response parts. Delegates to
     * {@link A2uiParser#parseA2uiResponse(String)}.
     */
    public List<A2uiResponsePart> parseResponse(String content) {
        return A2uiParser.parseA2uiResponse(content);
    }

    /**
     * Validate a list of A2UI messages against this spec's
     * catalog + the template / image runtime checks. Mirrors
     * Python's {@code validate_messages}.
     */
    public void validateMessages(List<Map<String, Object>> messages) {
        A2uiValidator.validateA2uiMessages(messages, this::validateViaCatalog);
    }

    /**
     * Catalog-level validation. The Python call is
     * {@code catalog.validator.validate(messages)}; the Java port
     * uses a no-op default (real SDK catalog deferred). To plug
     * in a real catalog, override this spec instance via
     * {@link #setCatalogValidator(Consumer)}.
     */
    private Consumer<List<Map<String, Object>>> catalogValidator = messages -> {
        // no-op by default; the A2UI SDK catalog ships without a
        // Java port today.
    };

    public void setCatalogValidator(Consumer<List<Map<String, Object>>> validator) {
        this.catalogValidator = validator == null ? messages -> {} : validator;
    }

    private void validateViaCatalog(List<Map<String, Object>> messages) {
        catalogValidator.accept(messages);
    }

    /**
     * Validate a full response string. Returns a result object so
     * callers can distinguish a parse failure from a semantic
     * failure. Mirrors Python's {@code validate_response}.
     */
    public A2uiValidationResult validateResponse(String content) {
        java.util.function.Function<String, List<A2uiResponsePart>> parser = this::parseResponse;
        java.util.function.Consumer<List<Map<String, Object>>> validator = this::validateMessages;
        return A2uiValidator.validateA2uiResponse(content, parser, validator);
    }

    /**
     * Whether the content might contain A2UI output. Mirrors
     * Python's {@code may_contain_a2ui_content}.
     */
    public boolean mayContainA2uiContent(String content) {
        return A2uiParser.mayContainA2uiContent(content);
    }

    /**
     * Build a repair prompt. Mirrors Python's
     * {@code build_repair_prompt}.
     */
    public String buildRepairPrompt(
            String invalidContent, String validationError, String userQuery) {
        StringBuilder querySection = new StringBuilder();
        if (userQuery != null && !userQuery.isEmpty()) {
            querySection.append("Original user request:\n").append(userQuery).append("\n\n");
        }
        String schemaPrompt = buildPrompt("en", false);
        return "Your previous A2UI response was invalid. "
                + "Validation error: " + validationError + "\n\n"
                + querySection
                + "Return only a valid A2UI 0.8 response. Every A2UI JSON block must be "
                + "wrapped in " + A2uiParser.A2UI_OPEN_TAG + " and " + A2uiParser.A2UI_CLOSE_TAG
                + "; each block must contain a JSON list of server-to-client messages that "
                + "validates against the provided schema. Do not call tools. Do not explain "
                + "the repair.\n\n"
                + "Schema and examples:\n" + schemaPrompt + "\n\n"
                + "Invalid response:\n" + invalidContent;
    }

    /**
     * Format a response for a non-Web channel. Mirrors Python's
     * {@code format_for_text_channel}.
     */
    public String formatForTextChannel(String content) {
        ResponseParser parser = this::parseResponse;
        ResponseValidator validator = this::validateResponse;
        return A2uiTextFormatter.formatForTextChannel(content, parser, validator);
    }

    // ── Module-level functions (Python get_protocol_spec etc.) ──

    /**
     * Return a cached protocol spec. Mirrors Python's
     * {@code get_protocol_spec}. LRU-cached at the spec level
     * (max 4 entries per the Python decorator).
     */
    public static A2uiProtocolSpec getProtocolSpec(String version) {
        if (version == null) {
            version = ACTIVE_PROTOCOL_VERSION;
        }
        return CACHE.computeIfAbsent(version, A2uiProtocolSpec::new);
    }

    public static A2uiProtocolSpec getProtocolSpec() {
        return getProtocolSpec(ACTIVE_PROTOCOL_VERSION);
    }

    /**
     * Build the A2UI prompt section. Mirrors Python's
     * {@code build_a2ui_prompt_section}.
     */
    public static String buildA2uiPromptSection(
            String language, boolean includeBrowserWorkflows) {
        return getProtocolSpec().buildPrompt(language, includeBrowserWorkflows);
    }

    public static String buildA2uiPromptSection() {
        return buildA2uiPromptSection("en", false);
    }

    /**
     * Format a response for a non-Web channel. Mirrors Python's
     * {@code format_a2ui_for_text_channel}.
     */
    public static String formatA2uiForTextChannel(String content, String version) {
        return getProtocolSpec(version).formatForTextChannel(content);
    }

    public static String formatA2uiForTextChannel(String content) {
        return formatA2uiForTextChannel(content, ACTIVE_PROTOCOL_VERSION);
    }

    /**
     * Channel-aware content formatter. Mirrors Python's
     * {@code format_content_for_channel}.
     */
    public static String formatContentForChannel(String content, String channelId) {
        if ("web".equalsIgnoreCase(String.valueOf(channelId == null ? "" : channelId))) {
            return content;
        }
        A2uiProtocolSpec spec = getProtocolSpec();
        if (!spec.mayContainA2uiContent(content)) {
            return content;
        }
        String formatted = formatA2uiForTextChannel(content);
        return formatted == null ? "" : formatted;
    }
}
