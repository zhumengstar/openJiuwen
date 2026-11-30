/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.agents.toolguardrail.workspace.WorkspacePaths;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.sysop.BaseShellOperation.ShellType;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 通道① core 复用的语义增强薄包装族——bash / list_files / sleep / powershell。
 *
 * <p>bash 走 sysop 单通道（沙箱治理裁定：通道恒在、模式是部署投影——
 * LOCAL/SANDBOX 由配置定，工具契约面不变）；timeout 为 TS 契约参数
 * （默认 30s，上限默认 120s、可经 BASH_TOOL_MAX_TIMEOUT_SECONDS 调整）；
 * 输出护栏由通道内建承载。list_files 支持递归、目录以 '/' 后缀标记、
 * 截断以标记与计数显式暴露；sleep 时长钳制 1-1800s。list_files/sleep 为
 * 进程内实现（core 无对应原语）。</p>
 *
 * @since 0.1.3
 */
public final class DaBuiltinTools {
    private DaBuiltinTools() {
    }

    /**
     * bash——Shell 命令执行（sysop 单通道：LOCAL/SANDBOX 模式由部署配置定）。
     *
     * <p>timeout 为 TS 契约参数（默认 30s；上限默认 120s，可经环境变量
     * {@code BASH_TOOL_MAX_TIMEOUT_SECONDS} 调整——对齐 Python 正装的可调机制）；
     * 输出护栏由通道内建承载（超时被杀仍带部分输出，正装同语义）。</p>
     */
    public static final class BashCommandTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "bash";

        /** 超时缺省值（秒，TS 契约；族内共享）。 */
        static final int DEFAULT_TIMEOUT_SECONDS = 30;

        /** stdout / stderr 各自交给模型的上限（字符）。 */
        static final int MAX_OUTPUT_CHARS = 30_000;

        /** 超时上限缺省值（秒，TS 契约；env 可调）。 */
        private static final int DEFAULT_MAX_TIMEOUT_SECONDS = 120;

        /** 超时上限环境变量（对齐 Python 正装命名族）。 */
        private static final String MAX_TIMEOUT_ENV = "BASH_TOOL_MAX_TIMEOUT_SECONDS";

        private final SysOperation sysOperation;

