/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools.file;

import com.openjiuwen.agents.toolguardrail.workspace.WorkspacePaths;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.sysop.BaseFsOperation.FileMode;
import com.openjiuwen.da.tools.ToolArgs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 通道① 文件工具族续——write_file+输出目录 / grep 行级检索。
 *
 * <p>write_file：core 写语义对齐（对账裁定序档①——干净覆盖优于 TS 的
 * 自相矛盾形态：TS 描述"创建或覆盖"却因时间戳永不覆盖）；输出目录锚
 * 工作目录根，SessionOutputChannel 裁定后切 env 注入（当前自给自足）。</p>
 *
 * <p>grep：进程内行级检索（结构化 results[]＋正则＋护栏），保真平移原版行级契约，
 * 不依赖 core searchText（其文件级原语不满足行级身份）。退役条款同
 * {@link DaFileTools} 族注（上游 L2/L3 补齐同等能力后退役）。</p>
 *
 * @since 0.1.3
 */
public final class DaWriteGrepTools {
    private DaWriteGrepTools() {
    }

    /**
     * write_file——创建或覆盖文件（core 写语义对齐：对账裁定序档①——
     * core 的干净覆盖语义优于 TS 的自相矛盾形态）。
     */
    public static final class WriteFileTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "write_file";

        /** 单次写入字符上限（护栏：超出拒绝，不做静默截断）。 */
        static final int MAX_CONTENT_CHARS = 2_000_000;

        private final com.openjiuwen.core.sysop.SysOperation sysOperation;

