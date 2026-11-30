/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.agents.reactrails.toolkit.UnknownToolRail;
import com.openjiuwen.agents.toolguardrail.workspace.EditPrecheck;
import com.openjiuwen.agents.toolguardrail.workspace.ShellCommandPaths;
import com.openjiuwen.agents.toolguardrail.workspace.ShellLeadingCommand;
import com.openjiuwen.agents.toolguardrail.workspace.ShellNetworkCommands;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.da.tools.DaSessionWorkspace;
import com.openjiuwen.da.tools.DaSkillTools;
import com.openjiuwen.da.tools.DaToolCreateTool;
import com.openjiuwen.da.tools.DaWorkspaceRouting;
import com.openjiuwen.da.tools.ToolArgs;
import com.openjiuwen.da.tools.file.DaFileTools;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.ShellAst;
import com.openjiuwen.harness.security.ShellAstParseResult;
import com.openjiuwen.harness.security.ShellStructureFlags;
import com.openjiuwen.harness.security.TieredPolicy;
import com.openjiuwen.harness.security.ToolPermissionHost;
import com.openjiuwen.harness.security.ToolPermissionHost.PermissionSceneDecision;
import com.openjiuwen.harness.security.ToolPermissionHost.PermissionSceneHookInput;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * DA 的工具权限宿主：把 core 权限引擎的工作区对齐到 DA 工作区根，并在引擎判定前处理 DA 自有工具。
 *
 * <p>背景（core 0.1.17）：权限引擎对工作区外路径缺省 ask，并把含管道、&amp;&amp; 等操作符的命令一律升为 ask；
 * 缺省工作区取进程当前目录，与 DA 的 {@code deepanalyze.workspace.root} 不一致；Windows 开关（dir /b）被当成
 * 绝对路径。工具级别为 allow 时仍会频繁转成确认中断。</p>
 *
 * <p>场景钩子的裁定（返回 null 即交回引擎，ask / deny 的既有语义不变）：</p>
 * <ul>
 * <li>DA 文件、推送工具：工具自带工作区守卫（词法 + 真实路径），越界返回工具错误；策略级别为
 * allow 时直接放行，不再经 core 的路径检查转成中断；</li>
 * <li>bash / powershell：首个命令不在 sysop 命令白名单里、命令里出现会话工作区外的路径即拒绝（返回工具错误、
 * 任务继续）；Windows 的 /x 开关不算路径；策略级别为 allow 时放行（含工作区内的管道、&amp;&amp; 与只做重定向的命令）；</li>
 * <li>其余情况（级别为 ask / deny、命令替换等结构性兜底、内置高危规则）交回引擎。</li>
 * </ul>
 *
 * @since 0.1.3
 */
public final class DaPermissionHost {
    /** 自带工作区守卫的 DA 工具（策略 allow 时不再经 core 路径检查）。 */
    static final Set<String> SELF_GUARDED_TOOLS = Set.of("read_file", "write_file", "edit_file", "glob", "grep",
            "list_files", "notebook_read", "push_content", "push_file", "list_pushed_content");

    /** 命令类工具（命令文本里的路径由本宿主检查）。 */
    static final Set<String> SHELL_TOOLS = Set.of("bash", "powershell");

    /** core 结构兜底（重定向等）把 allow 升为 ask 时的规则名前缀（TieredPolicy.applyShellAstFloor）。 */
    static final String STRUCTURE_GUARD_RULE = "tiered_policy:shell_ast:structure_guard|";

    private static final Set<String> READ_ONLY_BASH_COMMANDS = Set.of("ls", "cat", "head", "grep", "wc");

    private static final String ACTION_APPROVE = "approve";

    private static final String ACTION_REJECT = "reject";

    private static final String OUTSIDE_MESSAGE =
            "[PERMISSION_DENIED] path outside the workspace root is not allowed: ";

    // 沙箱态 edit_file 预检要先把文件整份下载下来：超过这个大小不预检，交给工具自己判
    private static final long SANDBOX_EDIT_PRECHECK_MAX_BYTES = 10L * 1024 * 1024;

    private DaPermissionHost() {
    }

