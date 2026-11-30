/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools.file;

import com.openjiuwen.agents.toolguardrail.workspace.WorkspacePaths;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.sysop.BaseFsOperation.FileMode;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.da.tools.ToolArgs;

import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.regex.Pattern;

/**
 * 通道① 文件工具族——上游文件能力的 DA 契约承载面。
 *
 * <p>对齐 Python agent-runtime 的文件工具面（R11 碰撞确认 Python 有而 Java core 缺）：
 * edit_file（字符串替换）/ glob（模式匹配）/ read_file+分页 / write_file / grep 格式对齐。
 * 分层现状：read/edit/write 三件经 sysop 通道（fs().readFile/writeFile，
 * P2 沙箱对齐）；grep 为进程内自研实现，glob 经通道枚举、进程内按 glob 语义过滤
 * （core 无对应原语）。边界守卫（resolveWithinRoot：词法 + 真实路径）保留在包装层——
 * 守卫后传已校验的界内绝对路径给通道。</p>
 *
 * <p>退役条款（分层裁定后口径）：上游（L2 core 或 L3 运行时工具面，按分层判据
 * ——复用宿主数与语义稳定性——落层）补齐同等能力后本族整体退役；退役时
 * 携带已声明差异清单，防止下沉重谈判丢失声明偏差。</p>
 *
 * <p>规约合规：ToolOutput 信封 + §2.5 治理行 + SETools 编码规约。</p>
 *
 * @since 0.1.3
 */
public final class DaFileTools {
    /** 越界拒绝文案（文件族统一）。 */
    static final String OUTSIDE_ERROR = "path outside the workspace root is not allowed";

    /** 文本回退解码字符集（GBK 超集）。 */
    static final Charset FALLBACK_CHARSET = Charset.forName("GB18030");

    private DaFileTools() {
    }

    /**
     * edit_file——精确匹配 old_string 替换为 new_string（对齐 Python runtime 同名工具）。
     */
    public static final class EditFileTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "edit_file";

        private final com.openjiuwen.core.sysop.SysOperation sysOperation;