        private final String outputDir;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（写经通道）
         * @param outputDir 输出目录（宿主装配时确定；空 = 工作目录根）
         */
        public WriteFileTool(final com.openjiuwen.core.sysop.SysOperation sysOperation, final String outputDir) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Create or overwrite a file: writes content to the given path "
                            + "(relative to the session workspace) and returns the landed relative "
                            + "path. Existing files are replaced; content is written as-is "
                            + "(max 2000000 characters).")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string",
                                            "description", "File name or relative path"),
                                    "content", Map.of("type", "string",
                                            "description", "File content to write")),
                            "required", List.of("path", "content")))
                    .build());
            this.sysOperation = sysOperation;
            this.outputDir = outputDir == null || outputDir.isBlank() ? "" : outputDir;
        }

        /**
         * 执行工具调用：路径经 core 写原语落盘（同名覆盖）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String path = DaFileTools.str(args.get("path"));
            if (path.isBlank()) {
                return ToolOutput.builder().success(false)
                        .error("path is required").build();
            }
            if (!(args.get("content") instanceof String content)) {
                return ToolArgs.fail("content is required (use an empty string to create an empty file)");
            }
            if (content.length() > MAX_CONTENT_CHARS) {
                return ToolArgs.fail("content exceeds " + MAX_CONTENT_CHARS + " chars limit");
            }
            if (outputDir.isBlank()) {
                return ToolOutput.builder().success(false)
                        .error("no output directory anchored for write_file").build();
            }
            java.nio.file.Path root = com.openjiuwen.da.tools.DaSessionWorkspace
                    .effectiveRoot(java.nio.file.Path.of(outputDir));
            java.util.Optional<ToolOutput> blocked =
                    com.openjiuwen.da.tools.DaWorkspaceRouting.blocked(sysOperation, root);
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            java.util.Optional<java.nio.file.Path> inside = DaFileTools.resolveWithinRoot(root, path);
            if (inside.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("path outside the workspace root is not allowed").build();
            }
            var write = sysOperation.fs().writeFile(inside.orElseThrow().toString(), content, FileMode.TEXT,
                    false, false, false, true, null, "utf-8", Map.of()).join();
            boolean ok = write.getCode() == com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode();
            return ok
                    ? ToolOutput.builder().success(true)
                            .data(Map.of("path", WorkspacePaths.relative(root, inside.orElseThrow()),
                                    "chars", content.length())).build()
                    : ToolOutput.builder().success(false)
                            .error("write failed: " + WorkspacePaths.sanitize(write.getMessage(), root)).build();
        }

        /**
         * 流式分发。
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
     * grep——行级内容检索（对齐原版 DA 契约：磁盘原始文件的行级证据，与
     * 页面级检索互补）。
     *
     * <p>进程内实现：扩展名白名单＋正则匹配＋逐行扫描；工程护栏（扫描文件数
     * 上限、单文件大小上限、匹配行长度上限）在描述中预先声明，截断以
     * {@code truncated} 标记与 {@code matches} 真实计数显式暴露。</p>
     */
    public static final class GrepTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "grep";

        /** 返回匹配行缺省上限。 */
        private static final int DEFAULT_MAX_RESULTS = 50;

        /** 扫描文件数上限（护栏：防大目录拖垮会话）。 */
        private static final int MAX_SCAN_FILES = 2000;

        /** 单文件字节上限（超出跳过，护栏）。 */
        private static final long MAX_FILE_BYTES = 1_048_576L;

        /** 匹配行内容长度上限（超出截断加标记，护栏）。 */
        private static final int MAX_LINE_CHARS = 500;

        /** 扩展名白名单（文本类；白名单之外的文件跳过并在 skipped 里计数）。 */
        private static final java.util.Set<String> TEXT_EXTENSIONS =
                Set.of("md", "txt", "csv", "tsv", "json", "jsonl", "yaml", "yml", "log", "xml", "html", "htm",
                        "ini", "conf", "cfg", "properties", "sql", "py", "js", "ts", "java", "sh", "bat", "ps1",
                        "srt", "rst");

        private final Path searchRoot;

        private final com.openjiuwen.core.sysop.SysOperation channel;

        /**
         * 构造（本地检索）。
         *
         * @param searchRoot 搜索根目录（边界，宿主装配时注入 workspace root）
         */
        public GrepTool(final String searchRoot) {
            this(searchRoot, null);
        }

        /**
         * 构造（按执行通道的去处检索：沙箱态检索沙箱里的文件，与 write_file、bash 看到的是同一份）。
         *
         * @param searchRoot 搜索根目录（边界，宿主装配时注入 workspace root）
         * @param channel 执行通道（null 按本地）
         */
        public GrepTool(final String searchRoot, final com.openjiuwen.core.sysop.SysOperation channel) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Search file contents line by line with a regex. Returns matching lines "
                            + "with the file path and 1-based line number - raw-file evidence that "
                            + "complements page-level knowledge-base search. Only text files are scanned "
                            + "(md, txt, csv, tsv, json, jsonl, yaml, yml, log, xml, html, ini, conf, "
                            + "properties, sql and common source files; UTF-8 or GBK); at most 2000 files "
                            + "and 1MB per file. Files skipped for type, size or encoding are counted in "
                            + "skipped. Results are capped by maxResults (default 50, truncated flag "
                            + "reports it) and long lines are capped at 500 chars.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "pattern", Map.of("type", "string",
                                            "description", "Regex pattern to search for"),
                                    "path", Map.of("type", "string",
                                            "description", "File or directory to search, relative to the "
                                                    + "root (optional, defaults to the whole root)"),
                                    "maxResults", Map.of("type", "integer",
                                            "description", "Max matching lines to return (default 50)")),
                            "required", List.of("pattern")))
                    .build());
            this.searchRoot = Path.of(searchRoot).toAbsolutePath().normalize();
            this.channel = channel;
        }

        /**
         * 执行行级检索：结构化 results[]（file/line/content），零匹配为成功空列表。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String pattern = DaFileTools.str(args.get("pattern"));
            if (pattern.isBlank()) {
                return ToolOutput.builder().success(false).error("pattern is required").build();
            }
            int maxResults = args.get("maxResults") instanceof Number n && n.intValue() > 0
                    ? n.intValue() : DEFAULT_MAX_RESULTS;
            Pattern regex;
            try {
                regex = Pattern.compile(pattern);
            } catch (PatternSyntaxException ex) {
                return ToolOutput.builder().success(false)
                        .error("invalid regex: " + ex.getMessage()).build();
            }
            Path sessionBase = com.openjiuwen.da.tools.DaSessionWorkspace.effectiveRoot(searchRoot);
            com.openjiuwen.da.tools.DaWorkspaceRouting routing = com.openjiuwen.da.tools.DaWorkspaceRouting.of(channel);
            java.util.Optional<String> blocked = routing.prepare(sessionBase);
            if (blocked.isPresent()) {
                return ToolArgs.fail(blocked.orElseThrow());
            }
            java.util.Optional<Path> resolvedStart = resolveWithinRoot(sessionBase,
                    DaFileTools.str(args.get("path")));
            ScanContext scanContext = new ScanContext(sessionBase, regex, maxResults);
            if (resolvedStart.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("path outside the workspace root is not allowed").build();
            }
            Path start = resolvedStart.orElseThrow();
            ScanState state = new ScanState();
            List<Map<String, Object>> results = state.results;
            // 缺失路径 fail-fast（#465 同口径——与 glob/list_files 一致）：此前
            // success+零匹配，把「工作区不存在」伪装成「没有内容」。判定用
            // exists 不用 isDirectory——schema 收 File or directory（单文件
            // grep 是合法用法，walkFileTree 对文件走 visitFile）
            String rawPath = DaFileTools.str(args.get("path"));
            if (routing.isSandbox()) {
                return scanInSandbox(routing, start, scanContext)
                        .map(scanned -> ToolOutput.builder().success(true)
                                .data(resultData(args, pattern, scanned, scanned.results)).build())
                        .orElseGet(() -> ToolArgs.fail("path not found: " + (rawPath.isBlank() ? "." : rawPath)));
            }
            if (!Files.exists(start)) {
                return ToolOutput.builder().success(false)
                        .error("path not found: " + (rawPath.isBlank() ? "." : rawPath)).build();
            }
            try {
                Files.walkFileTree(start, new ScanVisitor(scanContext, results, state));
            } catch (IOException ex) {
                return ToolOutput.builder().success(false)
                        .error("grep failed: " + WorkspacePaths.sanitize(ex.getMessage(), sessionBase)).build();
            }
            return ToolOutput.builder().success(true).data(resultData(args, pattern, state, results)).build();
        }

        private static Map<String, Object> resultData(final Map<String, Object> args, final String pattern,
                final ScanState state, final List<Map<String, Object>> results) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("pattern", pattern);
            data.put("path", DaFileTools.str(args.get("path")));
            data.put("matches", state.total);
            data.put("truncated", state.scanIncomplete || state.total > results.size());
            data.put("results", results);
            if (state.skippedType + state.skippedTooLarge + state.skippedUnreadable > 0) {
                data.put("skipped", Map.of("unsupportedType", state.skippedType,
                        "largerThan1MB", state.skippedTooLarge, "unreadable", state.skippedUnreadable));
            }
            return data;
        }

        private void scanFile(final ScanContext context, final Path file,
                final List<Map<String, Object>> results, final ScanState state) {
            if (!isTextFile(file)) {
                state.skippedType++;
                return;
            }
            try {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    state.skippedTooLarge++;
                    return;
                }
                matchLines(context, file, decode(Files.readAllBytes(file)), results, state);
            } catch (IOException ex) {
                state.skippedUnreadable++;
            }
        }

        /**
         * 沙箱态检索：从沙箱列出起点下的文件、逐个读出来匹配（与本地态同样的类型、大小、条数护栏）。
         * 大小一律取列表里的值，超过上限的文件不下载。
         *
         * @param routing 执行去处（沙箱态）
         * @param start 检索起点（会话内绝对路径）
         * @param context 扫描上下文
         * @return 扫描结果；起点不存在时为空
         */
        private java.util.Optional<ScanState> scanInSandbox(final com.openjiuwen.da.tools.DaWorkspaceRouting routing,
                final Path start, final ScanContext context) {
            Map<Path, Long> files = new java.util.TreeMap<>();
            if (routing.isDirectory(start)) {
                for (com.openjiuwen.core.sysop.result.FileSystemItem item
                        : routing.listFilesRecursively(start)) {
                    Path file = Path.of(item.getPath()).toAbsolutePath().normalize();
                    if (file.startsWith(context.rootBase())
                            && !com.openjiuwen.da.tools.DaSessionWorkspace.targetsPushArea(context.rootBase(), file)) {
                        files.put(file, (long) item.getSize());
                    }
                }
            } else {
                java.util.OptionalLong size = routing.fileSize(start);
                if (size.isEmpty()) {
                    return java.util.Optional.empty();
                }
                files.put(start, size.getAsLong());
            }
            ScanState state = new ScanState();
            for (Map.Entry<Path, Long> entry : files.entrySet()) {
                if (state.scanned >= MAX_SCAN_FILES) {
                    state.scanIncomplete = true;
                    break;
                }
                state.scanned++;
                scanSandboxFile(routing, context, entry.getKey(), entry.getValue(), state);
            }
            return java.util.Optional.of(state);
        }

        private void scanSandboxFile(final com.openjiuwen.da.tools.DaWorkspaceRouting routing,
                final ScanContext context, final Path file, final long listedSize, final ScanState state) {
            if (!isTextFile(file)) {
                state.skippedType++;
                return;
            }
            if (listedSize > MAX_FILE_BYTES) {
                state.skippedTooLarge++;
                return;
            }
            try {
                byte[] bytes = routing.readBytes(file);
                // 列表与读取之间文件可能变大
                if (bytes.length > MAX_FILE_BYTES) {
                    state.skippedTooLarge++;
                    return;
                }
                matchLines(context, file, decode(bytes), state.results, state);
            } catch (IOException ex) {
                state.skippedUnreadable++;
            }
        }

        private static boolean isTextFile(final Path file) {
            String name = file.getFileName() == null ? "" : file.getFileName().toString();
            int dot = name.lastIndexOf('.');
            return dot >= 0 && TEXT_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        }

        private static void matchLines(final ScanContext context, final Path file, final String content,
                final List<Map<String, Object>> results, final ScanState state) {
            String[] lines = content.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (context.regex().matcher(lines[i]).find()) {
                    state.total++;
                    if (results.size() < context.maxResults()) {
                        String line = lines[i];
                        boolean cut = line.length() > MAX_LINE_CHARS;
                        results.add(Map.of(
                                "file", WorkspacePaths.relative(context.rootBase(), file),
                                "line", i + 1,
                                "content", cut ? line.substring(0, MAX_LINE_CHARS) + "...[truncated]" : line));
                    }
                }
            }
        }

        private static String decode(final byte[] bytes) throws java.nio.charset.CharacterCodingException {
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (java.nio.charset.CharacterCodingException notUtf8) {
                // 非 UTF-8 文本按 GB18030（GBK 超集）再试；仍失败按不可读计
                return DaFileTools.FALLBACK_CHARSET.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            }
        }

        private java.util.Optional<Path> resolveWithinRoot(final Path root, final String relative) {
            if (relative == null || relative.isBlank()) {
                return java.util.Optional.of(root);
            }
            Path resolved = root.resolve(relative).normalize();
            if (!resolved.startsWith(root)) {
                return java.util.Optional.empty();
            }
            if (com.openjiuwen.da.tools.DaSessionWorkspace.targetsPushArea(root, resolved)) {
                return java.util.Optional.empty();
            }
            if (!WorkspacePaths.isRealPathInside(root, resolved)) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(resolved);
        }

        /**
         * 扫描上下文（基根/正则/上限——遍历闭包共享的不可变载体）。
         *
         * @param rootBase 相对化基根
         * @param regex 行匹配正则
         * @param maxResults 结果条数上限
         */
        private record ScanContext(Path rootBase, Pattern regex, int maxResults) {
        }

        /** 遍历工作区：真实路径越出会话目录的子树不进，文件逐个交给 scanFile，扫满上限即停。 */
        private final class ScanVisitor extends SimpleFileVisitor<Path> {
            private final ScanContext context;

            private final List<Map<String, Object>> results;

            private final ScanState state;

            ScanVisitor(final ScanContext context, final List<Map<String, Object>> results, final ScanState state) {
                this.context = context;
                this.results = results;
                this.state = state;
            }

            @Override
            public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                // 目录联接、符号链接指到工作区外：整棵子树不扫
                return WorkspacePaths.isRealPathInside(context.rootBase(), dir)
                        ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                if (state.scanned >= MAX_SCAN_FILES) {
                    state.scanIncomplete = true;
                    return FileVisitResult.TERMINATE;
                }
                // 所在目录进入时已校验真实路径；文件本身是链接 / 重解析点时才再查
                if (!attrs.isSymbolicLink() && !attrs.isOther()
                        || WorkspacePaths.isRealPathInside(context.rootBase(), file)) {
                    state.scanned++;
                    scanFile(context, file, results, state);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(final Path file, final IOException exc) {
                state.skippedUnreadable++;
                return FileVisitResult.CONTINUE;
            }
        }

        /** 扫描状态（已扫文件数、命中总数、跳过计数与护栏触顶标记，遍历闭包可变载体）。 */
        private static final class ScanState {
            private final List<Map<String, Object>> results = new ArrayList<>();
            private int scanned;
            private long total;
            private boolean scanIncomplete;
            private int skippedType;
            private int skippedTooLarge;
            private int skippedUnreadable;
        }

        /**
         * 流式分发。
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
     * notebook_read——读取 Jupyter notebook（.ipynb，JSON 格式经 fs 通道读取
     * ＋包装层解析 cells）。
     */
    public static final class NotebookReadTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "notebook_read";

        /** 缺省与最大返回单元格数。 */
        private static final int DEFAULT_CELLS = 50;
        private static final int MAX_CELLS = 200;

        /** 单个单元格输出文本上限（超出截断加标记）。 */
        private static final int MAX_OUTPUT_CHARS = 2000;

        private final com.openjiuwen.core.sysop.SysOperation sysOperation;

        private final java.nio.file.Path root;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（读经通道）
         * @param root 工作目录根（边界）
         */
        public NotebookReadTool(final com.openjiuwen.core.sysop.SysOperation sysOperation,
                final java.nio.file.Path root) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Read a Jupyter notebook (.ipynb). Returns code and markdown "
                            + "cells with cell index, type and source; code cells also carry their text "
                            + "outputs (each capped at 2000 chars). max_cells defaults to 50, capped at 200; "
                            + "total_cells and truncated report when more remain.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string",
                                            "description", "Notebook path relative to the root"),
                                    "max_cells", Map.of("type", "integer",
                                            "description", "Max cells to return (default 50, max 200)")),
                            "required", List.of("path")))
                    .build());
            this.sysOperation = sysOperation;
            this.root = root.toAbsolutePath().normalize();
        }

        /**
         * 执行读取：fs 通道读 JSON＋包装层解析 cells。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=cells[]/total_cells/truncated）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String path = DaFileTools.str(args.get("path"));
            if (path.isBlank()) {
                return ToolOutput.builder().success(false).error("path is required").build();
            }
            if (!path.endsWith(".ipynb")) {
                return ToolOutput.builder().success(false)
                        .error("notebook_read only supports .ipynb files").build();
            }
            java.nio.file.Path sessionRoot =
                    com.openjiuwen.da.tools.DaSessionWorkspace.effectiveRoot(this.root);
            java.util.Optional<ToolOutput> blocked =
                    com.openjiuwen.da.tools.DaWorkspaceRouting.blocked(sysOperation, sessionRoot);
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            java.util.Optional<java.nio.file.Path> inside =
                    DaFileTools.resolveWithinRoot(sessionRoot, path);
            if (inside.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("path outside the workspace root is not allowed").build();
            }
            var read = sysOperation.fs().readFile(inside.orElseThrow().toString(), FileMode.TEXT,
                    null, null, null, "utf-8", 0, Map.of())
                    .join();
            if (read.getCode() != com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode()) {
                return ToolOutput.builder().success(false)
                        .error(DaFileTools.readError(read.getMessage(), sessionRoot, path)).build();
            }
            String json = String.valueOf(read.getData().getContent());
            int maxCells = args.get("max_cells") instanceof Number n && n.intValue() > 0
                    ? Math.min(n.intValue(), MAX_CELLS) : DEFAULT_CELLS;
            return parseNotebook(json, maxCells);
        }

        private ToolOutput parseNotebook(final String json, final int maxCells) {
            try {
                com.fasterxml.jackson.databind.JsonNode nb =
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
                com.fasterxml.jackson.databind.JsonNode cellsNode = nb.get("cells");
                if (cellsNode == null || !cellsNode.isArray()) {
                    return ToolOutput.builder().success(false)
                            .error("invalid notebook: cells array missing").build();
                }
                List<Map<String, Object>> cells = new ArrayList<>();
                int total = cellsNode.size();
                for (int i = 0; i < total && cells.size() < maxCells; i++) {
                    com.fasterxml.jackson.databind.JsonNode cell = cellsNode.get(i);
                    String type = cell.path("cell_type").asText("unknown");
                    Map<String, Object> cellMap = new java.util.LinkedHashMap<>();
                    cellMap.put("index", i);
                    cellMap.put("type", type);
                    cellMap.put("source", joinText(cell.path("source")));
                    String outputs = outputText(cell.path("outputs"));
                    if (!outputs.isEmpty()) {
                        cellMap.put("outputs", outputs.length() > MAX_OUTPUT_CHARS
                                ? outputs.substring(0, MAX_OUTPUT_CHARS) + "...[truncated]" : outputs);
                    }
                    cells.add(cellMap);
                }
                return ToolOutput.builder().success(true)
                        .data(Map.of("total_cells", total, "truncated", total > cells.size(),
                                "cells", cells))
                        .build();
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                return ToolOutput.builder().success(false)
                        .error("notebook parse failed: file is not valid notebook JSON").build();
            }
        }

        /**
         * nbformat 的多行文本字段：字符串或字符串数组两种写法都要读。
         *
         * @param node source / text 节点
         * @return 拼接后的文本
         */
        private static String joinText(final com.fasterxml.jackson.databind.JsonNode node) {
            if (node.isTextual()) {
                return node.asText();
            }
            StringBuilder text = new StringBuilder();
            for (com.fasterxml.jackson.databind.JsonNode line : node) {
                text.append(line.asText());
            }
            return text.toString();
        }

        private static String outputText(final com.fasterxml.jackson.databind.JsonNode outputs) {
            StringBuilder text = new StringBuilder();
            for (com.fasterxml.jackson.databind.JsonNode output : outputs) {
                String kind = output.path("output_type").asText("");
                if ("stream".equals(kind)) {
                    text.append(joinText(output.path("text")));
                } else if ("error".equals(kind)) {
                    text.append(output.path("ename").asText("")).append(": ")
                            .append(output.path("evalue").asText("")).append('\n');
                } else {
                    text.append(joinText(output.path("data").path("text/plain")));
                    if (output.path("data").has("image/png")) {
                        text.append("[image/png output omitted]");
                    }
                }
                if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') {
                    text.append('\n');
                }
            }
            return text.toString();
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }
}