    /**
     * 构造权限宿主。
     *
     * @param baseRoot DA 工作区基础根（会话目录的父目录）
     * @param shellAllowlist sysop 执行命令时用的白名单（LOCAL 模式下 core 只认命令行的第一个词）；空表不预检
     * @return 已装配工作区解析与场景钩子的宿主
     */
    public static ToolPermissionHost create(final Path baseRoot, final List<String> shellAllowlist) {
        return create(baseRoot, shellAllowlist, null);
    }

    /**
     * 构造权限宿主（确认前预检按文件与命令类工具的执行去处查文件：沙箱态查沙箱里的）。
     *
     * @param baseRoot DA 工作区基础根（会话目录的父目录）
     * @param shellAllowlist sysop 执行命令时用的白名单（LOCAL 模式下 core 只认命令行的第一个词）；空表不预检
     * @param workspaceChannel 文件与命令类工具的执行通道（null 按本地）
     * @return 已装配工作区解析与场景钩子的宿主
     */
    public static ToolPermissionHost create(final Path baseRoot, final List<String> shellAllowlist,
            final SysOperation workspaceChannel) {
        Path root = baseRoot.toAbsolutePath().normalize();
        List<String> allowlist = shellAllowlist == null ? List.of() : List.copyOf(shellAllowlist);
        ToolPermissionHost host = new ToolPermissionHost();
        host.setWorkspaceDirResolver(() -> root);
        host.setPermissionSceneHook(input -> CompletableFuture.completedFuture(
                decide(input, root, allowlist, DaWorkspaceRouting.of(workspaceChannel)).orElse(null)));
        return host;
    }

    /**
     * 命令或脚本里写死的第一个会话工作区外路径（bash 与动态工具脚本同一规则：命令词与引号里的代码、
     * heredoc 正文都查）。
     *
     * @param text 命令行或脚本
     * @param baseRoot 工作区基础根（越界按当前会话目录判）
     * @return 越界的路径；没有为空
     */
    public static Optional<String> outsidePath(final String text, final Path baseRoot) {
        return ShellCommandPaths.firstOutsidePathIncludingCode(text, DaSessionWorkspace.effectiveRoot(baseRoot));
    }

    /**
     * 越界路径的报错（bash 与动态工具脚本同一句）。
     *
     * @param path 越界的路径
     * @return 报错文字
     */
    public static String outsideMessage(final String path) {
        return OUTSIDE_MESSAGE + path;
    }

    // Windows 上含 POSIX 命令的命令行交给 Git Bash 执行，/b 一类开关在那里是根下路径：bash 的报错另给改写提示
    static String outsideMessage(final String command, final String token) {
        if (ShellCommandPaths.isWindowsSwitch(token) && ShellCommandPaths.runsInPosixShell(command)) {
            return outsideMessage(token) + " (this command line contains a POSIX command, so it runs in a"
                    + " POSIX shell where " + token + " is a path, not a switch; use POSIX options only, or"
                    + " split the Windows command into its own call)";
        }
        return outsideMessage(token);
    }

    /**
     * 会话关了联网时，命令或脚本里第一处联网用法的报错（bash 与动态工具脚本同一规则）。
     *
     * @param text 命令行或脚本
     * @param subject 报错里的主语（command / script）
     * @return 报错文字；会话开着联网或没有联网用法时为空
     */
    public static Optional<String> networkProblem(final String text, final String subject) {
        return DaToolContextHolder.get().filter(context -> !context.webSearch())
                .flatMap(context -> ShellNetworkCommands.firstNetworkUse(text))
                .map(use -> "[PERMISSION_DENIED] web access is turned off for this session; the " + subject
                        + " uses " + use + ", which reaches the network. Answer from the knowledge base or ask the "
                        + "user to turn web access on");
    }

    /**
     * 场景裁定（包可见：单测直接调用）。
     *
     * @param input 钩子入参
     * @param baseRoot 工作区基础根
     * @param shellAllowlist sysop 命令白名单；空表不预检
     * @return approve / reject；空表示交回引擎（钩子按 null 交回）
     */
    static Optional<PermissionSceneDecision> decide(final PermissionSceneHookInput input, final Path baseRoot,
            final List<String> shellAllowlist) {
        return decide(input, baseRoot, shellAllowlist, DaWorkspaceRouting.of(null));
    }

