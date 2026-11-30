/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples;

import com.openjiuwen.core.common.security.UserConfig;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.server.designer.director.CharacterSpec;
import com.openjiuwen.swarm.server.designer.director.ClipSpec;
import com.openjiuwen.swarm.server.designer.director.DesignerDirectorChain;
import com.openjiuwen.swarm.server.designer.director.DesignerTextModelPort;
import com.openjiuwen.swarm.server.designer.director.DirectorResult;
import com.openjiuwen.swarm.server.designer.director.SceneSpec;
import com.openjiuwen.swarm.server.designer.director.ScriptAnalysis;
import com.openjiuwen.swarm.server.designer.director.SmartGraphBuilder;
import com.openjiuwen.swarm.server.designer.event.DesignerEventSink;
import com.openjiuwen.swarm.server.designer.execution.DesignerRunCoordinator;
import com.openjiuwen.swarm.server.designer.execution.NodeHandlerRegistry;
import com.openjiuwen.swarm.server.designer.handlers.DesignerHandlerFactory;
import com.openjiuwen.swarm.server.designer.media.DesignerFfmpeg;
import com.openjiuwen.swarm.server.designer.media.MiniMaxMediaConfig;
import com.openjiuwen.swarm.server.designer.media.MiniMaxMediaPort;
import com.openjiuwen.swarm.server.designer.schema.DesignerAssetRef;
import com.openjiuwen.swarm.server.designer.schema.DesignerExecutionRun;
import com.openjiuwen.swarm.server.designer.schema.DesignerGraph;
import com.openjiuwen.swarm.server.designer.schema.DesignerNode;
import com.openjiuwen.swarm.server.designer.schema.DesignerNodeState;
import com.openjiuwen.swarm.server.designer.spi.DesignerWorkspacePort;
import com.openjiuwen.swarm.server.designer.store.DesignerGraphStore;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 设计器视频生成端到端 demo。
 *
 * <p>流程：用户提示词 → 导演链（剧本分析 / brief / storyboard）→ 建图
 * （brief → storyboard → character/scene 图 → clip 视频 → final compose）
 * → 图执行 → 输出各节点产物与最终成片路径。</p>
 *
 * @since 2026-11-09
 */
public final class VideoGenerateDemo {

    private static final String DEFAULT_PROMPT =
            "一只橘猫在雨夜的霓虹街头追逐一只发光的蝴蝶，赛博朋克风格，镜头缓慢推进，视频是2个镜头，每个镜头4秒，总共8 秒";

    private static final long POLL_MILLIS = 2_000L;

    private VideoGenerateDemo() {
    }

    /**
     * Demo 入口。
     *
     * @param args 可选：第一个参数作为生成提示词
     * @throws Exception 执行失败
     */
    public static void main(String[] args) throws Exception {
        Path runLog = startRunLog();
        if (!Boolean.parseBoolean(System.getProperty("openjiuwen.example.quietLog", "false"))) {
            UserConfig.setIsSensitive(false);
        }
        if (args.length > 0 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            printUsage();
            return;
        }
        Settings settings;
        try {
            settings = Settings.fromConfig(moduleRoot());
        } catch (IllegalStateException ex) {
            System.out.println("配置加载失败: " + ex.getMessage());
            printUsage();
            System.exit(2);
            return;
        }
        String prompt = resolvePrompt(args);
        printSettings(settings, prompt, runLog);
        List<String> missingLlm = settings.missingLlmKeys();
        if (!missingLlm.isEmpty()) {
            System.out.println("配置文件 " + settings.llmSource() + " 缺少必填键: "
                    + String.join(", ", missingLlm));
            printUsage();
            System.exit(2);
            return;
        }
        List<String> missingMedia = settings.missingMediaKeys();
        if (!missingMedia.isEmpty()) {
            System.out.println("配置文件 " + settings.mediaSource() + " 缺少必填键: "
                    + String.join(", ", missingMedia));
            printUsage();
            System.exit(2);
            return;
        }

        DesignerFfmpeg ffmpeg = new DesignerFfmpeg();
        MiniMaxMediaPort media = new MiniMaxMediaPort(new MiniMaxMediaConfig(
                settings.mediaBase(), settings.mediaKey(), settings.imageModel(),
                settings.videoModel(), settings.timeoutSeconds(), settings.mediaProvider(),
                settings.mediaSslVerify()), ffmpeg);

        Path dataRoot = settings.dataRoot();
        DesignerGraphStore store = new DesignerGraphStore(dataRoot);
        DesignerWorkspacePort workspace = new DemoWorkspacePort(dataRoot, settings.outputsDir());
        NodeHandlerRegistry handlers = new DesignerHandlerFactory().create(media, ffmpeg);
        DesignerRunCoordinator coordinator = new DesignerRunCoordinator(store, handlers,
                new DesignerEventSink() {
                }, workspace);

        section("2/4 导演链：剧本分析 -> brief -> storyboard");
        DesignerTextModelPort textModel = new CoreChatTextModel(settings);
        DirectorResult director = new DesignerDirectorChain(textModel,
                DesignerDirectorChain.Stages.from(settings.directorStages()))
                .run(prompt, settings.projectId(), identity(settings));
        printDirector(director);

        section("3/4 建图并执行：character/scene 图 -> clip 视频 -> final compose");
        ScriptAnalysis analysis = trimClips(director.analysis(), settings.maxClips());
        DesignerGraph graph = analysis == director.analysis() ? director.graph()
                : new SmartGraphBuilder().build(settings.projectId(), prompt, analysis,
                        director.brief(), director.storyboard(), identity(settings));
        graph = store.saveGraph(graph);
        if (analysis != director.analysis()) {
            System.out.println("冒烟模式：只生成前 " + analysis.clips().size() + " 个分镜");
        }
        System.out.println("graph=" + graph.graphId() + "  nodes=" + graph.nodes().size()
                + "  edges=" + graph.edges().size() + "  输出目录=" + workspace.outputDir(graph));
        DesignerRunCoordinator.DesignerRunStartResult started =
                coordinator.start(graph.graphId(), null, false, "demo");
        DesignerExecutionRun run = awaitTerminal(coordinator, started.run().runId(), settings);

        section("4/4 结果");
        printRunResult(graph, run);
        System.exit("completed".equals(run.status()) ? 0 : 1);
    }

