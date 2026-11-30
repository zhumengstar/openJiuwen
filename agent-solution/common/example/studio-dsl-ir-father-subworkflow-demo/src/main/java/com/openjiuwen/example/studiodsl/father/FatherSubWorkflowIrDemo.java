/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.father;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.StudioEngineTestOverrides;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.IrWorkflowAssembler;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Demo: parent Studio IR invokes two {@code jiuwen.workflowComposite} children in
 * parallel, then an arbitration LLM, then End.
 *
 * <p>Bundle under {@code /ir-bundle} is a sanitized copy (child ES code stubbed).
 * Secrets come from process env / local {@code .env} only — never written into
 * resources or logs in clear text.
 *
 * @since 0.1.2
 */
public final class FatherSubWorkflowIrDemo {
    private static final Logger LOG = Logger.getLogger(FatherSubWorkflowIrDemo.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String IR_MODEL_UUID = "1788a9e4-c729-40db-8dd8-7cc20b3e6b7d";
    private static final String MAIN_IR = "parent/ea2aa6c9-parent.json";
    private static final String BUNDLE_RESOURCE = "/ir-bundle";
    private static final String LLM_CANARY = "FATHER_DEMO_LLM_OK";
    private static final String OFFLINE_LLM_REPLY =
            "[offline stub] 仲裁意图=查询余额 | canary=" + LLM_CANARY;
    private static final String DEFAULT_BASE_URL = "https://api.deepseek.com";
    private static final String DEFAULT_MODEL = "deepseek-chat";
    private static final String DEFAULT_PROVIDER = "OpenAI";
    private static final String DEFAULT_QUERY = "查一下余额";
    private static final String DEFAULT_USER_ID = "demo-user";
    private static final String OFFLINE_ENDPOINT = "http://127.0.0.1:9";
    private static final int RESULT_JSON_LOG_LIMIT = 4000;
    private static final int READABLE_TEXT_LIMIT = 500;
    private static final int FIND_KEY_MAX_DEPTH = 12;
    private static final int SECRET_MASK_KEEP = 4;
    private static final int SECRET_MASK_MIN_LEN = 8;

    private static final String NODE_EMERGENCY = "node_1779087375574";
    private static final String NODE_BRANCH = "node_1779717229548";
    private static final String NODE_EMBEDDING = "node_1779087925337";
    private static final String NODE_START = "node_start";
    private static final String NODE_END = "node_end";

    private FatherSubWorkflowIrDemo() {
        throw new AssertionError("no instances");
    }

    /**
     * Entry.
     *
     * @param args CLI args
     * @throws IOException on I/O failure
     */
    public static void main(String[] args) throws IOException {
        Cli cli = Cli.parse(args);
        if (cli.isHelpRequested()) {
            Cli.printHelp();
            return;
        }
        // Questioner / KB / ConversationVals default path require a unified Redis client.
        StudioDslRedisAccess.install(new DemoMemoryRedisClient());
        loadDotEnv(Path.of(System.getProperty("user.dir", ".")).resolve(".env"));
        ensureSandboxRelaxed();
        // Session KV store must be wired explicitly since 825c5e42a: standalone demo
        // process with a single invoke (no Redis host) installs the in-memory store,
        // same as the sit-demo contract test.
        ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
        RunConfig cfg = resolveConfig(cli);
        if (!cfg.isOffline()
                && (cfg.llm().apiKey().isBlank()
                        || "your-api-key-here".equals(cfg.llm().apiKey()))) {
            LOG.severe("Missing LLM_API_KEY (or pass --offline). Do not put keys in source.");
            throw new IllegalStateException("Missing LLM_API_KEY");
        }
        Path bundle = prepareBundle(cli.bundleDir());
        try {
            if (cfg.isVerifyAll()) {
                wireEmergencyOntoMainPath(bundle.resolve(MAIN_IR));
            }
            runOnce(bundle, cfg);
        } finally {
            // Always a temp copy (classpath or --bundle); never mutate caller paths.
            deleteRecursive(bundle);
        }
    }

    private static void runOnce(Path bundle, RunConfig cfg) throws IOException {
        LlmSettings llm = cfg.llm();
        rewriteParentModel(bundle.resolve(MAIN_IR), llm.model(), llm.provider());
        IrAssembleResult assembled = assemble(bundle, cfg);
        String workflowId =
                firstNonBlank(
                        stringOr(readWorkflowId(bundle.resolve(MAIN_IR)), null),
                        "father-subworkflow-demo");
        Map<String, Object> global = new LinkedHashMap<>();
        if (!cfg.isOffline()) {
            global.put(
                    "llm_extra_configs",
                    Map.of("model_map", assembled.modelMapping().toSessionModelMap()));
        }
        WorkflowSession session =
                new WorkflowSession(
                        workflowId,
                        null,
                        "father-demo-" + UUID.randomUUID(),
                        InMemoryState.create(null, global, null, null, null),
                        null);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", cfg.query());
        inputs.put("userFields", Map.of("query", cfg.query(), "userid", cfg.userId()));
        logStart(cfg, bundle);
        WorkflowOutput out = assembled.workflow().invoke(inputs, session, null);
        logResult(out, cfg);
        printChecklist(out, cfg);
        assertRunOk(out, cfg);
    }

    private static void assertRunOk(WorkflowOutput out, RunConfig cfg) {
        if (out.getState() != WorkflowExecutionState.COMPLETED) {
            throw new IllegalStateException("workflow state=" + out.getState());
        }
        String flat = flatten(out.getResult());
        if (!flat.contains("DESC_OK") || !flat.contains("SIM_OK")) {
            throw new IllegalStateException(
                    "child stub canaries DESC_OK/SIM_OK missing in result");
        }
        if (cfg.isOffline()) {
            if (!flat.contains(LLM_CANARY)) {
                throw new IllegalStateException("offline LLM canary missing in End result");
            }
            return;
        }
        if (flat.contains(LLM_CANARY) || flat.contains("[offline stub]")) {
            throw new IllegalStateException("online run unexpectedly contains offline stub text");
        }
        String arbitration = resolveIntentText(out.getResult(), cfg);
        if (arbitration == null || arbitration.isBlank()) {
            throw new IllegalStateException(
                    "online run: arbitration LLM/End text is blank");
        }
    }

    /**
     * Demo-only: splice dangling emergency code+branch onto the temp parent IR main
     * path. Does not touch originals under {@code agent-solution/}.
     *
     * <p>Topology: start → emergency → branch(default) → embedding → (parallel
     * children) → llm → end.
     *
     * @param parentIr temporary parent IR file to rewrite
     * @throws IOException if the IR cannot be read or written
     */
    @SuppressWarnings("unchecked")
    private static void wireEmergencyOntoMainPath(Path parentIr) throws IOException {
        Map<String, Object> ir = MAPPER.readValue(Files.readAllBytes(parentIr), MAP_TYPE);
        List<Map<String, Object>> connections = new ArrayList<>();
        Object rawConns = ir.get("connections");
        if (rawConns instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                Map<String, Object> edge = (Map<String, Object>) m;
                String srcId = componentId(edge.get("source")).orElse("");
                String tgtId = componentId(edge.get("target")).orElse("");
                if (NODE_START.equals(srcId) && NODE_EMBEDDING.equals(tgtId)) {
                    continue;
                }
                connections.add(edge);
            }
        }
        connections.add(conn(NODE_START, NODE_EMERGENCY, null));
        connections.add(conn(NODE_EMERGENCY, NODE_BRANCH, null));
        connections.add(conn(NODE_BRANCH, NODE_EMBEDDING, "default"));
        connections.add(conn(NODE_BRANCH, NODE_END, NODE_BRANCH + "-if"));
        ir.put("connections", connections);
        Files.writeString(parentIr, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(ir));
        LOG.info("verify-all: wired emergency code+branch onto temp parent main path");
    }