    /**
     * 场景裁定（带执行去处）。
     *
     * @param input 钩子入参
     * @param baseRoot 工作区基础根
     * @param shellAllowlist sysop 命令白名单；空表不预检
     * @param routing 文件与命令类工具的执行去处
     * @return approve / reject；空表示交回引擎（钩子按 null 交回）
     */
    static Optional<PermissionSceneDecision> decide(final PermissionSceneHookInput input, final Path baseRoot,
            final List<String> shellAllowlist, final DaWorkspaceRouting routing) {
        String tool = input.normalizedToolName();
        Map<String, Object> args = input.toolArgs() == null ? Map.of() : input.toolArgs();
        boolean isShell = SHELL_TOOLS.contains(tool);
        Optional<PermissionSceneDecision> early = precheckBeforeConfirm(input, tool, args, baseRoot, routing)
                .or(() -> isShell ? shellRejection(ToolArgs.str(args.get("command")), baseRoot, shellAllowlist)
                        : Optional.empty());
        if (early.isPresent() || !isShell && !SELF_GUARDED_TOOLS.contains(tool)) {
            return early;
        }
        // push_content 在 actrule 里是 ask：只有 type=file（与 push_file 一样把文件推给用户）交回引擎确认，其余直接放行
        if ("push_content".equals(tool) && !"file".equals(args.get("type"))) {
            return Optional.of(new PermissionSceneDecision(ACTION_APPROVE, null));
        }
        if (!(input.engine() instanceof PermissionEngine engine)) {
            return Optional.empty();
        }
        TieredPolicy.PermissionDecision decision = TieredPolicy.evaluateTieredPolicy(engine.getConfig(), tool, args);
        String command = ToolArgs.str(args.get("command"));
        boolean shouldApprove = decision.permission() == PermissionLevel.ALLOW
                || isShell && isRedirectOnlyEscalation(decision, command)
                || isReadOnlyBashApproval(decision, tool, command);
        return shouldApprove ? Optional.of(new PermissionSceneDecision(ACTION_APPROVE, null)) : Optional.empty();
    }

    // 确认前预检（注定失败的调用不先弹确认）：按下列先后顺序逐项检查，命中第一项即返回；都不命中返回空
    private static Optional<PermissionSceneDecision> precheckBeforeConfirm(final PermissionSceneHookInput input,
            final String tool, final Map<String, Object> args, final Path baseRoot, final DaWorkspaceRouting routing) {
        return unknownToolRejection(input, tool)
                .or(() -> outsideWriteRejection(tool, args, baseRoot))
                .or(() -> pushFileRejection(tool, args, baseRoot, routing))
                .or(() -> toolCreateRejection(tool, args))
                .or(() -> skillCreateRejection(tool, args))
                .or(() -> editProblemRejection(tool, args, baseRoot, routing))
                .or(() -> listConnectionsApproval(tool, args));
    }

    private static PermissionSceneDecision reject(final String message) {
        return new PermissionSceneDecision(ACTION_REJECT, message);
    }

    // 未挂载的工具名：直接回工具错误，不进入“缺省 ask”的权限确认
    private static Optional<PermissionSceneDecision> unknownToolRejection(final PermissionSceneHookInput input,
            final String tool) {
        return input.ctx() instanceof CallbackContext callback && callback.getAgent() != null
                ? UnknownToolRail.unknownToolMessage(callback.getAgent().getAgent(), tool).map(DaPermissionHost::reject)
                : Optional.empty();
    }

    // 写到工作区外或推送保留区的 write_file / edit_file：与工具自身的越界判断同一套规则
    private static Optional<PermissionSceneDecision> outsideWriteRejection(final String tool,
            final Map<String, Object> args, final Path baseRoot) {
        if (("write_file".equals(tool) || "edit_file".equals(tool)) && args.get("path") instanceof String path
                && !path.isBlank()
                && DaFileTools.resolveWithinRoot(DaSessionWorkspace.effectiveRoot(baseRoot), path).isEmpty()) {
            return Optional.of(reject(outsideMessage(path)));
        }
        return Optional.empty();
    }