    private static String resolvePrompt(String[] args) {
        if (args.length > 0 && !args[0].isBlank() && !args[0].startsWith("-")) {
            return args[0].strip();
        }
        String fromEnv = env("VIDEO_DEMO_PROMPT");
        return fromEnv.isBlank() ? DEFAULT_PROMPT : fromEnv;
    }

    private static ScriptAnalysis trimClips(ScriptAnalysis analysis, int maxClips) {
        if (maxClips <= 0 || analysis.clips().size() <= maxClips) {
            return analysis;
        }
        return new ScriptAnalysis(analysis.storyName(), analysis.styleLock(), analysis.characters(),
                analysis.clips().subList(0, maxClips), analysis.scenes());
    }

    private static Map<String, Object> identity(Settings settings) {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("session_id", settings.projectId());
        identity.put("project_id", settings.projectId());
        identity.put("mode", "design");
        identity.put("source", "video-generate-demo");
        return identity;
    }

    private static void printSettings(Settings settings, String prompt, Path runLog) {
        section("1/4 配置");
        System.out.println("提示词: " + prompt);
        System.out.println("对话模型: " + settings.llmModel() + " @ " + settings.llmBase()
                + "  provider=" + settings.llmProvider()
                + "  api_key=" + mask(settings.llmKey())
                + "  ssl_verify=" + settings.llmSslVerify()
                + "  [" + settings.llmSource() + "]");
        System.out.println("生视频: " + settings.videoModel() + "  生图: " + settings.imageModel()
                + " @ " + settings.mediaBase()
                + "  provider=" + settings.mediaProvider()
                + "  api_key=" + mask(settings.mediaKey())
                + "  ssl_verify=" + settings.mediaSslVerify()
                + "  [" + settings.mediaSource() + "]");
        System.out.println("图/运行文档: " + settings.dataRoot());
        System.out.println("生成产物: " + settings.outputsDir());
        System.out.println("运行日志: " + runLog.toAbsolutePath());
        String stages = DesignerDirectorChain.Stages.from(settings.directorStages()).name();
        System.out.println("导演链档位: " + stages + "（" + stageHint(stages) + "）");
        System.out.println("最长等待: " + settings.maxWaitMinutes() + " 分钟");
    }

    private static String stageHint(String stages) {
        return switch (stages) {
            case "FULL" -> "LLM 请求 5 次固定 + 最多 1 次修复";
            case "LEAN" -> "LLM 请求 2 次固定 + 最多 1 次修复";
            default -> "LLM 请求 1 次固定 + 最多 1 次修复";
        };
    }