        private final String workDir;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（恒在场——LOCAL/SANDBOX 由配置定）
         * @param workDir 工作目录（命令的 cwd，工作目录根）
         */
        public BashCommandTool(final SysOperation sysOperation, final String workDir) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Execute a shell command in the workspace root. timeout is in "
                            + "seconds (default 30, clamped to a deployment-adjustable max); "
                            + "stdout/stderr are capped by the channel; a timed-out command "
                            + "still returns the output collected before the kill.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "command", Map.of("type", "string",
                                            "description", "Shell command to execute"),
                                    "timeout", Map.of("type", "integer",
                                            "description", "Timeout in seconds (default 30)")),
                            "required", List.of("command")))
                    .build());
            this.sysOperation = sysOperation;
            this.workDir = workDir;
        }

        /**
         * 执行命令：非法超时拒绝，经 sysop 通道前台执行。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（通道产物：exitCode/stdout/stderr 等）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String command = ToolArgs.str(args.get("command"));
            if (command.isBlank()) {
                return ToolOutput.builder().success(false).error("command is required").build();
            }
            Integer timeoutSec = args.get("timeout") instanceof Number n ? n.intValue() : null;
            if (timeoutSec != null && timeoutSec <= 0) {
                return ToolOutput.builder().success(false)
                        .error("timeout must be a positive number of seconds").build();
            }
            int effective = timeoutSec == null ? DEFAULT_TIMEOUT_SECONDS
                    : Math.min(timeoutSec, resolveMaxTimeoutSeconds());
            String cwd = DaSessionWorkspace.effectiveWorkDir(workDir);
            java.util.Optional<ToolOutput> blocked = DaWorkspaceRouting.blocked(sysOperation, Path.of(cwd));
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            return DaToolContextRegistry.awaitUnlessCancelled(() -> sysOperation.shell()
                    .executeCmd(command, cwd, effective, Map.of(), Map.of()))
                    .map(BashCommandTool::toOutput).orElseGet(BashCommandTool::cancelledOutput);
        }

        static ToolOutput cancelledOutput() {
            return ToolOutput.builder().success(false)
                    .error("cancelled by user; the command may keep running until its timeout").build();
        }

        // 非零退出码记为失败。失败时 core 只把错误文本交给模型，非零退出 / 超时被杀时的部分输出放进错误文本，
        // 不静默丢弃；成功时输出在 data 里
        static ToolOutput toOutput(final ExecuteCmdResult result) {
            var run = result.getData();
            if (run == null) {
                return ToolOutput.builder().success(false).error(String.valueOf(result.getMessage())).build();
            }
            String stdout = capOutput(java.util.Objects.toString(run.getStdout(), ""));
            String stderr = capOutput(java.util.Objects.toString(run.getStderr(), ""));
            boolean isExecuted = result.getCode() == StatusCode.SUCCESS.getCode();
            boolean ok = isExecuted && (run.getExitCode() == null || run.getExitCode() == 0);
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("command", run.getCommand());
            data.put("exitCode", run.getExitCode());
            data.put("stdout", stdout);
            data.put("stderr", stderr);
            String error = ok ? null : (isExecuted ? "command exited with code " + run.getExitCode()
                    : String.valueOf(result.getMessage())) + (stderr.isBlank() ? "" : "\nstderr:\n" + stderr)
                    + (stdout.isBlank() ? "" : "\nstdout:\n" + stdout);
            return ToolOutput.builder().success(ok).data(data).error(error).build();
        }

        // 大输出首尾保留：整段交给模型时会被上下文卸载成取不回的句柄
        static String capOutput(final String text) {
            if (text.length() <= MAX_OUTPUT_CHARS) {
                return text;
            }
            int tail = MAX_OUTPUT_CHARS / 3;
            int head = MAX_OUTPUT_CHARS - tail;
            return text.substring(0, head) + "\n[... " + (text.length() - head - tail)
                    + " chars omitted; redirect to a file and read it in pages if you need all of it ...]\n"
                    + text.substring(text.length() - tail);
        }

        private static int resolveMaxTimeoutSecondsForTest() {
            return resolveMaxTimeoutSeconds();
        }

        private static int resolveMaxTimeoutSeconds() {
            String raw = System.getenv(MAX_TIMEOUT_ENV);
            if (raw == null || raw.isBlank()) {
                return DEFAULT_MAX_TIMEOUT_SECONDS;
            }
            try {
                return Math.max(1, Integer.parseInt(raw.trim()));
            } catch (NumberFormatException ex) {
                return DEFAULT_MAX_TIMEOUT_SECONDS;
            }
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * list_files——目录列表（非递归按字母序；递归带截断标记与计数）。
     */
    public static final class ListFilesTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "list_files";

        /** 返回条目上限（超出以 truncated / total 暴露）。 */
        private static final int MAX_ENTRIES = 500;

        private final com.openjiuwen.core.sysop.SysOperation sysOperation;

        private final Path root;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（枚举经通道——P2b）
         * @param root 工作目录根（边界）
         */
        public ListFilesTool(final com.openjiuwen.core.sysop.SysOperation sysOperation, final Path root) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("List directory contents. Directories are suffixed with '/'. "
                            + "Non-recursive by default; set recursive=true for a walk.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string",
                                            "description", "Directory relative to the root "
                                                    + "(optional, defaults to the root)"),
                                    "recursive", Map.of("type", "boolean",
                                            "description", "Recurse into subdirectories "
                                                    + "(default false)")),
                            "required", List.of()))
                    .build());
            this.sysOperation = sysOperation;
            this.root = root.toAbsolutePath().normalize();
        }

        /**
         * 列目录：边界校验→非递归（字母序）或递归（收集-截断-标记）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=total/truncated/files）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String relative = ToolArgs.str(args.get("path"));
            Path sessionRoot = DaSessionWorkspace.effectiveRoot(this.root);
            java.util.Optional<ToolOutput> blocked = DaWorkspaceRouting.blocked(sysOperation, sessionRoot);
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            Path dir = relative.isBlank() ? sessionRoot : sessionRoot.resolve(relative).normalize();
            java.util.Optional<ToolOutput> rejected = checkDirectory(sessionRoot, dir, relative);
            if (rejected.isPresent()) {
                return rejected.orElseThrow();
            }
            return list(sessionRoot, dir, args.get("recursive") instanceof Boolean b && b);
        }

        // 列目录前的校验：在工作区内、存在、不是推送保留区；会话工作区还没建时按空目录建好
        private java.util.Optional<ToolOutput> checkDirectory(final Path sessionRoot, final Path dir,
                final String relative) {
            DaWorkspaceRouting routing = DaWorkspaceRouting.of(sysOperation);
            if (!dir.startsWith(sessionRoot) || !WorkspacePaths.isRealPathInside(sessionRoot, dir)) {
                return java.util.Optional.of(ToolOutput.builder().success(false)
                        .error("path outside the workspace root is not allowed").build());
            }
            if (relative.isBlank() && !routing.isSandbox() && !Files.exists(dir)) {
                // 会话工作区还没写过文件、目录未建：按空目录列出，不报 "directory not found: "
                try {
                    Files.createDirectories(dir);
                } catch (java.io.IOException e) {
                    return java.util.Optional.of(ToolOutput.builder().success(false)
                            .error("workspace root is not available").build());
                }
            }
            if (!routing.isDirectory(dir)) {
                return java.util.Optional.of(ToolOutput.builder().success(false)
                        .error("directory not found: " + relative).build());
            }
            if (DaSessionWorkspace.targetsPushArea(sessionRoot, dir)) {
                return java.util.Optional.of(ToolOutput.builder().success(false)
                        .error("path is a reserved area and not listable").build());
            }
            return java.util.Optional.empty();
        }

        // 非递归按字母序，递归时收集后截断并标记
        private ToolOutput list(final Path sessionRoot, final Path dir, final boolean recursive) {
            var result = sysOperation.fs().listFiles(dir.toString(), recursive,
                    null, null, false, null, Map.of()).join();
            if (result.getCode() != StatusCode.SUCCESS.getCode()) {
                return ToolOutput.builder().success(false)
                        .error("list_files failed: " + com.openjiuwen.agents.toolguardrail.workspace.WorkspacePaths
                                .sanitize(result.getMessage(), sessionRoot)).build();
            }
            // 通道的 listFiles 只回文件，目录另取（目录以 / 结尾，便于逐层浏览）
            var dirResult = sysOperation.fs().listDirectories(dir.toString(), recursive,
                    null, null, false, Map.of()).join();
            java.util.TreeSet<String> entries = new java.util.TreeSet<>();
            collectEntries(entries, sessionRoot, dirResult.getCode() == StatusCode.SUCCESS.getCode()
                    && dirResult.getData() != null ? dirResult.getData().getListItems() : null, true);
            collectEntries(entries, sessionRoot,
                    result.getData() == null ? null : result.getData().getListItems(), false);
            long total = entries.size();
            List<String> files = new ArrayList<>();
            for (String entry : entries) {
                if (files.size() >= MAX_ENTRIES) {
                    break;
                }
                files.add(entry);
            }
            return ToolOutput.builder().success(true)
                    .data(Map.of("total", total, "truncated", total > files.size(), "files", files))
                    .build();
        }

        /**
         * 收集条目：相对会话根的正斜杠路径，目录加 / 后缀；真实路径在工作区外（目录联接、符号链接
         * 指向外部）和推送保留区的条目不返回。
         *
         * @param entries 结果集（按路径字母序）
         * @param sessionRoot 会话根
         * @param items 通道返回的条目（可为 null）
         * @param isDirectory 这批条目是否目录
         */
        private static void collectEntries(final java.util.Set<String> entries, final Path sessionRoot,
                final List<com.openjiuwen.core.sysop.result.FileSystemItem> items, final boolean isDirectory) {
            if (items == null) {
                return;
            }
            for (var item : items) {
                Path path = Path.of(item.getPath()).toAbsolutePath().normalize();
                if (!path.startsWith(sessionRoot) || DaSessionWorkspace.targetsPushArea(sessionRoot, path)
                        || !WorkspacePaths.isRealPathInside(sessionRoot, path)) {
                    continue;
                }
                entries.add(WorkspacePaths.relative(sessionRoot, path)
                        + (isDirectory || item.isDirectory() ? "/" : ""));
            }
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * sleep——限时等待（等待外部操作完成的轮询间隙）。
     */
    public static final class SleepTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "sleep";

        /** 时长上限（秒，对齐原版钳制；单轮运行上限的缺省值据此留出收尾时间，见 DaRunTimeout）。 */
        public static final int MAX_SECONDS = 1800;

        /** 时长下限（秒）。 */
        private static final int MIN_SECONDS = 1;

        /** 取消轮询间隔（毫秒）。 */
        private static final long POLL_MILLIS = 200L;

        /**
         * 构造。
         */
        public SleepTool() {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Pause for a bounded number of seconds (1-1800) to wait for "
                            + "external operations. Use sparingly between polls; the response "
                            + "reports the actual slept seconds.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "duration", Map.of("type", "integer",
                                            "description", "Seconds to sleep (1-1800, clamped)"),
                                    "reason", Map.of("type", "string",
                                            "description", "Why the wait is needed "
                                                    + "(optional, for traceability)")),
                            "required", List.of("duration")))
                    // core 工具调用缺省 300 秒超时：不放宽的话超过 300 秒的等待会被打断
                    .properties(Map.of("resilience", Map.of("timeout_s", MAX_SECONDS + 60)))
                    .build());
        }

        /**
         * 执行等待：钳制后睡眠，带内报告实际值。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=slept/reason）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            if (!(args.get("duration") instanceof Number n)) {
                return ToolOutput.builder().success(false).error(args.get("duration") == null
                        ? "duration is required" : "duration must be a number of seconds").build();
            }
            int seconds = Math.min(Math.max(n.intValue(), MIN_SECONDS), MAX_SECONDS);
            String reason = ToolArgs.str(args.get("reason"));
            long deadline = System.nanoTime() + seconds * 1_000_000_000L;
            try {
                // 分片等待：任务被取消时及时退出，不把整段时长睡完
                while (System.nanoTime() < deadline) {
                    if (com.openjiuwen.da.toolcontext.DaToolContextRegistry.isCurrentCancelled()) {
                        return ToolOutput.builder().success(false).error("sleep cancelled by user").build();
                    }
                    Thread.sleep(Math.min(POLL_MILLIS, Math.max(1L, (deadline - System.nanoTime()) / 1_000_000L)));
                }
            } catch (InterruptedException ex) {
                // 中断即协作取消：不再重设中断位，直接失败信封返回（G.CON.10）
                return ToolOutput.builder().success(false)
                        .error("sleep interrupted after request").build();
            }
            return ToolOutput.builder().success(true)
                    .data(Map.of("slept", seconds, "reason", reason)).build();
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * powershell——PowerShell 命令执行（sysop 单通道，shell_type=powershell；
     * 原版口径为延迟上架件，开关默认关）。
     */
    public static final class PowerShellCommandTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "powershell";

        private final SysOperation sysOperation;

        private final String workDir;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（恒在场——LOCAL/SANDBOX 由配置定）
         * @param workDir 工作目录（命令的 cwd，工作目录根）
         */
        public PowerShellCommandTool(final SysOperation sysOperation, final String workDir) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Execute a PowerShell command in the workspace root (shell_type "
                            + "routed by the channel). timeout is in seconds (default 30, clamped "
                            + "to a deployment-adjustable max); a timed-out command still returns "
                            + "the output collected before the kill.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "command", Map.of("type", "string",
                                            "description", "PowerShell command to execute"),
                                    "timeout", Map.of("type", "integer",
                                            "description", "Timeout in seconds (default 30)")),
                            "required", List.of("command")))
                    .build());
            this.sysOperation = sysOperation;
            this.workDir = workDir;
        }

        /**
         * 执行命令：非法超时拒绝，经通道以 powershell shell 类型前台执行。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（通道产物，成功失败恒带）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String command = ToolArgs.str(args.get("command"));
            if (command.isBlank()) {
                return ToolOutput.builder().success(false).error("command is required").build();
            }
            Integer timeoutSec = args.get("timeout") instanceof Number n ? n.intValue() : null;
            if (timeoutSec != null && timeoutSec <= 0) {
                return ToolOutput.builder().success(false)
                        .error("timeout must be a positive number of seconds").build();
            }
            int effective = timeoutSec == null ? BashCommandTool.DEFAULT_TIMEOUT_SECONDS
                    : Math.min(timeoutSec, BashCommandTool.resolveMaxTimeoutSecondsForTest());
            String cwd = DaSessionWorkspace.effectiveWorkDir(workDir);
            java.util.Optional<ToolOutput> blocked = DaWorkspaceRouting.blocked(sysOperation, Path.of(cwd));
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            return DaToolContextRegistry.awaitUnlessCancelled(() -> sysOperation.shell().executeCmd(command, cwd,
                    effective, Map.of(), Map.of(), ShellType.POWERSHELL).join())
                    .map(BashCommandTool::toOutput).orElseGet(BashCommandTool::cancelledOutput);
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }
}