    // 推送工作区外或不存在的文件：报错与 push_file 自身一致。沙箱态文件在沙箱里；本地有的（对话附件等）
    // 执行时会先同步进沙箱，也算存在
    private static Optional<PermissionSceneDecision> pushFileRejection(final String tool,
            final Map<String, Object> args, final Path baseRoot, final DaWorkspaceRouting routing) {
        if ("push_file".equals(tool) && args.get("filePath") instanceof String filePath && !filePath.isBlank()) {
            Optional<Path> source = DaFileTools.resolveWithinRoot(DaSessionWorkspace.effectiveRoot(baseRoot),
                    filePath);
            if (source.isEmpty()) {
                return Optional.of(reject("Access denied: filePath outside the session workspace. push_file is "
                        + "sandboxed to the session workspace."));
            }
            if (routing.mode() == DaWorkspaceRouting.Mode.NOT_CONFIGURED) {
                return Optional.of(reject(DaWorkspaceRouting.NOT_CONFIGURED_MESSAGE));
            }
            Path file = source.orElseThrow();
            if (!Files.isRegularFile(file) && !(routing.isSandbox() && routing.isRegularFile(file))) {
                return Optional.of(reject("File not found: " + filePath));
            }
        }
        return Optional.empty();
    }

    // 建不成的 tool_create 脚本（首个命令不在白名单、写死工作区外路径）：与建工具时调用同一个实例方法
    private static Optional<PermissionSceneDecision> toolCreateRejection(final String tool,
            final Map<String, Object> args) {
        return DaToolCreateTool.ToolCreateTool.TOOL_ID.equals(tool) && args.get("script") instanceof String script
                && Runner.resourceMgr().getTool(tool) instanceof DaToolCreateTool.ToolCreateTool creator
                ? creator.precheck(script).map(DaPermissionHost::reject) : Optional.empty();
    }

    // 建不成的 skill_create（缺字段、名称不合规则、同名已存在）
    private static Optional<PermissionSceneDecision> skillCreateRejection(final String tool,
            final Map<String, Object> args) {
        return DaSkillTools.SkillCreateTool.TOOL_ID.equals(tool)
                && Runner.resourceMgr().getTool(tool) instanceof DaSkillTools.SkillCreateTool skillCreate
                ? skillCreate.precheck(args).map(DaPermissionHost::reject) : Optional.empty();
    }

    // 必然失败的替换（找不到 / 不唯一）
    private static Optional<PermissionSceneDecision> editProblemRejection(final String tool,
            final Map<String, Object> args, final Path baseRoot, final DaWorkspaceRouting routing) {
        return "edit_file".equals(tool) ? editProblem(args, baseRoot, routing).map(DaPermissionHost::reject)
                : Optional.empty();
    }

    // db_query 只列出当前连接（connectionId=list）不读写任何库数据，不必确认
    private static Optional<PermissionSceneDecision> listConnectionsApproval(final String tool,
            final Map<String, Object> args) {
        if ("db_query".equals(tool) && "list".equals(args.get("connectionId"))) {
            return Optional.of(new PermissionSceneDecision(ACTION_APPROVE, null));
        }
        return Optional.empty();
    }

    // bash / powershell 的确认前预检：白名单、工作区外路径（引号里的代码与 heredoc 正文也查）、联网开关，
    // 按此顺序命中第一项即拒绝；都不命中返回空
    private static Optional<PermissionSceneDecision> shellRejection(final String command, final Path baseRoot,
            final List<String> shellAllowlist) {
        return commandOutsideAllowlist(command, shellAllowlist).map(prefix -> allowlistMessage(prefix, shellAllowlist))
                .or(() -> outsidePath(command, baseRoot).map(token -> outsideMessage(command, token)))
                .or(() -> networkProblem(command, "command"))
                .map(DaPermissionHost::reject);
    }

    // 级别本为 allow、只因重定向被 core 结构兜底升为 ask（规则名带 structure_guard 前缀）：命令里的路径已逐词
    // 确认在工作区内，放行；命令替换、进程替换、heredoc 仍交回引擎确认
    static boolean isRedirectOnlyEscalation(final TieredPolicy.PermissionDecision decision, final String command) {
        if (decision.permission() != PermissionLevel.ASK || decision.matchedRule() == null
                || !decision.matchedRule().startsWith(STRUCTURE_GUARD_RULE)) {
            return false;
        }
        ShellStructureFlags flags = ShellAst.parseShellForPermission(command).getFlags();
        return !flags.hasCommandSubstitution() && !flags.hasProcessSubstitution() && !flags.hasHeredoc();
    }

