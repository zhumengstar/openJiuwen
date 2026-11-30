/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.push;

import com.openjiuwen.agents.toolguardrail.workspace.WorkspacePaths;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.da.tools.DaSessionWorkspace;
import com.openjiuwen.da.tools.DaWorkspaceRouting;
import com.openjiuwen.da.tools.env.PushContentRequest;
import com.openjiuwen.da.tools.env.PushFileRequest;
import com.openjiuwen.da.tools.env.PushResult;
import com.openjiuwen.da.tools.env.PushedHistory;
import com.openjiuwen.da.tools.env.SessionOutputChannel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 会话输出通道实现——push_* 工具族的宿主侧输出口（对外契约逐字段对齐 TS
 * 原版，内部承载去重/历史/命名/链接生成）。
 *
 * <p>会话绑定：从工具调用窗口的请求级上下文解析会话 id（过渡期形态；per-Task
 * 工厂注入落地后同一实现改由构造注入会话，SPI 不变）。生效工作区 =
 * {基础根}/{会话段}/（{@link DaSessionWorkspace#effectiveRoot}）。</p>
 *
 * <p>去重身份＝内容 SHA-256（filePath 取文件字节，data 取 UTF-8 字符串），
 * 会话级命中即拒推（{skipped, reason, contentHash, previousPush}），force 绕过
 * ——两层去重的 Java 层；转发层的重复过滤由对端承载。<b>已声明偏差</b>：原版
 * 哈希算法为 MD5，本实现按安全规约（禁弱哈希）与业界内容指纹惯例升为
 * SHA-256——哈希为内部去重身份（64 位十六进制），不参与跨系统比对；推送
 * 成功后结果追加 pushedHistory{totalPushed, recent(10)}，并落账
 * {会话根}/.push/history.jsonl（经 {@link DaPushHistoryStore}）。</p>
 *
 * <p>其余已声明偏差（相对 TS）：filePath 解析无模糊回退（原版的 output 目录名
 * 回退适配其 write_file 改名重映射，本仓 write_file 不改名，直解即达）；
 * push_file 边界为本会话工作区（原版为整个 dataDir，属收紧）。</p>
 *
 * @since 0.1.3
 */
public final class DaSessionOutputChannel implements SessionOutputChannel {
    /**
     * data 入参的展示字符上限（包级可见＝界桩测试直锁；超出部分截断并经 qualityWarning 披露）。
     */
    static final int MAX_DATA_CHARS = 2_000_000;

    /**
     * 文件路径模式的读取/展示字符上限（包级可见＝界桩测试直锁；有界读即此值）。
     */
    static final int MAX_FILE_CONTENT_CHARS = 10_000_000;

    /**
     * 独有暂存临时名的后缀（每次发布尝试结束即尽力删除；包级可见＝测试残留判定直接引用同一常量）。
     */
    static final String STAGE_TEMP_SUFFIX = ".staging";

    /**
     * 文本通道拒绝的二进制扩展名（TS push_content 同集）。
     */
    private static final java.util.Set<String> BINARY_EXTENSIONS = java.util.Set.of(
            ".pptx", ".xlsx", ".xls", ".docx", ".doc", ".pdf", ".zip", ".gz",
            ".tar", ".rar", ".7z", ".png", ".jpg", ".jpeg", ".gif", ".bmp",
            ".ico", ".webp", ".svg", ".mp3", ".mp4", ".wav", ".avi", ".mov",
            ".wmv", ".flv", ".mkv", ".ogg", ".opus", ".sqlite", ".db");

    /**
     * MIME 推断表（TS push_file 同表）。
     */
    private static final Map<String, String> MIME_MAP = Map.ofEntries(
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("doc", "application/msword"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("zip", "application/zip"),
            Map.entry("7z", "application/x-7z-compressed"),
            Map.entry("rar", "application/vnd.rar"),
            Map.entry("tar", "application/x-tar"),
            Map.entry("gz", "application/gzip"),
            Map.entry("bz2", "application/x-bzip2"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"),
            Map.entry("webp", "image/webp"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("mp3", "audio/mpeg"),
            Map.entry("wav", "audio/wav"),
            Map.entry("ogg", "audio/ogg"),
            Map.entry("flac", "audio/flac"),
            Map.entry("mp4", "video/mp4"),
            Map.entry("webm", "video/webm"),
            Map.entry("avi", "video/x-msvideo"),
            Map.entry("mov", "video/quicktime"),
            Map.entry("mkv", "video/x-matroska"),
            Map.entry("txt", "text/plain"),
            Map.entry("csv", "text/csv"),
            Map.entry("json", "application/json"),
            Map.entry("xml", "application/xml"),
            Map.entry("html", "text/html"),
            Map.entry("md", "text/markdown"));

    /**
     * push_content 支持的内容类型（与工具卡片的 enum 同表；模型传表外值时回工具错误）。file 与原版一致保留，
     * 但和 push_file 一样要用户确认（DaPermissionHost：push_content 只有 type=file 交回引擎按 ask 确认）。
     */
    private static final List<String> CONTENT_TYPES = List.of("table", "text", "code", "file", "markdown",
            "chart", "image", "audio", "video");

    /**
     * push_file 下载重名时序号上限（超出改用时间戳）。
     */
    private static final int MAX_NAME_SEQUENCE = 999;

    /**
     * stageFile 并发同名下发布尝试次数（每次取名＋独有暂存＋no-clobber 发布）。
     */
    private static final int STAGE_CONTENTION_ATTEMPTS = 4;

    /**
     * 会话下载目录名（stageFile 暂存发布的落点单点）。
     */
    private static final String OUTPUT_DIR = "output";

    /**
     * 标题暗示深度而内容过短的判定阈值（TS 质量诊断同口径）。
     */
    private static final int SHALLOW_TITLE_THRESHOLD = 100;

    /**
     * 标题深度关键词（TS 质量诊断同集）。
     */
    private static final java.util.regex.Pattern SHALLOW_TITLE_PATTERN =
            java.util.regex.Pattern.compile("报告|分析|总结|白皮书|研究|概览|综合|详细|完整");

    private final Path baseRoot;

    private final String downloadUrlTemplate;

    private final long maxFileBytes;

    private final DaPushHistoryStore store;

    private final SysOperation workspaceChannel;

    /**
     * 构造通道（推送的源文件从本地会话目录取）。
     *
     * @param baseRoot 工作区基础根（会话段的父目录）
     * @param downloadUrlTemplate 下载链接模板（{sessionId}/{fileName} 占位）
     * @param maxFileBytes push_file 与 push_content 文件模式的单文件字节上限
     */
    public DaSessionOutputChannel(final Path baseRoot, final String downloadUrlTemplate,
            final long maxFileBytes) {
        this(baseRoot, downloadUrlTemplate, maxFileBytes, new DaPushHistoryStore(), null);
    }

    /**
     * 构造通道（推送的源文件按执行通道的去处取：沙箱态从沙箱读，与 write_file、bash 写的是同一份）。
     *
     * @param baseRoot 工作区基础根（会话段的父目录）
     * @param downloadUrlTemplate 下载链接模板（{sessionId}/{fileName} 占位）
     * @param maxFileBytes push_file 与 push_content 文件模式的单文件字节上限
     * @param workspaceChannel 文件与命令类工具的执行通道（null 按本地）
     */
    public DaSessionOutputChannel(final Path baseRoot, final String downloadUrlTemplate,
            final long maxFileBytes, final SysOperation workspaceChannel) {
        this(baseRoot, downloadUrlTemplate, maxFileBytes, new DaPushHistoryStore(), workspaceChannel);
    }

    /**
     * 构造通道（带历史仓——测试注入用）。
     *
     * @param baseRoot 工作区基础根
     * @param downloadUrlTemplate 下载链接模板
     * @param maxFileBytes push_file 与 push_content 文件模式的单文件字节上限
     * @param store 推送历史仓
     */
    DaSessionOutputChannel(final Path baseRoot, final String downloadUrlTemplate,
            final long maxFileBytes, final DaPushHistoryStore store) {
        this(baseRoot, downloadUrlTemplate, maxFileBytes, store, null);
    }

    /**
     * 构造通道（带历史仓与执行通道——测试注入用）。
     *
     * @param baseRoot 工作区基础根
     * @param downloadUrlTemplate 下载链接模板
     * @param maxFileBytes push_file 与 push_content 文件模式的单文件字节上限
     * @param store 推送历史仓
     * @param workspaceChannel 文件与命令类工具的执行通道（null 按本地）
     */
    DaSessionOutputChannel(final Path baseRoot, final String downloadUrlTemplate,
            final long maxFileBytes, final DaPushHistoryStore store, final SysOperation workspaceChannel) {
        this.baseRoot = baseRoot.toAbsolutePath().normalize();
        this.downloadUrlTemplate = downloadUrlTemplate;
        this.maxFileBytes = maxFileBytes;
        this.store = store;
        this.workspaceChannel = workspaceChannel;
    }

    /**
     * 文本源读取结果（filePath 模式的边界/二进制/读失败/空文件四态裁定）。
     *
     * @param data 读得内容（失败态为 null）
     * @param resolved 会话内解析路径（失败态为 null）
     * @param failure 失败结果（成功态为 null）
     * @param contentHash 文件内容哈希（读成功时有；算不出时为 null）
     * @param truncated 文件内容是否达读取上限被截断（文件路径模式）
     */
    record TextSource(String data, Path resolved, PushResult failure, String contentHash,
            boolean truncated) {
        TextSource(final String data, final Path resolved, final PushResult failure) {
            this(data, resolved, failure, null, false);
        }
    }

    /**
     * 有界读取结果（文件路径模式）：内容＋是否触上限截断。
     *
     * @param data 读得内容
     * @param truncated 是否触读取上限截断
     */
    record BoundedText(String data, boolean truncated) {
    }

    /**
     * 文件推送上下文（pushResolvedFile 的参数对象）。
     *
     * @param sessionId 会话 id
     * @param sessionRoot 会话工作区根
     * @param source 源文件（会话内已解析）
     * @param size 字节数
     * @param title 卡片标题
     * @param explicitMime 显式 MIME（可空）
     * @param rawPath 原始入参路径（错误回显用）
     * @param contentHash 内容哈希（去重身份；hashFile 失败时回落路径文本哈希——伪哈希参与
     *            权威判重属既有语义面（旧 Entry 同落伪哈希），仅匹配域从不去重变为按伪哈希去重，记档）
     * @param force 强制推送（绕过原子判重）
     */
    record FilePush(String sessionId, Path sessionRoot, Path source, long size, String title,
            String explicitMime, String rawPath, String contentHash, boolean force) {
    }

    /**
     * 本次暂存取得的下载文件名。
     *
     * @param fileName 下载文件名
     */
    private record StagedFile(String fileName) {
    }

    /**
     * 下载文件名的取名结果。
     *
     * @param fileName 下载文件名
     * @param identicalPresent 取名时该名已被内容相同的文件占用（免拷直接复用）；为 false 时该名在取名
     *            时空闲（序号用尽时的时间戳兜底名不查在），归属由硬链接发布裁决
     */
    private record NameChoice(String fileName, boolean identicalPresent) {
    }

    @Override
    public PushResult pushContent(final PushContentRequest request) {
        if (request.type() == null || request.type().isBlank()
                || request.title() == null || request.title().isBlank()) {
            return PushResult.error("type and title are required");
        }
        if (!CONTENT_TYPES.contains(request.type())) {
            return PushResult.error("Unsupported type: " + request.type() + ". Use one of " + CONTENT_TYPES);
        }
        if (DaSessionWorkspace.currentSessionId().isEmpty()) {
            return PushResult.error("No session context — push_content requires an active session");
        }
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        if (request.filePath() != null && !request.filePath().isBlank()) {
            Optional<String> blocked = DaWorkspaceRouting.of(workspaceChannel).prepare(sessionRoot);
            if (blocked.isPresent()) {
                return PushResult.error(blocked.orElseThrow());
            }
        }
        TextSource source = readTextSource(sessionRoot, request.filePath());
        if (source.failure() != null) {
            return source.failure();
        }
        String data = source.data() != null ? source.data()
                : (request.data() == null ? "" : request.data());
        if (data.isEmpty()) {
            return PushResult.error("No data provided. Either 'data' or 'filePath' must be supplied.");
        }
        Optional<String> contentHash = source.resolved() != null
                ? Optional.ofNullable(source.contentHash()) : Optional.of(hashText(data));
        Map<String, Object> fields = buildContentFields(request, data, source.resolved(),
                source.truncated());
        DaPushHistoryStore.Entry candidate = new DaPushHistoryStore.Entry(
                // 伪哈希回落（hashFile 失败时的既有语义面）记档：文件模式 hashFile 失败时 contentHash
                // 为空、直接落账不判重，落账哈希＝有界读后内容的文本哈希——此后恰等于该前缀的
                // data 模式推送会伪命中判 skipped（文件×文件不判重不伪去重；push_file 侧路径文本
                // 回落恒非空、同名路径的文件×文件伪去重可达，彼处记档）；窗口极窄，行为不改
                contentHash.orElseGet(() -> hashText(data)),
                "push_content", request.title(), String.valueOf(fields.get("timestamp")),
                null, null, null);
        // #470：判重与入账原子化（此前两步非原子，并行工具调用可双双通过检查落库）
        Optional<DaPushHistoryStore.Entry> duplicate;
        if (request.force() || contentHash.isEmpty()) {
            store.append(sessionRoot, candidate);
            duplicate = Optional.empty();
        } else {
            duplicate = store.appendUnlessDuplicate(sessionRoot, candidate);
        }
        if (duplicate.isPresent()) {
            return duplicateResult("push_content", contentHash.orElseThrow(), duplicate.orElseThrow());
        }
        return PushResult.ok(appendHistory(sessionRoot, fields));
    }

    @Override
    public PushResult pushFile(final PushFileRequest request) {
        if (request.filePath() == null || request.filePath().isBlank()
                || request.title() == null || request.title().isBlank()) {
            return PushResult.error("filePath and title are required");
        }
        Optional<String> session = DaSessionWorkspace.currentSessionId();
        if (session.isEmpty()) {
            return PushResult.error("No session context — push_file requires an active session");
        }
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        DaWorkspaceRouting routing = DaWorkspaceRouting.of(workspaceChannel);
        Optional<String> blocked = routing.prepare(sessionRoot);
        if (blocked.isPresent()) {
            return PushResult.error(blocked.orElseThrow());
        }
        Optional<Path> inside = resolveInside(sessionRoot, request.filePath());
        if (inside.isEmpty()) {
            return PushResult.error("Access denied: filePath outside the session workspace. "
                    + "push_file is sandboxed to the session workspace.");
        }
        if (DaSessionWorkspace.targetsPushArea(sessionRoot, inside.orElseThrow())) {
            return PushResult.error("Access denied: filePath is in a reserved area.");
        }
        Optional<Path> fetched;
        try {
            fetched = routing.fetch(inside.orElseThrow(), maxFileBytes);
        } catch (DaWorkspaceRouting.FileTooLargeException ex) {
            return PushResult.error("File exceeds push size limit (max " + ex.limit() + " bytes): "
                    + request.filePath());
        } catch (IOException | RuntimeException ex) {
            return PushResult.error("Cannot read file: " + request.filePath()
                    + " — " + ex.getClass().getSimpleName());
        }
        if (fetched.isEmpty()) {
            return PushResult.error("File not found: " + request.filePath());
        }
        Path source = fetched.orElseThrow();
        try {
            return pushReadable(request, session.orElseThrow(), sessionRoot, source);
        } finally {
            routing.discard(source);
        }
    }

    // 源文件已在本地可读（沙箱态是从沙箱读出的临时副本）：判大小、判重、暂存进下载目录
    private PushResult pushReadable(final PushFileRequest request, final String sessionId, final Path sessionRoot,
            final Path source) {
        try {
            long size = Files.size(source);
            if (size > maxFileBytes) {
                return PushResult.error("File exceeds push size limit (max "
                        + maxFileBytes + " bytes): " + request.filePath());
            }
            Optional<String> contentHash = hashFile(source);
            Optional<PushResult> duplicate = dedupCheck(sessionRoot, "push_file", contentHash,
                    request.force());
            if (duplicate.isPresent()) {
                return duplicate.orElseThrow();
            }
            return pushResolvedFile(new FilePush(sessionId, sessionRoot, source, size,
                    request.title(), request.mimeType(), request.filePath(),
                    contentHash.orElseGet(() -> hashText(request.filePath())), request.force()));
        } catch (IOException | RuntimeException ex) {
            // 异常原文可带绝对路径，不外露（与 stageFile/readTextSource 同口径）；此 catch 兜
            // 取大小/哈希/判重/落账全链（暂存失败在 pushResolvedFile 的专用 catch 收口，不到此），
            // 文案不误标为 stat 单步
            return PushResult.error("Failed to push file: " + request.filePath()
                    + " — " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public PushedHistory listPushed(final int limit) {
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        List<DaPushHistoryStore.Entry> entries = store.entries(sessionRoot);
        int from = Math.max(0, entries.size() - Math.max(0, limit));
        List<Map<String, Object>> items = new ArrayList<>();
        for (DaPushHistoryStore.Entry entry : entries.subList(from, entries.size())) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", entry.title());
            item.put("pushedVia", entry.toolName());
            if (entry.fileName() != null) {
                item.put("fileName", entry.fileName());
            }
            if (entry.fileSize() != null) {
                item.put("fileSize", entry.fileSize());
            }
            if (entry.mimeType() != null) {
                item.put("mimeType", entry.mimeType());
            }
            item.put("timestamp", entry.timestamp());
            item.put("contentHash", hashPrefix(entry.contentHash()));
            items.add(item);
        }
        return new PushedHistory(entries.size(), items);
    }

    /**
     * 把源文件暂存进会话 output 目录（下载文件名保持原名；已有同名且内容不同时加序号，
     * 不覆盖之前推送的下载）。
     *
     * @param push 文件推送上下文
     * @return 暂存结果
     */
    private StagedFile stageFile(final FilePush push) {
        String sourceName = push.source().getFileName() == null
                ? "file" : push.source().getFileName().toString();
        Path outputDir = push.sessionRoot().resolve(OUTPUT_DIR);
        try {
            Path source = push.source().toAbsolutePath().normalize();
            if (outputDir.toAbsolutePath().normalize().equals(source.getParent())) {
                return new StagedFile(sourceName);
            }
            Files.createDirectories(outputDir);
            // 并发同名竞态的结构性消解：每次尝试＝取名 → 拷到 UUID 独有临时名（无共享目标句柄，
            // Windows 无锁可撞）→ 硬链接 no-clobber 发布（Files.createLink：POSIX link(2) 与 NTFS
            // 均为内核级原子操作，撞已存在目标必得 FileAlreadyExistsException——Files.move 的
            // 先查后搬在 POSIX 有 μs 级 TOCTOU 窗口可静默覆盖，不可用）。取名时已被同内容文件占用
            // 的名字免拷直接复用（force 重推不失基座的零拷贝快速路径）；取名时空闲的名字只由链接
            // 发布裁决归属、不再二次查在——查在后复用会把并发方刚发布的异内容同名文件当成自己的。
            // 撞已存在时目标必是完整文件（链接发布不暴露半份内容）：内容与源一致＝复用
            // （由权威判重收口为 skipped），不一致＝重新取名续试。判重命中只返回
            // skipped、不删本次副本（已删的败者清理会拆除并发 force 复用者刚交付的下载，见
            // pushResolvedFile 注释）。NoSuchFile 且源已消失＝源被并发删除，不可恢复直出。硬链接要求
            // 同卷——暂存与目标同目录即满足；不支持硬链接的文件系统上 createLink 抛异常按普通失败处理
            IOException lastRace = null;
            for (int attempt = 0; attempt < STAGE_CONTENTION_ATTEMPTS; attempt++) {
                Path staging = outputDir.resolve(sourceName + "-" + UUID.randomUUID()
                        + STAGE_TEMP_SUFFIX);
                try {
                    NameChoice choice = stagedName(outputDir, source, sourceName);
                    if (choice.identicalPresent()) {
                        return new StagedFile(choice.fileName());
                    }
                    Path target = outputDir.resolve(choice.fileName());
                    Files.copy(source, staging);
                    try {
                        Files.createLink(target, staging);
                        return new StagedFile(choice.fileName());
                    } catch (FileAlreadyExistsException raced) {
                        if (Files.mismatch(target, source) == -1L) {
                            return new StagedFile(choice.fileName());
                        }
                        lastRace = raced;
                    }
                } catch (NoSuchFileException vanished) {
                    if (!Files.exists(source)) {
                        throw vanished;
                    }
                    lastRace = vanished;
                } catch (AccessDeniedException denied) {
                    // 真权限错不可重试（重试也不会好），直出
                    throw denied;
                } finally {
                    discardStaging(staging);
                }
            }
            // 耗尽文案内联最后一次竞争原因：stage 失败 WARN 只打一层 cause，内联使竞争原文
            // （含目标路径，服务端日志口径允许；用户文案仍只带类名）在同一行可见
            throw new IOException(
                    "staging name contention exhausted for " + sourceName + ": " + lastRace, lastRace);
        } catch (IOException | RuntimeException ex) {
            // 异常原文带绝对路径，不外露（与 readTextSource 同口径）；原因链随 pushResolvedFile 的 WARN 留痕
            throw new IllegalStateException("Failed to stage file into session output: " + push.rawPath()
                    + " — " + ex.getClass().getSimpleName(), ex);
        }
    }

    /**
     * 尽力删除一次发布尝试的暂存临时文件。删除失败（如 Windows 上被杀毒或索引进程短暂占用）只记
     * WARN、不抛出：调用点在 finally，抛出会吞掉已执行的 return。残留不进账本、任何推送结果都不
     * 引用它，只占空间；引擎本身不回收会话工作区文件，残留是否清理取决于宿主侧的工作区生命周期
     * （进程被强杀时 finally 不执行，同样会留下残留）。
     *
     * @param staging 暂存临时文件
     */
    private static void discardStaging(final Path staging) {
        try {
            Files.deleteIfExists(staging);
        } catch (IOException cleanupFailure) {
            org.slf4j.LoggerFactory.getLogger(DaSessionOutputChannel.class).warn(
                    "push_file staging temp cleanup failed fileName={}: {}",
                    staging.getFileName(), cleanupFailure.getMessage());
        }
    }

    private PushResult pushResolvedFile(final FilePush push) {
        String mimeType = push.explicitMime() != null && !push.explicitMime().isBlank()
                ? push.explicitMime() : inferMime(push.source().getFileName() == null
                ? "file" : push.source().getFileName().toString());
        StagedFile staged;
        try {
            staged = stageFile(push);
        } catch (IllegalStateException stagingFailure) {
            // 用户可见文案不带绝对路径；服务端 WARN 留诊断（自身 message＋原因链，耗尽态无
            // cause 时 message 即关键信息，不丢）
            org.slf4j.LoggerFactory.getLogger(DaSessionOutputChannel.class).warn(
                    "stage file failed rawPath={}: {} | cause={}", push.rawPath(),
                    stagingFailure.getMessage(), String.valueOf(stagingFailure.getCause()));
            return PushResult.error(stagingFailure.getMessage());
        }
        String finalName = staged.fileName();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("pushed", true);
        fields.put("type", "file");
        fields.put("title", push.title());
        fields.put("fileName", finalName);
        fields.put("fileSize", push.size());
        fields.put("mimeType", mimeType);
        fields.put("downloadUrl", downloadUrl(push.sessionId(), finalName));
        fields.put("timestamp", nowIso());
        // #470：入口的 dedupCheck 只是快速路径（非权威），判重权威在落库临界区——
        // 并行下两个同内容 push_file 仍可能同时走到这里，此处原子判重收口
        DaPushHistoryStore.Entry candidate = new DaPushHistoryStore.Entry(push.contentHash(),
                "push_file", push.title(), String.valueOf(fields.get("timestamp")),
                finalName, push.size(), mimeType);
        Optional<DaPushHistoryStore.Entry> duplicate;
        if (push.force()) {
            store.append(push.sessionRoot(), candidate);
            duplicate = Optional.empty();
        } else {
            duplicate = store.appendUnlessDuplicate(push.sessionRoot(), candidate);
        }
        if (duplicate.isPresent()) {
            // 判重命中只返回 skipped，不删本次暂存的副本：删除权一旦离开判重临界区、凭本次调用
            // 的局部记忆行使（曾在场的「孤儿清理」），并发 force 复用者刚交付的下载就会被拆成死链；
            // 冗余副本与胜者已交付内容全等、不进任何账本，量级上界＝并发败者数（回退评审发现 5，
            // 见 MR 描述记档）
            DaPushHistoryStore.Entry winner = duplicate.orElseThrow();
            return duplicateResult("push_file", push.contentHash(), winner);
        }
        return PushResult.ok(appendHistory(push.sessionRoot(), fields));
    }

    /**
     * 文件路径模式的可读性守卫（保留区与二进制扩展名，TS 同集）。
     *
     * @param sessionRoot 会话工作区根
     * @param resolved 会话内已解析路径
     * @return 命中守卫时的错误结果；可读为空
     */
    private static Optional<PushResult> readableFileViolation(final Path sessionRoot, final Path resolved) {
        if (DaSessionWorkspace.targetsPushArea(sessionRoot, resolved)) {
            return Optional.of(PushResult.error(
                    "Access denied: filePath is in a reserved area."));
        }
        String lower = resolved.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot >= 0 && BINARY_EXTENSIONS.contains(lower.substring(dot))) {
            return Optional.of(PushResult.error("Cannot push binary file \"" + lower.substring(dot)
                    + "\" as text content. Use push_file instead to deliver binary files to the user."));
        }
        return Optional.empty();
    }

    /**
     * 有界读取文件内容（文件路径模式）：此前 readString 无界（10M 上限只是展示截断），会话工作区
     * 内的超大文件可打内存——读取上限即截断上限，超出部分本就不进卡片；解码取 REPORT 语义
     * （Files.readString 对非法 UTF-8 抛 MalformedInputException——容错替换会静默改写内容，维持
     * 原报错口径）。边角：报错只及于读取窗口（含截断判定的补读窗）内的字节——丢弃尾部深处的
     * 非法字节不再使推送失败（尾部本就不读取、截断已披露）；cap 前与基座同报错。
     *
     * @param readable 可读文件
     * @return 内容与是否触上限截断
     * @throws IOException 读取或解码失败
     */
    private static BoundedText readBoundedText(final Path readable) throws IOException {
        StringBuilder collected = new StringBuilder();
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (InputStream raw = Files.newInputStream(readable);
                BufferedReader reader = new BufferedReader(new InputStreamReader(raw, decoder))) {
            char[] window = new char[8192];
            int read;
            int leftover = 0;
            while (collected.length() < MAX_FILE_CONTENT_CHARS && (read = reader.read(window)) >= 0) {
                int take = Math.min(read, MAX_FILE_CONTENT_CHARS - collected.length());
                collected.append(window, 0, take);
                leftover = read - take;
            }
            // 截断判定＝当前窗口残余（超出部分在本轮窗口里被丢弃）或补读仍有剩余；正好等于
            // 上限的完整文件不算截断。常规文件末轮读取在窗口内即被丢弃，由残余项覆盖；
            // 补读项为防御性（Reader 短读恰落在上限边界时才生效，测试不可构造）
            boolean truncated = leftover > 0
                    || (collected.length() == MAX_FILE_CONTENT_CHARS && reader.read(window) > 0);
            return new BoundedText(collected.toString(), truncated);
        }
    }

    private TextSource readTextSource(final Path sessionRoot, final String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return new TextSource(null, null, null);
        }
        Optional<Path> inside = resolveInside(sessionRoot, filePath);
        if (inside.isEmpty()) {
            return new TextSource(null, null, PushResult.error(
                    "Access denied: filePath outside the session workspace. "
                            + "push_content is sandboxed to the session workspace."));
        }
        Path resolved = inside.orElseThrow();
        Optional<PushResult> violation = readableFileViolation(sessionRoot, resolved);
        if (violation.isPresent()) {
            return new TextSource(null, null, violation.orElseThrow());
        }
        DaWorkspaceRouting routing = DaWorkspaceRouting.of(workspaceChannel);
        Path readable = null;
        try {
            Optional<Path> fetched = routing.fetch(resolved, maxFileBytes);
            if (fetched.isEmpty()) {
                throw new NoSuchFileException(filePath);
            }
            readable = fetched.orElseThrow();
            // 与 push_file 同一字节上限：沙箱态取回时已查，本地态取回直接返回原文件，不在此处查则判重
            // 哈希会读完整个文件
            long size = Files.size(readable);
            if (size > maxFileBytes) {
                throw new DaWorkspaceRouting.FileTooLargeException(readable.toString(), size, maxFileBytes);
            }
            BoundedText text = readBoundedText(readable);
            if (text.data().isEmpty()) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("pushed", false);
                empty.put("error", "File \"" + filePath
                        + "\" is empty. Ensure the sub-agent wrote its output before pushing.");
                return new TextSource(null, null, PushResult.ok(empty));
            }
            return new TextSource(text.data(), resolved, null, hashFile(readable).orElse(null),
                    text.truncated());
        } catch (DaWorkspaceRouting.FileTooLargeException ex) {
            return new TextSource(null, null, PushResult.error("Failed to read file: " + filePath
                    + " — file exceeds push size limit (max " + ex.limit() + " bytes)"));
        } catch (IOException | RuntimeException ex) {
            // 异常原文带绝对路径，不外露
            return new TextSource(null, null, PushResult.error("Failed to read file: " + filePath
                    + (ex instanceof NoSuchFileException ? " — file not found"
                            : " — " + ex.getClass().getSimpleName())));
        } finally {
            routing.discard(readable);
        }
    }

    /**
     * 截断披露文案（两种模式 dataLength 语义不同，逐模式写明）：文件模式在有界读时截断、
     * dataLength 为实际读取长度；data 模式在展示时截断、dataLength 为原始长度；未触限为空。
     *
     * @param truncated 文件模式有界读是否触上限截断
     * @param dataMode 是否 data 入参模式（非文件路径模式）
     * @param length 内容长度（data 模式为原始长度；文件模式传入实际读取长度、该分支不消费）
     * @return 披露文案；未触限为 {@link Optional#empty()}
     */
    private static Optional<String> truncationDisclosure(final boolean truncated, final boolean dataMode,
            final int length) {
        if (truncated) {
            return Optional.of("文件内容超过 " + MAX_FILE_CONTENT_CHARS
                    + " 字符读取上限，已截断（dataLength 为实际读取长度）");
        }
        if (dataMode && length > MAX_DATA_CHARS) {
            return Optional.of("内容超过 " + MAX_DATA_CHARS
                    + " 字符展示上限，已截断（dataLength 为原始长度）");
        }
        return Optional.empty();
    }

    private Map<String, Object> buildContentFields(final PushContentRequest request, final String data,
            final Path resolvedFilePath, final boolean truncated) {
        int maxData = resolvedFilePath != null ? MAX_FILE_CONTENT_CHARS : MAX_DATA_CHARS;
        List<String> diagnostic = new ArrayList<>(
                qualityDiagnostic(request.title(), data, resolvedFilePath != null));
        truncationDisclosure(truncated, resolvedFilePath == null, data.length())
                .ifPresent(diagnostic::add);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("pushed", true);
        fields.put("type", request.type());
        fields.put("title", request.title());
        fields.put("data", data.length() > maxData ? data.substring(0, maxData) : data);
        fields.put("dataLength", data.length());
        if (request.format() != null && !request.format().isBlank()) {
            fields.put("format", request.format());
        }
        fields.put("timestamp", nowIso());
        if (resolvedFilePath != null) {
            fields.put("filePath", request.filePath());
        }
        if (!diagnostic.isEmpty()) {
            fields.put("qualityWarning", String.join(" ", diagnostic));
        }
        return fields;
    }

    /**
     * 快速路径判重（非权威——#470 的判重权威在 {@link DaPushHistoryStore#appendUnlessDuplicate}
     * 的临界区；本方法仅供 push_file 入口在暂存下载文件前提前短路，串行重复在此即返回）。
     *
     * @param sessionRoot 会话工作区根
     * @param toolName 工具名（同工具内才去重——卡片与下载文件是两种交付）
     * @param contentHash 内容哈希（缺省不去重）
     * @param force 强制推送
     * @return 重复时的跳过结果
     */
    private Optional<PushResult> dedupCheck(final Path sessionRoot, final String toolName,
            final Optional<String> contentHash, final boolean force) {
        if (force || contentHash.isEmpty()) {
            return Optional.empty();
        }
        String hash = contentHash.orElseThrow();
        for (DaPushHistoryStore.Entry entry : store.entries(sessionRoot)) {
            // 只在同一工具内去重（与原版不同：原版跨 push_content / push_file 共用去重）。卡片和下载文件是两种交付，
            // 跨工具去重时推过卡片后再要下载文件会被当成重复跳过，只能 force 再推、多弹一次确认
            if (entry.matches(toolName, hash)) {
                return Optional.of(duplicateResult(toolName, hash, entry));
            }
        }
        return Optional.empty();
    }

    private static PushResult duplicateResult(final String toolName, final String hash,
            final DaPushHistoryStore.Entry entry) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("skipped", true);
        fields.put("reason", "Duplicate " + toolName + " — same content (SHA-256: "
                + hashPrefix(hash) + ") was already pushed as \"" + entry.title()
                + "\" at " + entry.timestamp()
                + ". Use force=true to re-push if the user explicitly requested it.");
        fields.put("contentHash", hash);
        fields.put("previousPush", entry.toMap());
        return PushResult.ok(fields);
    }

    private Map<String, Object> appendHistory(final Path sessionRoot, final Map<String, Object> fields) {
        List<DaPushHistoryStore.Entry> entries = store.entries(sessionRoot);
        int from = Math.max(0, entries.size() - 10);
        List<Map<String, Object>> recent = new ArrayList<>();
        for (DaPushHistoryStore.Entry entry : entries.subList(from, entries.size())) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", entry.title());
            item.put("toolName", entry.toolName());
            if (entry.fileName() != null) {
                item.put("fileName", entry.fileName());
            }
            if (entry.fileSize() != null) {
                item.put("fileSize", entry.fileSize());
            }
            item.put("timestamp", entry.timestamp());
            item.put("hash", hashPrefix(entry.contentHash()));
            recent.add(item);
        }
        Map<String, Object> augmented = new LinkedHashMap<>(fields);
        augmented.put("pushedHistory", Map.of("totalPushed", entries.size(), "recent", recent));
        return augmented;
    }

    private Optional<Path> resolveInside(final Path root, final String relative) {
        Path resolved = root.resolve(relative).normalize();
        // 词法在界内之外，真实路径也须在界内（目录联接、符号链接指向工作区外的文件不得推送）
        return resolved.startsWith(root) && WorkspacePaths.isRealPathInside(root, resolved)
                ? Optional.of(resolved) : Optional.empty();
    }

    /**
     * 文件内容 SHA-256（流式——大文件分块更新摘要，不整读进内存；
     * 上限内 100MB 级文件避免每次推送分配等长 byte[]）。
     *
     * @param file 目标文件
     * @return 十六进制摘要（读取失败为空）
     */
    private Optional<String> hashFile(final Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            return Optional.of(HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | NoSuchAlgorithmException | RuntimeException ex) {
            return Optional.empty();
        }
    }

    private String hashText(final String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private String downloadUrl(final String sessionId, final String fileName) {
        return downloadUrlTemplate
                .replace("{sessionId}", sessionId)
                .replace("{fileName}", encodeUriComponent(fileName));
    }

    private static List<String> qualityDiagnostic(final String title, final String data,
            final boolean fromFile) {
        List<String> diagnostic = new ArrayList<>();
        if (data.length() < SHALLOW_TITLE_THRESHOLD && title != null
                && SHALLOW_TITLE_PATTERN.matcher(title).find()) {
            diagnostic.add("内容长度（" + data.length() + "字符）与标题\"" + title
                    + "\"暗示的深度不匹配。如果分析尚未完成，请先补充内容再推送；"
                    + "如果是简短总结，建议直接文字输出而非使用 push_content。");
        }
        if (fromFile && data.length() < 50) {
            diagnostic.add("文件内容仅 " + data.length() + " 字符。如果是子 Agent 的输出，"
                    + "可能子 Agent 尚未完成写入就结束了。"
                    + "建议用 read_file 检查文件是否完整。");
        }
        return diagnostic;
    }

    private static String inferMime(final String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "application/octet-stream";
        }
        return MIME_MAP.getOrDefault(fileName.substring(dot + 1).toLowerCase(Locale.ROOT),
                "application/octet-stream");
    }

    /**
     * output/ 下的下载文件名：原名没被占用、或占用它的文件内容相同（同一文件再推）时用原名，
     * 否则依次试「原名 (1).扩展名」「原名 (2).扩展名」……（与浏览器给重名下载加序号的写法一致）。
     *
     * @param outputDir 会话 output 目录
     * @param source 源文件
     * @param originalName 原文件名
     * @return 取名结果（下载文件名，及取名时该名是否已被同内容文件占用）
     * @throws IOException 比对已有文件失败
     */
    private static NameChoice stagedName(final Path outputDir, final Path source, final String originalName)
            throws IOException {
        int dot = originalName.lastIndexOf('.');
        String stem = dot > 0 ? originalName.substring(0, dot) : originalName;
        String extension = dot > 0 ? originalName.substring(dot) : "";
        for (int i = 0; i <= MAX_NAME_SEQUENCE; i++) {
            String candidate = i == 0 ? originalName : stem + " (" + i + ")" + extension;
            Path target = outputDir.resolve(candidate);
            if (!Files.exists(target)) {
                return new NameChoice(candidate, false);
            }
            if (Files.mismatch(target, source) == -1L) {
                return new NameChoice(candidate, true);
            }
        }
        return new NameChoice(stem + " (" + System.currentTimeMillis() + ")" + extension, false);
    }

    /**
     * encodeURIComponent 语义（JS 同款字符集：字母数字与 -_.!~*'() 原样）。
     *
     * @param value 待编码值
     * @return 编码结果
     */
    static String encodeUriComponent(final String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("%7E", "~").replace("%21", "!")
                .replace("%27", "'").replace("%28", "(").replace("%29", ")")
                .replace("%2A", "*");
    }

    private static String hashPrefix(final String hash) {
        return hash == null ? "" : hash.substring(0, Math.min(8, hash.length()));
    }

    private static String nowIso() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(ZoneOffset.UTC).format(Instant.now());
    }

    private static String sha256Hex(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest unavailable", ex);
        }
    }
}