        private final Path root;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（读改写均经通道）
         * @param root 工作目录根（边界）
         */
        public EditFileTool(final com.openjiuwen.core.sysop.SysOperation sysOperation, final Path root) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Edit a file by replacing an exact string match. "
                            + "old_string must match exactly once unless replace_all=true; "
                            + "use write_file for full replacement.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string", "description",
                                        "File path (relative to workspace)"),
                                    "old_string", Map.of("type", "string", "description", "Exact text to find"),
                                    "new_string", Map.of("type", "string", "description", "Replacement text"),
                                    "replace_all", Map.of("type", "boolean", "description",
                                            "Replace every occurrence instead of requiring a unique match "
                                                    + "(default false)")),
                            "required", List.of("path", "old_string", "new_string")))
                    .build());
            this.sysOperation = sysOperation;
            this.root = root.toAbsolutePath().normalize();
        }

        /**
         * 执行工具调用（先边界守卫，后通道读改写）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（成功 data / 失败 error）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String path = str(args.get("path"));
            String oldStr = str(args.get("old_string"));
            String newStr = str(args.get("new_string"));
            boolean isReplaceAll = args.get("replace_all") instanceof Boolean b && b;
            if (path.isBlank() || oldStr.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("path and old_string are required").build();
            }
            Path sessionRoot = com.openjiuwen.da.tools.DaSessionWorkspace.effectiveRoot(this.root);
            java.util.Optional<ToolOutput> blocked =
                    com.openjiuwen.da.tools.DaWorkspaceRouting.blocked(sysOperation, sessionRoot);
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            java.util.Optional<Path> inside = resolveWithinRoot(sessionRoot, path);
            if (inside.isEmpty()) {
                return ToolOutput.builder().success(false).error(OUTSIDE_ERROR).build();
            }
            var read = sysOperation.fs().readFile(inside.orElseThrow().toString(), FileMode.TEXT,
                    null, null, null, "utf-8", 0, Map.of())
                    .join();
            if (read.getCode() != com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode()) {
                return ToolOutput.builder().success(false)
                        .error(DaFileTools.readError(read.getMessage(), sessionRoot, path)).build();
            }
            String content = String.valueOf(read.getData().getContent());
            int idx = content.indexOf(oldStr);
            if (idx < 0) {
                return ToolOutput.builder().success(false)
                        .error("old_string not found in " + path).build();
            }
            int occurrences = countOccurrences(content, oldStr);
            if (occurrences > 1 && !isReplaceAll) {
                return ToolOutput.builder().success(false)
                        .error("old_string appears multiple times (" + occurrences + ") in " + path
                                + "—provide more context to make it unique, or set replace_all=true").build();
            }
            String edited = isReplaceAll ? content.replace(oldStr, newStr)
                    : content.substring(0, idx) + newStr + content.substring(idx + oldStr.length());
            var write = sysOperation.fs().writeFile(inside.orElseThrow().toString(), edited, FileMode.TEXT, false,
                    false, false, true, null, "utf-8", Map.of()).join();
            boolean writeOk = write.getCode() == com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode();
            return writeOk
                    ? ToolOutput.builder().success(true)
                            .data(Map.of("path", path, "edited", true, "replacements", isReplaceAll ? occurrences : 1))
                            .build()
                    : ToolOutput.builder().success(false)
                            .error("write failed: " + WorkspacePaths.sanitize(write.getMessage(), sessionRoot)).build();
        }

        private static int countOccurrences(final String content, final String needle) {
            int count = 0;
            int from = content.indexOf(needle);
            while (from >= 0) {
                count++;
                from = content.indexOf(needle, from + needle.length());
            }
            return count;
        }

        /**
         * 流式分发（单发委托 invoke）。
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
     * glob——按模式匹配查找文件（对齐行业先例：mtime 排序＋声明式截断）。
     *
     * <p>结果身份律：先全量收集、后 mtime 排序、最后截断——截断以
     * {@code truncated} 标记与 {@code totalFiles} 计数显式暴露，不做静默截断。</p>
     *
     * <p>匹配语义：经通道递归枚举文件，进程内按正斜杠相对路径匹配——{@code *} 不跨目录，
     * {@code **}/ 匹配零层或多层目录（docs/**&#47;*.txt 也命中 docs 下一层）；真实路径落在
     * 工作区外的条目（目录联接、符号链接）不返回。</p>
     */
    public static final class GlobTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "glob";

        /** 返回条数上限（截断以标记暴露，不是静默行为）。 */
        private static final int MAX_RESULTS = 200;

        private final com.openjiuwen.core.sysop.SysOperation sysOperation;

        private final Path root;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（枚举经通道——P2b）
         * @param root 工作目录根（搜索边界）
         */
        public GlobTool(final com.openjiuwen.core.sysop.SysOperation sysOperation, final Path root) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Find files matching a glob pattern relative to the search base "
                            + "(e.g. *.md for the base directory only, **/*.md for any depth, docs/**/*.txt). "
                            + "Returns matching file paths sorted by modification time (newest first), "
                            + "capped at 200 entries - the truncated flag and totalFiles count "
                            + "report when the result is partial.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "pattern", Map.of("type", "string",
                                            "description", "Glob pattern (* stays within one directory, "
                                                    + "** spans zero or more directories)"),
                                    "path", Map.of("type", "string",
                                            "description", "Base directory relative to the root "
                                                    + "(optional, defaults to the root)")),
                            "required", List.of("pattern")))
                    .build());
            this.sysOperation = sysOperation;
            this.root = root.toAbsolutePath().normalize();
        }

        /**
         * 执行工具调用。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（成功 data / 失败 error）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String pattern = str(args.get("pattern"));
            if (pattern.isBlank()) {
                return ToolOutput.builder().success(false).error("pattern is required").build();
            }
            Path sessionRoot = com.openjiuwen.da.tools.DaSessionWorkspace.effectiveRoot(this.root);
            java.util.Optional<ToolOutput> blocked =
                    com.openjiuwen.da.tools.DaWorkspaceRouting.blocked(sysOperation, sessionRoot);
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            String basePath = str(args.get("path"));
            java.util.Optional<Path> resolvedRoot = basePath.isBlank()
                    ? java.util.Optional.of(sessionRoot) : resolveWithinRoot(sessionRoot, basePath);
            if (resolvedRoot.isEmpty()) {
                return ToolArgs.fail(OUTSIDE_ERROR);
            }
            Path searchRoot = resolvedRoot.orElseThrow();
            if (!com.openjiuwen.da.tools.DaWorkspaceRouting.of(sysOperation).isDirectory(searchRoot)) {
                // 缺失根 fail-fast（#465 方案二——与 list_files 同口径）：此前返回
                // success+空列表，把「工作区不存在」伪装成「没有文件」——成员
                // 据此报告「知识库为空」的错误业务结论
                return ToolOutput.builder().success(false)
                        .error("directory not found: " + (basePath.isBlank() ? "." : basePath)).build();
            }
            Pattern matcher = WorkspacePaths.compileGlob(pattern);
            var listed = sysOperation.fs().listFiles(searchRoot.toString(), true, null, null, false, null,
                    Map.of()).join();
            if (listed.getCode() != com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode()) {
                return ToolArgs.fail("glob failed: " + WorkspacePaths.sanitize(listed.getMessage(), sessionRoot));
            }
            List<FileSystemItem> items = listed.getData() == null ? List.of()
                    : matchingFiles(listed.getData().getListItems(), searchRoot, sessionRoot, matcher);
            long total = items.size();
            List<String> files = newestFirst(items, sessionRoot);
            return ToolOutput.builder().success(true)
                    .data(Map.of("pattern", pattern,
                            "base", basePath,
                            "totalFiles", total,
                            "truncated", total > files.size(),
                            "files", files)).build();
        }

        // 文件（非目录）、在检索起点下、相对路径匹配 glob、真实路径在会话目录内
        private static List<FileSystemItem> matchingFiles(final List<FileSystemItem> listItems, final Path searchRoot,
                final Path sessionRoot, final Pattern matcher) {
            List<FileSystemItem> items = new ArrayList<>();
            for (FileSystemItem item : listItems == null ? List.<FileSystemItem>of() : listItems) {
                Path itemPath = Path.of(item.getPath()).toAbsolutePath().normalize();
                if (!item.isDirectory() && itemPath.startsWith(searchRoot)
                        && matcher.matcher(WorkspacePaths.relative(searchRoot, itemPath)).matches()
                        && WorkspacePaths.isRealPathInside(sessionRoot, itemPath)) {
                    items.add(item);
                }
            }
            return items;
        }

        // 修改时间新的在前，最多 MAX_RESULTS 个，路径相对会话目录
        private static List<String> newestFirst(final List<FileSystemItem> items, final Path sessionRoot) {
            List<FileSystemItem> sorted = new ArrayList<>(items);
            sorted.sort((a, b) -> String.valueOf(b.getModifiedTime()).compareTo(String.valueOf(a.getModifiedTime())));
            List<String> files = new ArrayList<>();
            for (FileSystemItem item : sorted.subList(0, Math.min(sorted.size(), MAX_RESULTS))) {
                files.add(WorkspacePaths.relative(sessionRoot, Path.of(item.getPath())));
            }
            return files;
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * read_file+分页——core readFile 后按 offset/limit 切片。
     *
     * <p>不带 offset/limit 时缺省最多返回 {@value #DEFAULT_MAX_LINES} 行；任何时候单次不超过 {@value #MAX_CHARS} 字符、
     * 约 {@value #MAX_TOKENS} token，
     * 超出以 truncated / totalLines / nextOffset 暴露；非 UTF-8 文本按 GB18030 回退解码，
     * 含 NUL 字节的文件按二进制拒绝。</p>
     */
    public static final class ReadFilePagedTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "read_file";

        /** 缺省返回行数上限（对齐原版 2000 行）。 */
        static final int DEFAULT_MAX_LINES = 2000;

        /** 单次返回字符上限。 */
        static final int MAX_CHARS = 200_000;

        /**
         * 单次返回的估算 token 上限（汉字按 2、其余按 1/4 估，与 core 上下文压缩的估法同口径）。一页超过 core 的大消息
         * 阈值（1 万 token）时每页都触发一次模型摘要，并行多页就是多次串行的大输入摘要调用、长时间没有任何事件；
         * 封顶在阈值以下，大文件改为多读几页。
         */
        static final int MAX_TOKENS = 8_000;

        /** 二进制探测窗口（字节）。 */
        private static final int BINARY_PROBE_BYTES = 8192;

        private final com.openjiuwen.core.sysop.SysOperation sysOperation;

        private final Path root;

        /**
         * 构造。
         *
         * @param sysOperation sysop 通道（读经通道，分页走通道行区间）
         * @param root 工作目录根（边界）
         */
        public ReadFilePagedTool(final com.openjiuwen.core.sysop.SysOperation sysOperation, final Path root) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Read a text file with optional pagination. "
                            + "offset = starting line number (0-based); limit = max lines to return. "
                            + "Without offset/limit, returns at most 2000 lines (and about 8000 tokens per call); "
                            + "truncated, totalLines and nextOffset report when more remains. "
                            + "Binary files are rejected; non-UTF-8 text (e.g. GBK) is decoded automatically.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string", "description", "File path"),
                                    "offset", Map.of("type", "integer",
                                            "description", "Starting line (0-based, optional)"),
                                    "limit", Map.of("type", "integer",
                                            "description", "Max lines to return (optional)")),
                            "required", List.of("path")))
                    .build());
            this.sysOperation = sysOperation;
            this.root = root.toAbsolutePath().normalize();
        }

        /**
         * 执行工具调用（先边界守卫，后 core 读）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（成功 data / 失败 error）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String path = str(args.get("path"));
            if (path.isBlank()) {
                return ToolOutput.builder().success(false).error("path is required").build();
            }
            Path sessionRoot = com.openjiuwen.da.tools.DaSessionWorkspace.effectiveRoot(this.root);
            java.util.Optional<ToolOutput> blocked =
                    com.openjiuwen.da.tools.DaWorkspaceRouting.blocked(sysOperation, sessionRoot);
            if (blocked.isPresent()) {
                return blocked.orElseThrow();
            }
            java.util.Optional<Path> inside = resolveWithinRoot(sessionRoot, path);
            if (inside.isEmpty()) {
                return ToolOutput.builder().success(false).error(OUTSIDE_ERROR).build();
            }
            java.util.OptionalInt offsetOpt = intOrNull(args.get("offset"));
            java.util.OptionalInt limitOpt = intOrNull(args.get("limit"));
            if (offsetOpt.isPresent() && offsetOpt.getAsInt() < 0 || limitOpt.isPresent() && limitOpt.getAsInt() <= 0) {
                return ToolArgs.fail("offset must be >= 0 and limit must be > 0");
            }
            String target = inside.orElseThrow().toString();
            var read = sysOperation.fs().readFile(target, FileMode.TEXT, null, null, null, "utf-8", 0, Map.of())
                    .join();
            String text;
            if (read.getCode() == com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode()) {
                text = String.valueOf(read.getData().getContent());
            } else if (isDecodeFailure(read.getMessage())) {
                java.util.Optional<String> decoded = readNonUtf8Text(target);
                if (decoded.isEmpty()) {
                    return ToolArgs.fail("binary file is not readable as text: " + path);
                }
                text = decoded.orElseThrow();
            } else {
                return ToolOutput.builder().success(false)
                        .error(DaFileTools.readError(read.getMessage(), sessionRoot, path)).build();
            }
            if (text.indexOf('\u0000') >= 0) {
                return ToolArgs.fail("binary file is not readable as text: " + path);
            }
            return page(path, text, offsetOpt, limitOpt);
        }

        private static ToolOutput page(final String path, final String text, final OptionalInt offsetOpt,
                final OptionalInt limitOpt) {
            String[] lines = text.split("\n", -1);
            int totalLines = text.endsWith("\n") ? lines.length - 1 : lines.length;
            int from = offsetOpt.orElse(0);
            if (from > 0 && from >= totalLines) {
                return ToolArgs.fail("offset " + from + " beyond file length " + totalLines);
            }
            int maxLines = limitOpt.orElse(DEFAULT_MAX_LINES);
            StringBuilder content = new StringBuilder();
            int next = from;
            long tokens = 0L;
            while (next < totalLines && next - from < maxLines) {
                String line = lines[next] + (next < lines.length - 1 ? "\n" : "");
                long lineTokens = estimateTokens(line);
                if ((content.length() + line.length() > MAX_CHARS || tokens + lineTokens > MAX_TOKENS) && next > from) {
                    break;
                }
                content.append(line);
                tokens += lineTokens;
                next++;
            }
            boolean truncated = next < totalLines;
            if (truncated) {
                // core 只把 content 交给模型，续读提示须写进正文
                content.append(content.length() == 0 || content.charAt(content.length() - 1) == '\n' ? "" : "\n")
                        .append("[truncated: showing lines ").append(from + 1).append('-').append(next)
                        .append(" of ").append(totalLines).append("; call read_file with offset=").append(next)
                        .append(" to continue]");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", path);
            data.put("content", content.toString());
            data.put("offset", from);
            data.put("totalLines", totalLines);
            data.put("truncated", truncated);
            if (truncated) {
                data.put("nextOffset", next);
            }
            return ToolOutput.builder().success(true).data(data).build();
        }

        // 汉字（CJK 统一表意）按 2 个 token，其余字符按 1/4 个
        private static long estimateTokens(final String text) {
            long cjk = text.codePoints()
                    .filter(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN).count();
            return cjk * 2 + (text.length() - cjk + 3) / 4;
        }

        private static boolean isDecodeFailure(final String message) {
            return message != null && (message.contains("Input length") || message.contains("Malformed")
                    || message.contains("Unmappable"));
        }

        private java.util.Optional<String> readNonUtf8Text(final String target) {
            var raw = sysOperation.fs().readFile(target, FileMode.BYTES, null, null, null, null, 0, Map.of())
                    .join();
            if (raw.getCode() != com.openjiuwen.core.common.exception.StatusCode.SUCCESS.getCode()
                    || raw.getData() == null) {
                return java.util.Optional.empty();
            }
            byte[] bytes = toBytes(raw.getData().getContent());
            for (int i = 0; i < Math.min(bytes.length, BINARY_PROBE_BYTES); i++) {
                if (bytes[i] == 0) {
                    return java.util.Optional.empty();
                }
            }
            try {
                return java.util.Optional.of(FALLBACK_CHARSET.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString());
            } catch (java.nio.charset.CharacterCodingException ex) {
                return java.util.Optional.empty();
            }
        }

        private static byte[] toBytes(final Object content) {
            if (content instanceof byte[] bytes) {
                return bytes;
            }
            if (content instanceof String encoded) {
                try {
                    return Base64.getDecoder().decode(encoded);
                } catch (IllegalArgumentException ex) {
                    return encoded.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
                }
            }
            return new byte[0];
        }

        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    // core 的未找到报错带执行链路与反斜杠路径，改成模型易读的一句
    static String readError(final String message, final Path root, final String path) {
        return message != null && message.contains("File not found") ? "file not found: " + path
                : "read failed: " + WorkspacePaths.sanitize(message, root);
    }

    /**
     * 边界守卫：路径解析并规范化后必须在根内（词法），真实路径也必须在根内（挡住目录联接、
     * 符号链接逃逸），且不得落在推送历史保留区 {@code .push/}（越界或保留区返回空）。
     *
     * @param root 工作目录根（已规范化绝对路径）
     * @param relative 入参路径
     * @return 界内绝对路径；越界/保留区为 Optional.empty()
     */
    public static java.util.Optional<Path> resolveWithinRoot(final Path root, final String relative) {
        if (relative == null || relative.isBlank()) {
            return java.util.Optional.empty();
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
     * 安全字符串转换。
     *
     * @param raw 原始对象
     * @return 字符串（非 String 输入返回空串）
     */
    static String str(final Object raw) {
        return raw instanceof String s ? s : "";
    }

    /**
     * 安全整数转换。
     *
     * @param raw 原始对象
     * @return 整数（非 Number 输入返回 empty）
     */
    static OptionalInt intOrNull(final Object raw) {
        return raw instanceof Number n ? OptionalInt.of(n.intValue()) : OptionalInt.empty();
    }
}