    private static boolean isReadOnlyBashApproval(final TieredPolicy.PermissionDecision decision, final String tool,
            final String command) {
        if (!"bash".equals(tool) || decision.permission() != PermissionLevel.ASK) {
            return false;
        }
        ShellAstParseResult parsed = ShellAst.parseShellForPermission(command);
        ShellStructureFlags flags = parsed.getFlags();
        if (!"simple".equals(parsed.getKind()) || parsed.getSubcommands().size() != 1
                || flags.hasRiskyStructure() || flags.hasActualOperatorNodes() || hasShellBackgroundOperator(command)) {
            return false;
        }
        List<String> argv = parsed.getSubcommands().get(0).getArgv();
        return !argv.isEmpty() && READ_ONLY_BASH_COMMANDS.contains(argv.get(0))
                && argv.stream().noneMatch(token -> token.contains("$") || "&".equals(token));
    }

    // Core 的 AST 会把紧邻参数的单 & 折进 argv；回到原始命令识别未引用、未转义的后台操作符
    private static boolean hasShellBackgroundOperator(final String command) {
        boolean singleQuoted = false;
        boolean doubleQuoted = false;
        for (int index = 0; index < command.length(); index++) {
            char current = command.charAt(index);
            if (current == '\\' && !singleQuoted) {
                index++;
            }
            if (current == '\'' && !doubleQuoted) {
                singleQuoted = !singleQuoted;
            }
            if (current == '"' && !singleQuoted) {
                doubleQuoted = !doubleQuoted;
            }
            if (current == '&' && !singleQuoted && !doubleQuoted) {
                if (index + 1 < command.length() && command.charAt(index + 1) == '&') {
                    index++;
                } else {
                    return true;
                }
            }
        }
        return false;
    }

    // 与 core LocalShellOperation.checkAllowlist 同一规则：只看命令行的第一个词
    static Optional<String> commandOutsideAllowlist(final String command, final List<String> allowlist) {
        if (allowlist == null || allowlist.isEmpty() || command == null || command.isBlank()) {
            return Optional.empty();
        }
        String prefix = command.trim().split("\\s+")[0];
        return ShellLeadingCommand.isAllowed(prefix, allowlist) ? Optional.empty() : Optional.of(prefix);
    }

    static String allowlistMessage(final String prefix, final List<String> allowlist) {
        return "[PERMISSION_DENIED] command not allowed by allowlist: " + prefix + ". The first word of the command"
                + " line must be one of the allowed commands (" + String.join(", ", allowlist.stream().limit(16)
                .toList()) + (allowlist.size() > 16 ? ", ..." : "") + "); for other programs use python3"
                + " (for example python3 -c with sqlite3 / subprocess) or a DA tool";
    }

    private static Optional<String> editProblem(final Map<String, Object> args, final Path baseRoot,
            final DaWorkspaceRouting routing) {
        Optional<Path> file = DaFileTools.resolveWithinRoot(DaSessionWorkspace.effectiveRoot(baseRoot),
                String.valueOf(args.getOrDefault("path", "")));
        if (file.isEmpty() || !(args.get("old_string") instanceof String old)) {
            return Optional.empty();
        }
        try {
            Optional<String> content = currentContent(file.orElseThrow(), routing);
            return content.isPresent() ? EditPrecheck.problem(content.orElseThrow(), old,
                    Boolean.TRUE.equals(args.get("replace_all")), String.valueOf(args.get("path"))) : Optional.empty();
        } catch (IOException | RuntimeException ex) {
            return Optional.empty();
        }
    }

    // edit_file 将要改的那份内容：本地态读本地；沙箱态读沙箱里的，沙箱里还没有（尚未同步的本地输入）才读本地；
    // 没配沙箱地址时不预检（工具会直接拒绝）
    private static Optional<String> currentContent(final Path file, final DaWorkspaceRouting routing)
            throws IOException {
        if (routing.mode() == DaWorkspaceRouting.Mode.NOT_CONFIGURED) {
            return Optional.empty();
        }
        if (routing.isSandbox()) {
            java.util.OptionalLong size = routing.fileSize(file);
            if (size.isPresent()) {
                return size.getAsLong() > SANDBOX_EDIT_PRECHECK_MAX_BYTES ? Optional.empty()
                        : Optional.of(new String(routing.readBytes(file), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return Files.isRegularFile(file) ? Optional.of(Files.readString(file)) : Optional.empty();
    }
}