    private static void printDirector(DirectorResult director) {
        ScriptAnalysis analysis = director.analysis();
        System.out.println("故事: " + analysis.storyName());
        System.out.println("风格锁: " + analysis.styleLock());
        System.out.println("角色(" + analysis.characters().size() + "):");
        for (CharacterSpec character : analysis.characters()) {
            System.out.println("  - " + character.id() + " " + character.name()
                    + " : " + character.description());
        }
        System.out.println("场景(" + analysis.scenes().size() + "):");
        for (SceneSpec scene : analysis.scenes()) {
            System.out.println("  - " + scene.settingId() + " " + scene.name()
                    + " : " + scene.description());
        }
        System.out.println("分镜(" + analysis.clips().size() + "):");
        for (ClipSpec clip : analysis.clips()) {
            System.out.println("  - #" + clip.clipIndex() + " " + clip.title()
                    + " | 镜头: " + clip.camera()
                    + " | 出场: " + String.join(",", clip.onScreen())
                    + " | 场景: " + clip.settingId()
                    + " | " + clip.timeline());
            if (!clip.clipPrompt().isBlank()) {
                System.out.println("      prompt: " + clip.clipPrompt());
            }
        }
        System.out.println();
        System.out.println("--- Brief ---");
        System.out.println(director.brief());
        System.out.println("--- StoryBoard ---");
        System.out.println(director.storyboard());
    }

    private static DesignerExecutionRun awaitTerminal(DesignerRunCoordinator coordinator, String runId,
            Settings settings) throws InterruptedException {
        long deadline = System.currentTimeMillis() + settings.maxWaitMinutes() * 60_000L;
        Map<String, String> printed = new LinkedHashMap<>();
        DesignerExecutionRun run = coordinator.get(runId);
        System.out.println("run=" + runId + "  status=" + run.status());
        while (true) {
            for (Map.Entry<String, DesignerNodeState> entry : run.nodeStates().entrySet()) {
                DesignerNodeState state = entry.getValue();
                if (!Objects.equals(printed.get(entry.getKey()), state.status())) {
                    printed.put(entry.getKey(), state.status());
                    System.out.println("  - " + entry.getKey() + ": " + state.status()
                            + (state.error() == null ? "" : "  (" + state.error() + ")"));
                }
            }
            if (!"running".equals(run.status()) && !"draft".equals(run.status())) {
                return run;
            }
            if (System.currentTimeMillis() >= deadline) {
                coordinator.cancel(runId);
                System.out.println("  ! 等待超时（" + settings.maxWaitMinutes() + " 分钟），已请求取消");
                return coordinator.get(runId);
            }
            Thread.sleep(POLL_MILLIS);
            run = coordinator.get(runId);
        }
    }

    private static void printRunResult(DesignerGraph graph, DesignerExecutionRun run) {
        System.out.println("run=" + run.runId() + "  status=" + run.status()
                + (run.error() == null ? "" : "  error=" + run.error()));
        for (DesignerNode node : graph.nodes()) {
            DesignerNodeState state = run.nodeStates().get(node.id());
            String status = state == null ? "n/a" : state.status();
            String output = state == null ? "" : pathOf(state.outputRef());
            System.out.printf("  %-16s %-8s %-10s %s%n", node.id(), node.type(), status, output);
        }
        DesignerNodeState compose = run.nodeStates().get("n_compose");
        String finalPath = compose == null ? "" : pathOf(compose.outputRef());
        if (finalPath.isBlank()) {
            System.out.println("最终成片: (未生成)");
        } else {
            System.out.println("最终成片: " + finalPath);
        }
    }

    private static String pathOf(DesignerAssetRef ref) {
        if (ref == null || ref.uri() == null || ref.uri().isBlank()) {
            return "";
        }
        String uri = ref.uri();
        if (uri.startsWith("file:")) {
            return Path.of(URI.create(uri)).toAbsolutePath().toString();
        }
        return uri;
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("=== " + title + " ===");
    }

    private static String mask(String value) {
        return value == null || value.isBlank() ? "未配置" : "已配置";
    }

