/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * tool_create——运行时创建新工具（沙箱体：脚本经 sysOperation 执行）。
 *
 * <p>核心价值：token 效率（结构化 I/O 免模型解析原始文本）；速度与 bash
 * 持平（沙箱路线无 in-process 优势）。动态工具与静态工具同面（同
 * ToolMount、同 ToolOutput、同通道）。同名再建即替换（模型可修正自己写错的工具），
 * 内置工具的名字不能占用。</p>
 *
 * <p>⚠️ 偏离 DA（DA 是进程内全局可见、重启即清）：动态工具只对创建它的会话可见（别的会话的模型清单里隐藏、
 * 硬调回工具错误，见 DaToolContextRail）；登记按“工具名 + 会话”区分，不同会话可各建同名工具、互不覆盖。
 * core 的 AbilityManager 按名称登记卡片、同名不同 id 的卡片挂不上，所以每个名字只挂一张卡（id＝名称），执行时按
 * 调用会话分派到该会话自己的脚本，模型清单里的说明与入参由 DaToolContextRail 按会话换成本会话的定义。定义随脚本
 * 落在 .da-tools/&lt;会话目录&gt;/（name.sh + name.json；无会话上下文时直接落在 .da-tools/ 下），引擎重启后按需恢复。</p>
 *
 * <p>脚本协议：环境变量 {@code DA_TOOL_INPUT}＝入参 JSON 文件路径；stdout＝JSON 输出。
 * 执行体经 sysOperation.shell() 执行（与 bash 工具同一选壳方式，LOCAL/SANDBOX 由部署定），工作目录为会话目录；
 * 超时/输出护栏复用 bash 族常量。</p>
 *
 * @since 0.1.3
 */
public final class DaToolCreateTool {
    /** 入参文件路径所在的环境变量。 */
    public static final String INPUT_ENV = "DA_TOOL_INPUT";

    /** 动态工具目录（workspace root 下，进程生命周期）。 */
    private static final String DYNAMIC_DIR = ".da-tools";

    /** 工具名白名单。 */
    private static final String NAME_PATTERN = "[a-z][a-z0-9_]*";

    /** 脚本上限（字符）。 */
    private static final int MAX_SCRIPT_CHARS = 10_000;

    /** tool_create 脚本注定建不成时的报错后缀（建工具与确认前预检同一句）。 */
    private static final String NOT_CREATED_SUFFIX =
            " - the tool was not created; fix the script and call tool_create again";

    /** 进程内已创建的动态工具（名称 → 会话 → 定义；会话为空串＝无会话上下文时建的，各会话可见）。 */
    private static final Map<String, Map<String, DynamicSpec>> REGISTRY =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 会话 id 原样作目录名的条件（其余取摘要，防路径穿越与非法文件名）。 */
    private static final java.util.regex.Pattern SAFE_OWNER = java.util.regex.Pattern.compile("[A-Za-z0-9_-]"
            + "[A-Za-z0-9._-]{0,79}");

    /** 调用入参里由 DaToolContextRail 注入的保留键前缀（不交给脚本）。 */
    private static final String RESERVED_PREFIX = "__da_";

    /** .da-tools/ 下落盘的定义已读回的目录（每个目录读一次）。 */
    private static final java.util.Set<Path> LOADED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private DaToolCreateTool() {
    }

    /**
     * 动态工具定义。
     *
     * @param description 工具说明
     * @param inputSchema 入参 schema（可为空 Map）
     * @param owner 创建它的会话（空串＝无会话上下文）
     * @param dir 脚本与定义所在目录
     */
    private record DynamicSpec(String description, Map<String, Object> inputSchema, String owner, Path dir) {
    }

    // 本会话能用的定义：本会话建的优先，其次是无会话上下文时建的
    private static java.util.Optional<DynamicSpec> visibleSpec(final String name, final String sessionId) {
        Map<String, DynamicSpec> owners = REGISTRY.get(name);
        if (owners == null) {
            return java.util.Optional.empty();
        }
        DynamicSpec own = sessionId == null || sessionId.isEmpty() ? null : owners.get(sessionId);
        return java.util.Optional.ofNullable(own != null ? own : owners.get(""));
    }

    /**
     * 是否本会话自己建的动态工具（不含无会话上下文时建的）。
     *
     * @param name 工具名
     * @param sessionId 当前会话
     * @return 本会话建过这个名字为 true
     */
    public static boolean isOwnedBy(final String name, final String sessionId) {
        Map<String, DynamicSpec> owners = name == null ? null : REGISTRY.get(name);
        return owners != null && sessionId != null && !sessionId.isEmpty() && owners.containsKey(sessionId);
    }