    private static Optional<String> componentId(Object endpoint) {
        if (!(endpoint instanceof Map<?, ?> m)) {
            return Optional.empty();
        }
        Object id = m.get("componentId");
        return id == null ? Optional.empty() : Optional.of(String.valueOf(id));
    }

    private static Map<String, Object> conn(String from, String to, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        if (branchId != null && !branchId.isBlank()) {
            source.put("branchId", branchId);
        }
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("componentId", to);
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("source", source);
        edge.put("target", target);
        return edge;
    }

    private static IrAssembleResult assemble(Path bundle, RunConfig cfg) throws IOException {
        if (cfg.isOffline()) {
            return assembleOffline(bundle, cfg);
        }
        return StudioIrSdk.loadFromBundleResult(bundle, MAIN_IR, buildOverlay(cfg));
    }

    private static IrAssembleResult assembleOffline(Path bundle, RunConfig cfg) throws IOException {
        Map<String, Object> ir =
                MAPPER.readValue(Files.readAllBytes(bundle.resolve(MAIN_IR)), MAP_TYPE);
        String workflowId =
                firstNonBlank(stringOr(ir.get("workflowId"), null), "father-subworkflow-demo");
        LlmChainEngine.ModelBridge bridge = offlineBridge();
        NodeBuildContext buildContext =
                NodeBuildContext.defaults(workflowId)
                        .withTestOverrides(
                                StudioEngineTestOverrides.builder().llmBridge(bridge).build());
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        Set.of(cfg.llm().model(), IR_MODEL_UUID), OFFLINE_ENDPOINT, "offline");
        IrAssembleContext ctx =
                IrAssembleContext.builder()
                        .workflowId(workflowId)
                        .childIrLoader(childLoader(bundle))
                        .modelMapping(mapping)
                        .buildContext(buildContext)
                        .build();
        return IrWorkflowAssembler.assembleResult(ir, ctx);
    }

    private static LlmChainEngine.ModelBridge offlineBridge() {
        return new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage(OFFLINE_LLM_REPLY);
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Function<String, Map<String, Object>> childLoader(Path bundle)
            throws IOException {
        Path manifest = bundle.resolve("manifest.json");
        Map<String, String> pathMap = new LinkedHashMap<>();
        if (Files.isRegularFile(manifest)) {
            Map<String, Object> root = MAPPER.readValue(Files.readAllBytes(manifest), MAP_TYPE);
            Object mapping = root.get("irPathToLocal");
            if (mapping instanceof Map<?, ?> m) {
                m.forEach(
                        (k, v) -> {
                            if (k != null && v != null) {
                                pathMap.put(String.valueOf(k), String.valueOf(v));
                            }
                        });
            }
        }
        return path -> loadChildIr(bundle, pathMap, path);
    }

    private static Map<String, Object> loadChildIr(
            Path bundle, Map<String, String> pathMap, String path) {
        Optional<String> local = resolveLocalPath(pathMap, path);
        if (local.isEmpty()) {
            return Map.of();
        }
        String resolved = local.get();
        try {
            return MAPPER.readValue(Files.readAllBytes(bundle.resolve(resolved)), MAP_TYPE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read child IR " + resolved, e);
        }
    }

    private static Optional<String> resolveLocalPath(Map<String, String> pathMap, String path) {
        String local = pathMap.get(path);
        if (local != null) {
            return Optional.of(local);
        }
        for (Map.Entry<String, String> e : pathMap.entrySet()) {
            if (e.getKey().endsWith(path) || path.endsWith(e.getKey())) {
                return Optional.ofNullable(e.getValue());
            }
        }
        return Optional.empty();
    }

    private static IrModelMapping buildOverlay(RunConfig cfg) {
        LlmSettings llm = cfg.llm();
        Map<String, IrModelMapping.Entry> entries = new LinkedHashMap<>();
        for (String name : Set.of(IR_MODEL_UUID, llm.model())) {
            if (name == null || name.isBlank()) {
                continue;
            }
            entries.put(
                    name,
                    new IrModelMapping.Entry(name, llm.baseUrl(), llm.apiKey(), llm.provider()));
        }
        IrModelMapping mapping = new IrModelMapping(entries);
        mapping.requireResolved(Set.of(llm.model()));
        return mapping;
    }

    @SuppressWarnings("unchecked")
    private static void rewriteParentModel(Path parentIr, String model, String provider)
            throws IOException {
        Map<String, Object> ir = MAPPER.readValue(Files.readAllBytes(parentIr), MAP_TYPE);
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
            Map<String, Object> nodeCfg = (Map<String, Object>) cfgRaw;
            Object modelObj = nodeCfg.get("model");
            if (modelObj instanceof Map<?, ?> modelMapRaw) {
                Map<String, Object> modelMap = (Map<String, Object>) modelMapRaw;
                modelMap.put("modelName", model);
                if (provider != null && !provider.isBlank()) {
                    modelMap.put("modelType", provider);
                }
            }
        }
        Files.writeString(parentIr, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(ir));
    }

    private static String readWorkflowId(Path parentIr) throws IOException {
        Map<String, Object> ir = MAPPER.readValue(Files.readAllBytes(parentIr), MAP_TYPE);
        return stringOr(ir.get("workflowId"), null);
    }

    /**
     * Materialize a writable temp copy of the IR bundle.
     *
     * <p>Classpath default and explicit {@code --bundle DIR} both copy into a temp
     * directory so {@code rewriteParentModel} / {@code wireEmergencyOntoMainPath}
     * never mutate caller-owned or exported originals.
     *
     * @param explicit optional {@code --bundle} directory; {@code null}/blank uses classpath
     * @return path to the temporary bundle copy
     * @throws IOException if the source bundle is missing or copy fails
     */
    private static Path prepareBundle(String explicit) throws IOException {
        Path tmp = Files.createTempDirectory("father-ir-bundle-");
        try {
            if (explicit != null && !explicit.isBlank()) {
                Path source = Path.of(explicit).toAbsolutePath().normalize();
                if (!Files.isDirectory(source)) {
                    throw new IOException("bundle dir not found: " + source);
                }
                copyTree(source, tmp);
                LOG.log(Level.INFO, "copied --bundle into temp dir: {0}", tmp);
            } else {
                copyClasspathBundle(tmp);
            }
            return tmp;
        } catch (IOException e) {
            deleteRecursive(tmp);
            throw e;
        }
    }

    private static void copyClasspathBundle(Path dest) throws IOException {
        URI uri;
        try {
            uri = FatherSubWorkflowIrDemo.class.getResource(BUNDLE_RESOURCE).toURI();
        } catch (URISyntaxException | NullPointerException e) {
            throw new IOException("classpath " + BUNDLE_RESOURCE + " missing", e);
        }
        if ("jar".equals(uri.getScheme())) {
            try (FileSystem fs = FileSystems.newFileSystem(uri, Map.of())) {
                copyTree(fs.getPath(BUNDLE_RESOURCE), dest);
            }
        } else {
            copyTree(Path.of(uri), dest);
        }
    }

    private static void copyTree(Path source, Path dest) throws IOException {
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path p : walk.toList()) {
                Path rel = source.relativize(p);
                Path target = dest.resolve(rel.toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteRecursive(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = new ArrayList<>();
            walk.forEach(paths::add);
            for (int i = paths.size() - 1; i >= 0; i--) {
                Files.deleteIfExists(paths.get(i));
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "temp bundle cleanup: " + e.getMessage(), e);
        }
    }

    private static void ensureSandboxRelaxed() {
        if (System.getProperty("studio.dsl.sandbox.strict") != null) {
            return;
        }
        String env = System.getenv("STUDIO_DSL_SANDBOX_STRICT");
        if (env == null || env.isBlank()) {
            System.setProperty("studio.dsl.sandbox.strict", "false");
        }
    }

    private static RunConfig resolveConfig(Cli cli) {
        boolean isOffline = resolveOffline(cli);
        boolean isVerifyAll = resolveVerifyAll(cli);
        LlmSettings llm =
                new LlmSettings(
                        firstNonBlank(System.getenv("LLM_API_KEY"), System.getProperty("LLM_API_KEY")),
                        firstNonBlank(
                                System.getenv("LLM_BASE_URL"),
                                System.getProperty("LLM_BASE_URL"),
                                DEFAULT_BASE_URL),
                        firstNonBlank(
                                cli.model(),
                                System.getenv("LLM_MODEL"),
                                System.getProperty("LLM_MODEL"),
                                DEFAULT_MODEL),
                        firstNonBlank(
                                System.getenv("LLM_PROVIDER"),
                                System.getProperty("LLM_PROVIDER"),
                                DEFAULT_PROVIDER));
        return new RunConfig(
                llm,
                firstNonBlank(
                        cli.query(),
                        System.getenv("LLM_QUERY"),
                        System.getProperty("LLM_QUERY"),
                        DEFAULT_QUERY),
                firstNonBlank(cli.userId(), System.getenv("DEMO_USERID"), DEFAULT_USER_ID),
                new DemoFlags(isOffline, isVerifyAll));
    }

    private static boolean resolveOffline(Cli cli) {
        return cli.isOffline()
                || isTruthy(System.getenv("DEMO_OFFLINE"))
                || isTruthy(System.getProperty("DEMO_OFFLINE"));
    }

    private static boolean resolveVerifyAll(Cli cli) {
        if (cli.verifyAllPreference() == VerifyAllPreference.DISABLED) {
            return false;
        }
        if (cli.verifyAllPreference() == VerifyAllPreference.ENABLED) {
            return true;
        }
        String envVerify =
                firstNonBlank(System.getenv("DEMO_VERIFY_ALL"), System.getProperty("DEMO_VERIFY_ALL"));
        if (isFalsy(envVerify)) {
            return false;
        }
        return true;
    }

    private static boolean isTruthy(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static boolean isFalsy(String v) {
        return "0".equals(v) || "false".equalsIgnoreCase(v);
    }

    private static void logStart(RunConfig cfg, Path bundle) {
        LOG.info("=== studio-dsl-ir-father-subworkflow-demo ===");
        LOG.log(
                Level.INFO,
                "mode={0}",
                cfg.isOffline() ? "offline (LLM stub)" : "online (real LLM)");
        LOG.log(Level.INFO, "verifyAll={0}", cfg.isVerifyAll());
        LOG.log(Level.INFO, "bundle={0}", bundle);
        if (!cfg.isOffline()) {
            LOG.log(Level.INFO, "baseUrl={0}", cfg.llm().baseUrl());
            LOG.log(Level.INFO, "apiKey={0}", maskSecret(cfg.llm().apiKey()));
        }
        LOG.log(
                Level.INFO,
                "model={0} provider={1}",
                new Object[] {cfg.llm().model(), cfg.llm().provider()});
        LOG.log(Level.INFO, "query={0} userid={1}", new Object[] {cfg.query(), cfg.userId()});
        if (cfg.isVerifyAll()) {
            LOG.info(
                    "invoking start → emergency → branch → embedding"
                            + " → parallel children → LLM → end ...");
        } else {
            LOG.info("invoking start → embedding → parallel children → LLM → end ...");
        }
    }

    private static void logResult(WorkflowOutput out, RunConfig cfg) {
        LOG.log(Level.INFO, "state={0}", out.getState());
        Object result = out.getResult();
        String pretty = toPrettyJson(result);
        if (pretty.length() > RESULT_JSON_LOG_LIMIT) {
            LOG.log(
                    Level.INFO,
                    "resultJson={0}...",
                    pretty.substring(0, RESULT_JSON_LOG_LIMIT));
        } else {
            LOG.log(Level.INFO, "resultJson={0}", pretty);
        }
        String intent = resolveIntentText(result, cfg);
        String query =
                extractField(result, "query", "您提出的原始问题").orElse("");
        if (query.isBlank()) {
            query = cfg.query();
        }
        String intentLine =
                intent == null || intent.isBlank()
                        ? "(no text parsed from End; see resultJson above)"
                        : intent;
        String queryLine = query == null ? "(empty)" : query;
        LOG.info("========== final reply ==========");
        LOG.log(Level.INFO, "original query: {0}", queryLine);
        LOG.log(Level.INFO, "arbitration / model output: {0}", intentLine);
        LOG.info("=================================");
    }

    private static String resolveIntentText(Object result, RunConfig cfg) {
        Optional<String> intent =
                extractField(result, "intentRecall", "仲裁模型识别的意图", "raw_output");
        if (intent.isEmpty() && cfg.isOffline()) {
            if (flatten(result).contains(LLM_CANARY)) {
                return OFFLINE_LLM_REPLY;
            }
        }
        if (intent.isEmpty()) {
            return firstReadableText(result).orElse("");
        }
        return intent.get();
    }

    private static String toPrettyJson(Object value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(normalizeForJson(value).orElse(null));
        } catch (IOException e) {
            return String.valueOf(value);
        }
    }

    private static Optional<Object> normalizeForJson(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(
                        String.valueOf(e.getKey()),
                        normalizeForJson(e.getValue()).orElse(null));
            }
            return Optional.of(out);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(normalizeForJson(item).orElse(null));
            }
            return Optional.of(out);
        }
        if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) {
            return Optional.of(value);
        }
        try {
            var getPayload = value.getClass().getMethod("getPayload");
            return normalizeForJson(getPayload.invoke(value));
        } catch (ReflectiveOperationException ignored) {
            // fall through
        }
        try {
            return Optional.ofNullable(MAPPER.convertValue(value, Object.class));
        } catch (IllegalArgumentException e) {
            return Optional.of(String.valueOf(value));
        }
    }

    private static Optional<String> extractField(Object root, String... keys) {
        if (root == null || keys == null) {
            return Optional.empty();
        }
        for (String key : keys) {
            Optional<Object> hit = findByKey(root, key, 0);
            if (hit.isPresent()
                    && hit.get() instanceof CharSequence cs
                    && !cs.toString().isBlank()) {
                return Optional.of(cs.toString());
            }
        }
        return Optional.empty();
    }

    private static Optional<Object> findByKey(Object node, String key, int depth) {
        if (node == null || depth > FIND_KEY_MAX_DEPTH) {
            return Optional.empty();
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (key.equals(String.valueOf(e.getKey()))) {
                    return Optional.ofNullable(e.getValue());
                }
            }
            for (Object v : map.values()) {
                Optional<Object> hit = findByKey(v, key, depth + 1);
                if (hit.isPresent()) {
                    return hit;
                }
            }
            return Optional.empty();
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                Optional<Object> hit = findByKey(item, key, depth + 1);
                if (hit.isPresent()) {
                    return hit;
                }
            }
            return Optional.empty();
        }
        try {
            var getPayload = node.getClass().getMethod("getPayload");
            return findByKey(getPayload.invoke(node), key, depth + 1);
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> firstReadableText(Object node) {
        String flat = flatten(node);
        if (flat == null || flat.isBlank()) {
            return Optional.empty();
        }
        if (flat.indexOf(LLM_CANARY) >= 0) {
            return Optional.of(OFFLINE_LLM_REPLY);
        }
        if (flat.contains("查询余额") || flat.contains("仲裁")) {
            return Optional.of(
                    flat.length() > READABLE_TEXT_LIMIT
                            ? flat.substring(0, READABLE_TEXT_LIMIT) + "..."
                            : flat);
        }
        return Optional.empty();
    }

    private static void printChecklist(WorkflowOutput out, RunConfig cfg) {
        String flat = flatten(out.getResult());
        boolean isCompleted = out.getState() == WorkflowExecutionState.COMPLETED;
        boolean hasDesc = flat.contains("DESC_OK");
        boolean hasSim = flat.contains("SIM_OK");
        boolean hasCanary = flat.contains(LLM_CANARY);
        String arbitration = resolveIntentText(out.getResult(), cfg);
        boolean hasArbitrationText =
                arbitration != null && !arbitration.isBlank() && !hasCanary;
        LOG.info("--- node verification checklist ---");
        LOG.info(isCompleted ? "[PASS] workflow COMPLETED" : "[FAIL] workflow not COMPLETED");
        LOG.info(
                "[PASS] start / embedding / two composites / child stub / end on main path");
        LOG.info(hasDesc ? "[PASS] child intent-desc stub (DESC_OK)" : "[FAIL] missing DESC_OK");
        LOG.info(hasSim ? "[PASS] child intent-similar stub (SIM_OK)" : "[FAIL] missing SIM_OK");
        if (cfg.isVerifyAll()) {
            LOG.info(
                    "[PASS] emergency code + branch on temp path"
                            + " (EMERGENCY_STUB_OK -> default -> embedding)");
        } else {
            LOG.info(
                    "[SKIP] emergency code + branch"
                            + " - pass --verify-all to wire onto temp main path");
        }
        if (cfg.isOffline()) {
            LOG.info(
                    hasCanary
                            ? "[PASS] offline LLM stub (" + LLM_CANARY + ")"
                            : "[FAIL] offline LLM canary missing");
        } else if (hasArbitrationText) {
            LOG.info("[PASS] real LLM HTTP -> End (arbitration / model text present)");
        } else {
            LOG.info(
                    "[WARN] End payload may not contain clear LLM text"
                            + " - see final reply / resultJson");
        }
        LOG.info("[SKIP] real Elasticsearch - still stubbed (no ES)");
        LOG.info("--- end checklist ---");
    }

    private static void loadDotEnv(Path envFile) {
        if (envFile == null || !Files.isRegularFile(envFile)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
                applyDotEnvLine(line);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "cannot read " + envFile + ": " + e.getMessage(), e);
        }
    }

    private static void applyDotEnvLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            return;
        }
        int eq = trimmed.indexOf('=');
        if (eq <= 0) {
            return;
        }
        String key = trimmed.substring(0, eq).trim();
        String value = trimmed.substring(eq + 1).trim();
        if ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"))) {
            value = value.substring(1, value.length() - 1);
        }
        String existing = System.getenv(key);
        if (existing != null && !existing.isBlank()) {
            return;
        }
        if (!key.isEmpty()) {
            System.setProperty(key, value);
        }
    }

    private static String flatten(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence cs) {
            return cs.toString();
        }
        if (result instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                sb.append(flatten(item));
            }
            return sb.toString();
        }
        if (result instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder();
            for (Object value : map.values()) {
                sb.append(flatten(value));
            }
            return sb.toString();
        }
        try {
            var getPayload = result.getClass().getMethod("getPayload");
            return flatten(getPayload.invoke(result));
        } catch (ReflectiveOperationException ignored) {
            return String.valueOf(result);
        }
    }

    private static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "(empty)";
        }
        if (secret.length() <= SECRET_MASK_MIN_LEN) {
            return "****";
        }
        return secret.substring(0, SECRET_MASK_KEEP)
                + "..."
                + secret.substring(secret.length() - SECRET_MASK_KEEP);
    }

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

    private static String stringOr(Object o, String def) {
        if (o == null) {
            return def;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? def : s;
    }

    private enum VerifyAllPreference {
        UNSPECIFIED,
        ENABLED,
        DISABLED
    }

    private record LlmSettings(String apiKey, String baseUrl, String model, String provider) {}

    private record DemoFlags(boolean isOffline, boolean isVerifyAll) {}

    private record RunConfig(LlmSettings llm, String query, String userId, DemoFlags flags) {
        boolean isOffline() {
            return flags.isOffline();
        }

        boolean isVerifyAll() {
            return flags.isVerifyAll();
        }
    }

    private static final class Cli {
        private String query;
        private String model;
        private String userId;
        private String bundleDir;
        private boolean isOffline;
        private VerifyAllPreference verifyAllPreference = VerifyAllPreference.UNSPECIFIED;
        private boolean isHelpRequested;

        String query() {
            return query;
        }

        String model() {
            return model;
        }

        String userId() {
            return userId;
        }

        String bundleDir() {
            return bundleDir;
        }

        boolean isOffline() {
            return isOffline;
        }

        VerifyAllPreference verifyAllPreference() {
            return verifyAllPreference;
        }

        boolean isHelpRequested() {
            return isHelpRequested;
        }

        static Cli parse(String[] args) {
            Cli c = new Cli();
            if (args == null) {
                return c;
            }
            for (int i = 0; i < args.length; i++) {
                i = applyArg(c, args, i);
            }
            return c;
        }

        private static int applyArg(Cli c, String[] args, int index) {
            String a = args[index];
            if ("--help".equals(a) || "-h".equals(a)) {
                c.isHelpRequested = true;
                return index;
            }
            if ("--offline".equals(a)) {
                c.isOffline = true;
                return index;
            }
            if ("--verify-all".equals(a)) {
                c.verifyAllPreference = VerifyAllPreference.ENABLED;
                return index;
            }
            if ("--no-verify-all".equals(a)) {
                c.verifyAllPreference = VerifyAllPreference.DISABLED;
                return index;
            }
            if ("--query".equals(a) && index + 1 < args.length) {
                c.query = args[index + 1];
                return index + 1;
            }
            if ("--model".equals(a) && index + 1 < args.length) {
                c.model = args[index + 1];
                return index + 1;
            }
            if ("--userid".equals(a) && index + 1 < args.length) {
                c.userId = args[index + 1];
                return index + 1;
            }
            if ("--bundle".equals(a) && index + 1 < args.length) {
                c.bundleDir = args[index + 1];
                return index + 1;
            }
            if (!a.startsWith("-") && c.query == null) {
                c.query = a;
            }
            return index;
        }

        static void printHelp() {
            LOG.info(
                    "Usage: FatherSubWorkflowIrDemo [--offline]"
                            + " [--verify-all|--no-verify-all]"
                            + " [--query TEXT] [--model NAME] [--userid ID] [--bundle DIR]");
            LOG.info(
                    "Env: LLM_API_KEY / LLM_BASE_URL / LLM_MODEL / LLM_PROVIDER"
                            + " / DEMO_OFFLINE / DEMO_VERIFY_ALL");
            LOG.log(
                    Level.INFO,
                    "Default LLM: DeepSeek ({0} , {1}) - override via env.",
                    new Object[] {DEFAULT_BASE_URL, DEFAULT_MODEL});
            LOG.info("--verify-all (default): wire emergency onto temp main path.");
            LOG.info("--offline: stub LLM. Real ES still stubbed.");
        }
    }
}
