/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * FEAT-031 §4 live demo: assemble Studio IR and call a real OpenAI-compatible LLM.
 *
 * <p>Secrets ({@code LLM_API_KEY}) are read from process env or a local {@code .env} file — never
 * written to logs or committed files.
 *
 * @since 0.1.1
 */
public final class StudioDslIrRuntimeDemo {
    private static final Logger LOG = Logger.getLogger(StudioDslIrRuntimeDemo.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String PLACEHOLDER_MODEL = "__LLM_MODEL__";

    /**
     * Creates a new StudioDslIrRuntimeDemo instance.
     */
    private StudioDslIrRuntimeDemo() {
        throw new AssertionError("no StudioDslIrRuntimeDemo instances");
    }

    /**
     * Application entry point.
     *
     * @param args String[] value
     * @throws Exception if operation fails
     */
    public static void main(String[] args) throws Exception {
        Cli cli = Cli.parse(args);
        if (cli.helpRequested) {
            Cli.printHelp();
            return;
        }
        if (cli.parseError != null) {
            if (LOG.isLoggable(Level.WARNING)) {
                LOG.warning(cli.parseError);
            }
            Cli.printHelp();
            throw new IllegalArgumentException(cli.parseError);
        }
        // Questioner / KB / ConversationVals default path require a unified Redis client.
        StudioDslRedisAccess.install(new DemoMemoryRedisClient());
        loadDotEnv(Path.of(System.getProperty("user.dir", ".")).resolve(".env"));
        // Session KV store must be wired explicitly since 825c5e42a: standalone demo
        // process with a single invoke (no Redis host) installs the in-memory store,
        // same as the father-subworkflow demo.
        ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
        RunConfig cfg = resolveRunConfig(cli);
        if (cfg.apiKey().isBlank() || "your-api-key-here".equals(cfg.apiKey())) {
            if (LOG.isLoggable(Level.SEVERE)) {
                LOG.severe(
                        "Missing LLM_API_KEY. Copy .env.example → .env (gitignored) or export LLM_API_KEY.");
                LOG.severe("Do not paste keys into source files or commit them.");
            }
            throw new IllegalStateException("Missing LLM_API_KEY");
        }
        runDemo(cli, cfg);
    }

    /**
     * Assemble IR and invoke the workflow once.
     *
     * @param cli CLI options
     * @param cfg runtime credentials / query
     * @throws Exception if assemble or invoke fails
     */
    private static void runDemo(Cli cli, RunConfig cfg) throws Exception {
        Map<String, Object> ir = loadIr(cli);
        rewriteModelIdentity(ir, cfg.model(), cfg.provider());
        bakeQueryIntoPrompt(ir, cfg.query());
        IrModelMapping mapping = buildMapping(cfg, IrModelMapping.collectModelNames(ir));
        String workflowId =
                firstNonBlank(stringOr(ir.get("workflowId"), null), "studio-dsl-ir-runtime-demo");
        IrAssembleResult assembled =
                StudioIrSdk.loadResult(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId(workflowId)
                                .modelMapping(mapping)
                                .build());
        Map<String, Object> global = new LinkedHashMap<>();
        global.put(
                "llm_extra_configs",
                Map.of("model_map", assembled.modelMapping().toSessionModelMap()));
        WorkflowSession session =
                new WorkflowSession(
                        workflowId,
                        null,
                        "studio-dsl-demo-" + UUID.randomUUID(),
                        InMemoryState.create(null, global, null, null, null),
                        null);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(
                "userFields",
                Map.of("query", cfg.query(), "user", firstNonBlank(cli.user, "demo-user")));
        logRunStart(cfg);
        logRunResult(assembled.workflow().invoke(inputs, session, null));
    }

    /**
     * Build model mapping entries for collected IR model names.
     *
     * @param cfg run config
     * @param modelNames model names from IR
     * @return mapping
     */
    private static IrModelMapping buildMapping(RunConfig cfg, Set<String> modelNames) {
        Map<String, IrModelMapping.Entry> entries = new LinkedHashMap<>();
        for (String name : modelNames) {
            entries.put(
                    name,
                    new IrModelMapping.Entry(name, cfg.baseUrl(), cfg.apiKey(), cfg.provider()));
        }
        IrModelMapping mapping = new IrModelMapping(entries);
        mapping.requireResolved(modelNames);
        return mapping;
    }

    /**
     * Run config for the live demo.
     *
     * @param apiKey LLM API key
     * @param baseUrl LLM base URL
     * @param model model name
     * @param provider model provider
     * @param query user query
     */
    private record RunConfig(String apiKey, String baseUrl, String model, String provider, String query) {}

    /**
     * resolve run config.
     *
     * @param cli Cli value
     * @return RunConfig result
     */
    private static RunConfig resolveRunConfig(Cli cli) {
        return new RunConfig(
                firstNonBlank(System.getenv("LLM_API_KEY"), System.getProperty("LLM_API_KEY")),
                firstNonBlank(
                        System.getenv("LLM_BASE_URL"),
                        System.getProperty("LLM_BASE_URL"),
                        "https://open.bigmodel.cn/api/coding/paas/v4"),
                firstNonBlank(
                        cli.model,
                        System.getenv("LLM_MODEL"),
                        System.getProperty("LLM_MODEL"),
                        "glm-5.2"),
                firstNonBlank(
                        System.getenv("LLM_PROVIDER"),
                        System.getProperty("LLM_PROVIDER"),
                        "OpenAI"),
                firstNonBlank(
                        cli.query,
                        System.getenv("LLM_QUERY"),
                        System.getProperty("LLM_QUERY"),
                        "用一句话介绍你自己"));
    }

    /**
     * log run start.
     *
     * @param cfg RunConfig value
     */
    private static void logRunStart(RunConfig cfg) {
        LOG.log(Level.INFO, "=== studio-dsl-ir-runtime-demo (FEAT-031 §4) ===");
        LOG.log(Level.CONFIG, "baseUrl={0}", cfg.baseUrl());
        LOG.log(Level.CONFIG, "model={0} provider={1}", new Object[] {cfg.model(), cfg.provider()});
        LOG.log(Level.CONFIG, "apiKey={0}", maskSecret(cfg.apiKey()));
        LOG.log(Level.CONFIG, "query={0}", cfg.query());
        LOG.log(Level.INFO, "invoking...");
    }

    /**
     * log run result.
     *
     * @param output WorkflowOutput value
     * @throws IOException if operation fails
     */
    private static void logRunResult(WorkflowOutput output) throws IOException {
        LOG.log(Level.INFO, "state={0}", output.getState());
        if (LOG.isLoggable(Level.FINE)) {
            LOG.log(
                    Level.FINE,
                    "result={0}",
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(output.getResult()));
        }
    }

    private static Map<String, Object> loadIr(Cli cli) throws IOException {
        if (cli.bundleDir != null) {
            Path irFile = Path.of(cli.bundleDir).resolve(firstNonBlank(cli.irPath, "ir/demo_llm_flow_ir.json"));
            if (!Files.isRegularFile(irFile)) {
                throw new IOException("bundle IR not found: " + irFile + " (use --ir relative path under bundle)");
            }
            return MAPPER.readValue(Files.readAllBytes(irFile), MAP_TYPE);
        }
        if (cli.irPath != null) {
            return MAPPER.readValue(Files.readAllBytes(Path.of(cli.irPath)), MAP_TYPE);
        }
        try (InputStream in =
                StudioDslIrRuntimeDemo.class.getResourceAsStream("/ir/demo_llm_flow_ir.json")) {
            if (in == null) {
                throw new IOException("classpath /ir/demo_llm_flow_ir.json missing");
            }
            return MAPPER.readValue(in.readAllBytes(), MAP_TYPE);
        }
    }

    /**
     * bake query into prompt.
     *
     * @param ir Map<String, Object> value
     * @param query String value
     */
    @SuppressWarnings("unchecked")
    private static void bakeQueryIntoPrompt(Map<String, Object> ir, String query) {
        Object comps = ir.get("components");
        if (!(comps instanceof List<?> list)) {
            return;
        }
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> node = (Map<String, Object>) m;
            if (!"jiuwen.LLMComponent".equals(String.valueOf(node.get("type")))) {
                continue;
            }
            Object configsObj = node.get("configs");
            if (!(configsObj instanceof Map<?, ?> cfgRaw)) {
                continue;
            }
            Map<String, Object> cfg = (Map<String, Object>) cfgRaw;
            Object tc = cfg.get("templateContent");
            if (!(tc instanceof List<?> templates)) {
                continue;
            }
            List<Map<String, Object>> rewritten = new java.util.ArrayList<>();
            for (Object t : templates) {
                if (!(t instanceof Map<?, ?> tm)) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                tm.forEach((k, v) -> row.put(String.valueOf(k), v));
                if ("user".equals(String.valueOf(row.get("role")))) {
                    row.put("content", query);
                }
                rewritten.add(row);
            }
            cfg.put("templateContent", rewritten);
        }
    }