    /**
     * 只有别的会话建过的动态工具名（本会话的模型看不到、调不了）。
     *
     * @param sessionId 当前会话
     * @return 工具名集
     */
    public static java.util.Set<String> foreignTools(final String sessionId) {
        java.util.Set<String> names = new java.util.HashSet<>();
        REGISTRY.keySet().forEach(name -> {
            if (visibleSpec(name, sessionId).isEmpty()) {
                names.add(name);
            }
        });
        return names;
    }

    /**
     * 模型清单里的动态工具换成本会话的定义（同名工具各会话说明与入参不同；非动态工具或本会话不可见时原样返回）。
     *
     * @param tool 清单里的工具
     * @param sessionId 当前会话
     * @return 本会话所见的工具说明
     */
    public static com.openjiuwen.core.foundation.tool.schema.ToolInfo sessionView(
            final com.openjiuwen.core.foundation.tool.schema.ToolInfo tool, final String sessionId) {
        java.util.Optional<DynamicSpec> visible = tool == null ? java.util.Optional.empty()
                : visibleSpec(tool.getName(), sessionId);
        if (visible.isEmpty()) {
            return tool;
        }
        DynamicSpec spec = visible.get();
        return com.openjiuwen.core.foundation.tool.schema.ToolInfo.builder().name(tool.getName())
                .description(spec.description() + " (dynamic tool)").parameters(params(spec.inputSchema())).build();
    }

    private static Map<String, Object> params(final Map<String, Object> inputSchema) {
        Map<String, Object> params = new HashMap<>(inputSchema == null ? Map.of() : inputSchema);
        params.putIfAbsent("type", "object");
        return params;
    }