    private static void printUsage() {
        System.out.println();
        System.out.println("用法:");
        System.out.println("  mvn -q compile exec:java                 # 使用默认提示词");
        System.out.println("  mvn -q compile exec:java -Dexec.args=\"你的提示词\"");
        System.out.println();
        System.out.println("配置文件（填好 src/main/resources 下这两份，缺省从 classpath 读取）:");
        System.out.println("  llm-apiconfig.json");
        System.out.println("    API_BASE / API_KEY / MODEL_NAME  必填；MODEL_PROVIDER 默认 OpenAI；LLM_SSL_VERIFY 默认 true");
        System.out.println("  video-apiconfig.json");
        System.out.println("    API_BASE（MiniMax 区域根，如 https://api.minimax.cn）/ API_KEY  必填");
        System.out.println("    MODEL_NAME 默认 MiniMax-H3；IMAGE_MODEL_NAME 默认 image-01；LLM_SSL_VERIFY 默认 true");
        System.out.println("  覆盖配置文件路径:");
        System.out.println("    -Dopenjiuwen.example.llm.config=/abs/llm.json   或 OPENJIUWEN_LLM_API_CONFIG");
        System.out.println("    -Dopenjiuwen.example.video.config=/abs/video.json 或 OPENJIUWEN_VIDEO_API_CONFIG");
        System.out.println();
        System.out.println("其它环境变量:");
        System.out.println("  FFMPEG_BIN                     ffmpeg 可执行文件，缺省从 PATH 解析");
        System.out.println("  VIDEO_DEMO_WORK_DIR            graph/run 文档目录，默认为模块下 data");
        System.out.println("  VIDEO_DEMO_OUTPUT_DIR          生成产物目录，默认为模块下 outputs");
        System.out.println("  VIDEO_DEMO_MAX_WAIT_MINUTES    默认 45");
        System.out.println("  VIDEO_DEMO_MAX_CLIPS           冒烟模式：只生成前 N 个分镜，默认不限制");
        System.out.println("  VIDEO_DEMO_DIRECTOR_STAGES     导演链档位 full|lean|minimal，默认 minimal");
        System.out.println("                                 full=5 次 LLM，lean=2 次，minimal=1 次（另加最多 1 次计划修复）");
        System.out.println("  VIDEO_DEMO_PROMPT              默认提示词，可被命令行参数覆盖");
        System.out.println();
        System.out.println("运行日志自动保存到 模块目录/logs/run-时间戳.log");
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.strip();
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.strip());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /**
     * 定位本示例模块目录：从工作目录向上查找，或仓库根下的
     * {@code examples/designer-video-generate}。
     *
     * @return 模块目录
     */
    private static Path moduleRoot() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (Path dir = cwd; dir != null; dir = dir.getParent()) {
            if (isThisModule(dir)) {
                return dir;
            }
            Path nested = dir.resolve(Path.of("examples", "designer-video-generate"));
            if (isThisModule(nested)) {
                return nested;
            }
        }
        return cwd;
    }

    private static boolean isThisModule(Path dir) {
        Path pom = dir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            return false;
        }
        try {
            return Files.readString(pom).contains("<artifactId>designer-video-generate</artifactId>");
        } catch (IOException ex) {
            return false;
        }
    }

    /**
     * 把控制台输出同步镜像到 {@code <模块>/logs/run-*.log}：替换
     * {@link System#out}/{@link System#err}，此后 logback 的控制台输出也会一并落盘。
     *
     * @return 本次运行的日志文件
     * @throws IOException 日志目录或文件创建失败
     */
    private static Path startRunLog() throws IOException {
        Path logDir = moduleRoot().resolve("logs");
        Files.createDirectories(logDir);
        Path logFile = logDir.resolve("run-" + LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".log");
        PrintStream mirror = new PrintStream(
                new TeeOutputStream(System.out, Files.newOutputStream(logFile)),
                true, StandardCharsets.UTF_8);
        System.setOut(mirror);
        System.setErr(mirror);
        System.out.println("运行日志: " + logFile.toAbsolutePath());
        return logFile;
    }

    /** 运行时配置：模型连接信息来自两份 apiconfig.json，其余来自环境变量。 */
    private record Settings(String llmSource, String llmBase, String llmKey, String llmProvider,
            String llmModel, boolean llmSslVerify, String mediaSource, String mediaBase,
            String mediaKey, String mediaProvider, String videoModel, String imageModel,
            boolean mediaSslVerify, int timeoutSeconds, Path dataRoot, Path outputsDir,
            String projectId, int maxWaitMinutes, int maxClips, String directorStages) {

        static Settings fromConfig(Path moduleRoot) {
            ApiConfig llm = ApiConfig.load("llm");
            ApiConfig video = ApiConfig.load("video");
            Path dataRoot = Path.of(firstNonBlank(env("VIDEO_DEMO_WORK_DIR"),
                    moduleRoot.resolve("data").toString())).toAbsolutePath().normalize();
            Path outputsDir = Path.of(firstNonBlank(env("VIDEO_DEMO_OUTPUT_DIR"),
                    moduleRoot.resolve("outputs").toString())).toAbsolutePath().normalize();
            return new Settings(llm.source(), llm.text("API_BASE"), llm.text("API_KEY"),
                    firstNonBlank(llm.text("MODEL_PROVIDER"), "OpenAI"), llm.text("MODEL_NAME"),
                    llm.sslVerify(), video.source(), video.text("API_BASE"), video.text("API_KEY"),
                    firstNonBlank(video.text("MODEL_PROVIDER"), "OpenAI"),
                    firstNonBlank(video.text("MODEL_NAME"), "MiniMax-H3"),
                    firstNonBlank(firstNonBlank(video.text("IMAGE_MODEL_NAME"),
                            env("VISUAL_GEN_MODEL_NAME")), "image-01"),
                    video.sslVerify(), 120, dataRoot, outputsDir, "video-generate-demo",
                    parseInt(env("VIDEO_DEMO_MAX_WAIT_MINUTES"), 45),
                    parseInt(env("VIDEO_DEMO_MAX_CLIPS"), 0),
                    firstNonBlank(env("VIDEO_DEMO_DIRECTOR_STAGES"), "minimal"));
        }

        List<String> missingLlmKeys() {
            List<String> missing = new ArrayList<>();
            if (llmBase.isBlank()) {
                missing.add("API_BASE");
            }
            if (llmKey.isBlank()) {
                missing.add("API_KEY");
            }
            if (llmModel.isBlank()) {
                missing.add("MODEL_NAME");
            }
            return missing;
        }

        List<String> missingMediaKeys() {
            List<String> missing = new ArrayList<>();
            if (mediaBase.isBlank()) {
                missing.add("API_BASE");
            }
            if (mediaKey.isBlank()) {
                missing.add("API_KEY");
            }
            return missing;
        }
    }

    /** 用核心 Model 实现导演链需要的文本模型端口。 */
    private static final class CoreChatTextModel implements DesignerTextModelPort {

        private final Model model;
        private final String modelName;

        CoreChatTextModel(Settings settings) {
            ModelClientConfig clientConfig = ModelClientConfig.builder()
                    .clientProvider(settings.llmProvider())
                    .apiBase(settings.llmBase())
                    .apiKey(settings.llmKey())
                    .timeout(180.0d)
                    .verifySsl(settings.llmSslVerify())
                    .build();
            ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                    .modelName(settings.llmModel())
                    .build();
            this.model = new Model(clientConfig, requestConfig);
            this.modelName = settings.llmModel();
        }

        @Override
        public String generate(String systemPrompt, String userPrompt, int maxTokens) {
            AssistantMessage reply = model.invoke(
                            List.of(new SystemMessage(systemPrompt), new UserMessage(userPrompt)),
                            ModelInvokeOptions.builder().maxTokens(maxTokens).build())
                    .toCompletableFuture().join();
            String text = reply == null ? "" : reply.getContentAsString();
            System.out.println("    [text-model] " + modelName + " 返回 " + text.length() + " 字符");
            return text;
        }
    }

    /** 同时写控制台与日志文件的输出流。 */
    private static final class TeeOutputStream extends OutputStream {

        private final OutputStream console;
        private final OutputStream file;

        TeeOutputStream(OutputStream console, OutputStream file) {
            this.console = console;
            this.file = file;
        }

        @Override
        public void write(int value) throws IOException {
            console.write(value);
            file.write(value);
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            console.write(buffer, offset, length);
            file.write(buffer, offset, length);
        }

        @Override
        public void flush() throws IOException {
            console.flush();
            file.flush();
        }

        @Override
        public void close() throws IOException {
            try {
                console.flush();
            } finally {
                file.close();
            }
        }
    }

    /** 图/运行文档放 {@code data}，生成产物（图片/视频/成片）平铺到 {@code outputs}。 */
    private static final class DemoWorkspacePort implements DesignerWorkspacePort {

        private final Path graphRoot;
        private final Path outputDir;

        DemoWorkspacePort(Path graphRoot, Path outputDir) {
            this.graphRoot = graphRoot;
            this.outputDir = outputDir;
        }

        @Override
        public Path graphRoot() {
            return graphRoot;
        }

        @Override
        public Path outputDir(DesignerGraph graph) {
            return outputDir;
        }

        @Override
        public Path mediaDir(DesignerGraph graph) {
            return outputDir.resolve("media");
        }
    }
}