    /**
     * rewrite model identity.
     *
     * @param ir Map<String, Object> value
     * @param model String value
     * @param provider String value
     */
    @SuppressWarnings("unchecked")
    private static void rewriteModelIdentity(Map<String, Object> ir, String model, String provider) {
        Object comps = ir.get("components");
        if (!(comps instanceof List<?> list)) {
            return;
        }
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> m)) {
                continue;
            }
            Map<String, Object> node = (Map<String, Object>) m;
            Object configsObj = node.get("configs");
            if (!(configsObj instanceof Map<?, ?> cfgRaw)) {
                continue;
            }
            Map<String, Object> cfg = (Map<String, Object>) cfgRaw;
            rewriteModelNode(cfg.get("model"), model, provider);
            rewriteModelNode(cfg.get("modelConfig"), model, provider);
            rewriteModelNode(cfg.get("llm"), model, provider);
            rewriteModelNode(cfg.get("llmConfig"), model, provider);
            Object mn = cfg.get("modelName");
            if (mn != null && (PLACEHOLDER_MODEL.equals(String.valueOf(mn)) || !String.valueOf(mn).isBlank())) {
                // Always bind request modelName to env LLM_MODEL for live calls.
                cfg.put("modelName", model);
            }
        }
    }

    /**
     * rewrite model node.
     *
     * @param modelNode Object value
     * @param model String value
     * @param provider String value
     */
    @SuppressWarnings("unchecked")
    private static void rewriteModelNode(Object modelNode, String model, String provider) {
        if (!(modelNode instanceof Map<?, ?> map)) {
            return;
        }
        Map<String, Object> m = (Map<String, Object>) map;
        Object name = m.get("modelName");
        if (name == null) {
            name = m.get("model_name");
        }
        if (name == null
                || PLACEHOLDER_MODEL.equals(String.valueOf(name))
                || !String.valueOf(name).isBlank()) {
            m.put("modelName", model);
        }
        if (provider != null && !provider.isBlank()) {
            m.put("modelType", provider);
        }
    }

    /**
     * load dot env.
     *
     * @param envFile Path value
     */
    private static void loadDotEnv(Path envFile) {
        if (envFile == null || !Files.isRegularFile(envFile)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim();
                String value = trimmed.substring(eq + 1).trim();
                if ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (key.isEmpty()) {
                    continue;
                }
                String existing = System.getenv(key);
                if (existing != null && !existing.isBlank()) {
                    continue;
                }
                System.setProperty(key, value);
            }
        } catch (IOException e) {
            if (LOG.isLoggable(Level.WARNING)) {
                LOG.log(Level.WARNING, "cannot read " + envFile + ": " + e.getMessage(), e);
            }
        }
    }

    /**
     * mask secret.
     *
     * @param secret String value
     * @return String result
     */
    private static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "(empty)";
        }
        if (secret.length() <= 8) {
            return "****";
        }
        return secret.substring(0, 4) + "…" + secret.substring(secret.length() - 4);
    }

    /**
     * first non blank.
     *
     * @param values String... value
     * @return String result
     */
    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    /**
     * string or.
     *
     * @param o Object value
     * @param def String value
     * @return String result
     */
    private static String stringOr(Object o, String def) {
        if (o == null) {
            return def;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? def : s;
    }

    private static final class Cli {
        String query;
        String user;
        String model;
        String irPath;
        String bundleDir;
        boolean helpRequested;
        String parseError;

        static Cli parse(String[] args) {
            Cli c = new Cli();
            if (args == null) {
                return c;
            }
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if ("--help".equals(a) || "-h".equals(a)) {
                    c.helpRequested = true;
                    continue;
                }
                if ("--query".equals(a) && i + 1 < args.length) {
                    c.query = args[++i];
                    continue;
                }
                if ("--user".equals(a) && i + 1 < args.length) {
                    c.user = args[++i];
                    continue;
                }
                if ("--model".equals(a) && i + 1 < args.length) {
                    c.model = args[++i];
                    continue;
                }
                if ("--ir".equals(a) && i + 1 < args.length) {
                    c.irPath = args[++i];
                    continue;
                }
                if ("--bundle".equals(a) && i + 1 < args.length) {
                    c.bundleDir = args[++i];
                    continue;
                }
                if (a.startsWith("-")) {
                    c.parseError = "unknown arg: " + a;
                    continue;
                }
                if (c.query == null) {
                    c.query = a;
                }
            }
            return c;
        }

        private static void printHelp() {
            if (!LOG.isLoggable(Level.INFO)) {
                return;
            }
            String help =
                    """
                    Usage: StudioDslIrRuntimeDemo [--query TEXT] [--model NAME] [--ir PATH] [--bundle DIR]
                      Credentials: LLM_API_KEY / LLM_BASE_URL / LLM_MODEL / LLM_PROVIDER
                      Prefer local .env (from .env.example); never commit secrets.
                    """
                            .strip();
            LOG.info(String.join(System.lineSeparator(), help.lines().toList()));
        }
    }
}