    // 会话目录名：会话 id 本身是安全文件名就原样用，否则用摘要
    static String ownerDirName(final String owner) {
        if (SAFE_OWNER.matcher(owner).matches()) {
            return owner;
        }
        try {
            return "s-" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(owner.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static Path specDir(final Path workspaceRoot, final String owner) {
        Path root = workspaceRoot.resolve(DYNAMIC_DIR);
        return owner.isEmpty() ? root : root.resolve(ownerDirName(owner));
    }

    // 重启后按需读回落盘的定义：.da-tools/ 下无会话上下文时建的，以及各会话目录里的（读不了的跳过）
    private static void loadPersisted(final Path workspaceRoot) {
        Path dir = workspaceRoot.resolve(DYNAMIC_DIR);
        if (!LOADED.add(dir) || !Files.isDirectory(dir)) {
            return;
        }
        loadSpecDir(dir);
        try (java.util.stream.Stream<Path> subdirs = Files.list(dir)) {
            subdirs.filter(Files::isDirectory).forEach(DaToolCreateTool::loadSpecDir);
        } catch (IOException ex) {
            // 目录读不了：只是不恢复
        }
    }

    @SuppressWarnings("unchecked")
    private static void loadSpecDir(final Path dir) {
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            files.filter(f -> f.toString().endsWith(".json") && !f.getFileName().toString().contains("-input-"))
                    .forEach(f -> {
                        try {
                            Map<String, Object> spec = JSON.readValue(f.toFile(), Map.class);
                            String name = f.getFileName().toString().replaceFirst("\\.json$", "");
                            String owner = String.valueOf(spec.getOrDefault("owner", ""));
                            REGISTRY.computeIfAbsent(name, key -> new java.util.concurrent.ConcurrentHashMap<>())
                                    .putIfAbsent(owner, new DynamicSpec(String.valueOf(spec.get("description")),
                                            spec.get("inputSchema") instanceof Map<?, ?> m
                                                    ? (Map<String, Object>) m : Map.of(), owner, dir));
                        } catch (IOException ex) {
                            // 坏文件不影响其余工具
                        }
                    });
        } catch (IOException ex) {
            // 目录读不了：只是不恢复
        }
    }

    /**
     * 把进程内已创建的动态工具挂到新装配的 agent 上（per-Task 模式下每个任务各建 agent）。每个名字挂一张卡，
     * 执行时按调用会话分派。
     *
     * @param sysOperation sysop 通道
     * @param workspaceRoot 工作目录根
     * @param mounter 上架动作
     */
    public static void mountRegistered(final SysOperation sysOperation, final Path workspaceRoot,
            final java.util.function.Consumer<com.openjiuwen.core.foundation.tool.Tool> mounter) {
        loadPersisted(workspaceRoot.toAbsolutePath().normalize());
        REGISTRY.forEach((name, owners) -> owners.values().stream().findFirst().ifPresent(spec -> mounter.accept(
                ToolCreateTool.buildDynamicTool(name, spec.description(), spec.inputSchema(), sysOperation,
                        workspaceRoot))));
    }

    /**
     * 清空进程内动态工具登记（测试隔离用——REGISTRY 为进程生命周期，
     * 测试直接 invoke 会把夹具名泄漏进同 JVM 后续装配面测试的工具清单；也用来模拟引擎重启）。
     */
    static void resetRegisteredForTest() {
        REGISTRY.clear();
        LOADED.clear();
    }

    /**
     * tool_create 工具本体。
     */
    public static final class ToolCreateTool extends com.openjiuwen.core.foundation.tool.Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "tool_create";

        private final SysOperation sysOperation;

        private final Path workspaceRoot;

        private volatile java.util.function.Consumer<com.openjiuwen.core.foundation.tool.Tool> mounter;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（动态工具的执行后端）
         * @param workspaceRoot 工作目录根（.da-tools/ 落此）
         */
        public ToolCreateTool(final SysOperation sysOperation, final Path workspaceRoot) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Create a new tool at runtime. The tool body is a shell script (run like the bash "
                            + "tool): it reads its input "
                            + "JSON from the file whose path is in $" + INPUT_ENV + " and prints a JSON object to "
                            + "stdout. The script runs in the session directory with /bin/sh (with bash when its "
                            + "first line is #!/bin/bash). As for the bash tool, the first command it runs must be an "
                            + "allowed command (e.g. python3, grep, awk, cat, echo; the shebang, comments and variable "
                            + "assignments before it do not count), and paths outside the session directory are "
                            + "refused. The tool is immediately available after "
                            + "creation, only in the current session (other sessions do not see it and may create "
                            + "their own tool with the same name), and is kept across restarts; creating it again "
                            + "with the same name in this session replaces it. Name must be snake_case starting with "
                            + "a lowercase letter and must not "
                            + "be the name of an existing built-in tool.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "name", Map.of("type", "string",
                                            "description", "Tool name (snake_case, e.g. my_api_lookup)"),
                                    "description", Map.of("type", "string",
                                            "description", "What the tool does (model uses this to "
                                                    + "decide when to call it)"),
                                    "script", Map.of("type", "string",
                                            "description", "Bash script body. Input JSON file path: $" + INPUT_ENV
                                                    + "; stdout = JSON output. Example: python -c \"import json,os; "
                                                    + "d=json.load(open(os.environ['" + INPUT_ENV + "'])); "
                                                    + "print(json.dumps({'sum': d['a'] + d['b']}))\""),
                                    "inputSchema", Map.of("type", "object",
                                            "description", "JSON Schema for the tool's input "
                                                    + "parameters (optional, kept as given)")),
                            "required", List.of("name", "description", "script")))
                    .build());
            this.sysOperation = sysOperation;
            this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        }

        /**
         * 执行创建：白名单＋内置名冲突检查→脚本落盘→LocalFunction 构造→即时上架（同名动态工具即替换）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=created/replaced/name/description/callable）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String name = ToolArgs.str(args.get("name"));
            String description = ToolArgs.str(args.get("description"));
            String script = ToolArgs.str(args.get("script"));
            java.util.Optional<String> problem = createProblem(name, description, script);
            if (problem.isPresent()) {
                return ToolArgs.fail(problem.orElseThrow());
            }
            java.util.Optional<ToolOutput> blocked =
                    DaWorkspaceRouting.blocked(sysOperation, DaSessionWorkspace.effectiveRoot(workspaceRoot));
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            Map<String, Object> inputSchema = args.get("inputSchema") instanceof Map<?, ?> schema
                    ? castToStringMap(schema) : Map.of();
            loadPersisted(workspaceRoot);
            String owner = DaSessionWorkspace.currentSessionId().orElse("");
            Map<String, DynamicSpec> owners = REGISTRY.get(name);
            boolean isReplacing = owners != null && owners.containsKey(owner);
            // 别的会话建过的同名动态工具不算占用；内置工具的名字不能用
            if ((owners == null || owners.isEmpty()) && Runner.resourceMgr().getTool(name) != null) {
                return ToolArgs.fail("tool name already used by an existing tool: " + name + " (choose another name)");
            }
            Path dynamicDir = specDir(workspaceRoot, owner);
            try {
                Files.createDirectories(dynamicDir);
                Files.writeString(dynamicDir.resolve(name + ".sh"), script, StandardCharsets.UTF_8);
                JSON.writeValue(dynamicDir.resolve(name + ".json").toFile(),
                        Map.of("description", description, "inputSchema", inputSchema, "owner", owner));
            } catch (IOException ex) {
                return ToolArgs.fail("script write failed: " + ex.getMessage());
            }
            REGISTRY.computeIfAbsent(name, key -> new java.util.concurrent.ConcurrentHashMap<>())
                    .put(owner, new DynamicSpec(description, inputSchema, owner, dynamicDir));
            return mountCreated(name, description, inputSchema, isReplacing);
        }

        // 建前检查（依次：必填、名称格式、脚本长度、执行时的脚本规则）；返回报错文本，没有问题为空
        private java.util.Optional<String> createProblem(final String name, final String description,
                final String script) {
            if (name.isBlank() || description.isBlank() || script.isBlank()) {
                return java.util.Optional.of("name, description, and script are required");
            }
            if (!name.matches(NAME_PATTERN)) {
                return java.util.Optional.of("tool name must match " + NAME_PATTERN
                        + " (lowercase snake_case starting with a letter)");
            }
            if (script.length() > MAX_SCRIPT_CHARS) {
                return java.util.Optional.of("script exceeds " + MAX_SCRIPT_CHARS + " chars limit");
            }
            return precheck(script);
        }

        /**
         * 脚本按执行时的规则注定建不成的原因（命令白名单、越界路径）。建工具时查一遍，免得建好后一调就报错、模型据此
         * 记下错误经验；权限宿主在确认前也调它，免得先弹确认、允许后才报错。
         *
         * @param script 脚本全文
         * @return 报错文字（带“工具没建成”的后缀）；脚本为空或没有问题时为空
         */
        public java.util.Optional<String> precheck(final String script) {
            if (script == null || script.isBlank()) {
                return java.util.Optional.empty();
            }
            return DaToolScriptGate.problem(script, sysOperation, workspaceRoot)
                    .map(problem -> problem + NOT_CREATED_SUFFIX);
        }

        // 新建的工具即时上架（绑定了上架动作时），并告诉模型能否直接调用
        private ToolOutput mountCreated(final String name, final String description,
                final Map<String, Object> inputSchema, final boolean isReplacing) {
            java.util.function.Consumer<com.openjiuwen.core.foundation.tool.Tool> mount = mounter;
            if (mount != null) {
                mount.accept(buildDynamicTool(name, description, inputSchema, sysOperation, workspaceRoot));
            }
            // 告诉模型可以直接调用（同原版 DA）：不说的话模型建好工具后会改用 bash 跑脚本
            String message = mount != null
                    ? "Tool \"" + name + "\" created and registered. You can now call " + name
                            + " directly as a tool (no need to run its script with bash)."
                    : "Tool \"" + name + "\" created and registered; it is available as a tool from the next turn.";
            return ToolOutput.builder().success(true)
                    .data(Map.of("created", true, "replaced", isReplacing, "name", name, "description", description,
                            "callable", mount != null, "message", message))
                    .build();
        }

        /**
         * 绑定上架动作：创建成功后立即把新工具挂到当前 agent（装配期调用）。
         *
         * @param mounter 上架动作
         */
        public void bindMounter(final java.util.function.Consumer<com.openjiuwen.core.foundation.tool.Tool> mounter) {
            this.mounter = mounter;
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }

        /**
         * 构造动态工具的 LocalFunction（tool_create 内部与测试共用）。执行时按调用会话找该会话自己的定义与脚本
         * （同名工具各会话互不影响）。
         *
         * @param name 工具名
         * @param description 描述
         * @param inputSchema JSON Schema Map（可为 null；原样作为入参声明，缺 type 时补 object）
         * @param sysOperation sysop 通道
         * @param workspaceRoot 工作目录根
         * @return 可上架的 LocalFunction
         */
        public static LocalFunction buildDynamicTool(final String name, final String description,
                final Map<String, Object> inputSchema, final SysOperation sysOperation,
                final Path workspaceRoot) {
            ToolCard card = ToolCard.builder()
                    .id(name).name(name)
                    .description(description + " (dynamic tool)")
                    .inputParams(params(inputSchema))
                    .build();
            Path root = workspaceRoot.toAbsolutePath().normalize();
            return new LocalFunction(card, inputs -> {
                try {
                    return executeDynamic(name, inputs, sysOperation, root);
                } catch (IOException ex) {
                    return ToolArgs.fail("dynamic tool IO failed: " + ex.getMessage());
                }
            }) {
                // 卡片入参只是挂载时某个会话的定义；不按它格式化、校验（core 会补默认值、查必填），
                // 由 executeDynamic 按调用会话自己的定义来
                @Override
                protected Object invokeInternal(final Map<String, Object> inputs, final Map<String, Object> kwargs) {
                    Object session = kwargs == null ? null : kwargs.get("session");
                    Object previous = com.openjiuwen.core.session.SessionContextHolder.getCurrentSession();
                    try {
                        if (session != null) {
                            com.openjiuwen.core.session.SessionContextHolder.setCurrentSession(session);
                        }
                        return getFunc().apply(inputs == null ? Map.of() : inputs);
                    } finally {
                        com.openjiuwen.core.session.SessionContextHolder.restoreCurrentSession(previous);
                    }
                }

                @Override
                protected java.util.Iterator<Object> streamInternal(final Map<String, Object> inputs,
                        final Map<String, Object> kwargs) {
                    return List.of(invokeInternal(inputs, kwargs)).iterator();
                }
            };
        }

        // 入参文件路径经环境变量传给脚本（不改写脚本文本）；执行前按脚本语义查命令白名单、越界路径与联网开关
        private static ToolOutput executeDynamic(final String name, final Map<String, Object> inputs,
                final SysOperation sysOperation, final Path workspaceRoot) throws IOException {
            Map<String, Object> args = new java.util.LinkedHashMap<>(inputs == null ? Map.of() : inputs);
            String session = DaSessionWorkspace.currentSessionId().orElse(ToolArgs.str(args.get(
                    com.openjiuwen.da.toolcontext.DaToolContextRail.RESERVED_SESSION_KEY)));
            args.keySet().removeIf(key -> key.startsWith(RESERVED_PREFIX));
            loadPersisted(workspaceRoot);
            java.util.Optional<DynamicSpec> visible = visibleSpec(name, session);
            if (visible.isEmpty()) {
                return ToolArgs.fail("Tool " + name + " is not available: it was created in another session");
            }
            DynamicSpec spec = visible.get();
            args = com.openjiuwen.core.common.utils.SchemaUtils.formatWithSchema(args, params(spec.inputSchema()));
            Path dynamicDir = spec.dir();
            String script = Files.readString(dynamicDir.resolve(name + ".sh"), StandardCharsets.UTF_8);
            java.util.Optional<String> problem = DaToolScriptGate.problem(script, sysOperation, workspaceRoot)
                    .or(() -> DaToolScriptGate.networkProblem(script));
            if (problem.isPresent()) {
                return ToolArgs.fail(problem.orElseThrow());
            }
            DaWorkspaceRouting routing = DaWorkspaceRouting.of(sysOperation);
            String cwd = DaSessionWorkspace.effectiveWorkDir(workspaceRoot.toString());
            java.util.Optional<String> blocked = routing.prepare(Path.of(cwd));
            if (blocked.isPresent()) {
                return ToolArgs.fail(blocked.orElseThrow());
            }
            // 入参文件写在脚本执行的地方：沙箱态写进沙箱
            Path inputFile = dynamicDir.resolve(name + "-input-" + System.nanoTime() + ".json");
            routing.writeTransient(inputFile, JSON.writeValueAsString(args));
            try {
                ExecuteCmdResult result = DaToolScriptGate.channel(sysOperation).shell().executeCmd(script,
                        cwd,
                        DaBuiltinTools.BashCommandTool.DEFAULT_TIMEOUT_SECONDS,
                        Map.of(INPUT_ENV, inputFile.toString()), Map.of(),
                        DaToolScriptGate.shellType(script).orElse(null)).join();
                boolean isExecuted = result.getCode() == StatusCode.SUCCESS.getCode() && result.getData() != null;
                Integer exitCode = isExecuted ? result.getData().getExitCode() : null;
                if (!isExecuted || (exitCode != null && exitCode != 0)) {
                    return DaBuiltinTools.BashCommandTool.toOutput(result);
                }
                return ToolOutput.builder().success(true)
                        .data(parseJsonOutput(String.valueOf(result.getData().getStdout()))).build();
            } finally {
                routing.deleteTransient(inputFile);
            }
        }

        private static Object parseJsonOutput(final String stdout) {
            String trimmed = stdout.trim();
            if (trimmed.isEmpty()) {
                return Map.of();
            }
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(trimmed, Map.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                return Map.of("raw_output", trimmed);
            }
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> castToStringMap(final Map<?, ?> raw) {
            return (Map<String, Object>) raw;
        }
    }
}
