/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.BaseFsOperation.FileMode;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.WeakHashMap;

/**
 * 文件与命令类工具的执行去处，由沙箱开关与沙箱地址决定三态：
 * <ul>
 *   <li>{@link Mode#LOCAL}：开关关闭，在引擎本地的会话工作区执行；</li>
 *   <li>{@link Mode#SANDBOX}：开关打开且配了地址，读写、列目录、检索、执行命令、推送取文件全部经沙箱通道，
 *       会话的工作文件只有沙箱里这一份。引擎本地只留两类文件：别处放进会话目录的输入（对话附件等，
 *       每次执行前同步进沙箱，见 {@link DaSandboxWorkspaceSync}），以及 push_file 暂存给前端后端下载的副本
 *       （同样同步进沙箱，两边看到的目录一致）；</li>
 *   <li>{@link Mode#NOT_CONFIGURED}：开关打开但没配地址，这些工具一律不执行，返回 {@link #NOT_CONFIGURED_MESSAGE}。</li>
 * </ul>
 *
 * <p>去处按执行通道实例绑定（宿主装配时 {@link #bind}）；没绑定的通道按卡上的模式推定，
 * LOCAL 卡本地、SANDBOX 卡沙箱。</p>
 *
 * @since 0.1.3
 */
public final class DaWorkspaceRouting {
    /** 开关打开但没配沙箱地址时，文件与命令类工具的统一回复。 */
    public static final String NOT_CONFIGURED_MESSAGE = "The sandbox is enabled but no sandbox server URL is "
            + "configured, so file and command tools (read/write/edit/list files, glob, grep, bash, push_file) "
            + "are not executed. Ask the administrator to set JIUWENBOX_URL, or to turn the sandbox off with "
            + "OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED=false.";

    private static final Map<SysOperation, DaWorkspaceRouting> BOUND =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final DaWorkspaceRouting DETACHED_LOCAL = new DaWorkspaceRouting(Mode.LOCAL, null);

    private static final int SHELL_TIMEOUT_SECONDS = 30;

    private final Mode mode;

    private final SysOperation channel;

    private final DaSandboxWorkspaceSync sync;

    private DaWorkspaceRouting(final Mode mode, final SysOperation channel) {
        this.mode = mode;
        this.channel = channel;
        this.sync = mode == Mode.SANDBOX ? new DaSandboxWorkspaceSync(channel) : null;
    }

    /**
     * 执行去处。
     */
    public enum Mode {
        /** 引擎本地执行。 */
        LOCAL,
        /** 全部经沙箱执行。 */
        SANDBOX,
        /** 开关打开但没配沙箱地址：不执行。 */
        NOT_CONFIGURED
    }

    /**
     * 由沙箱开关与地址定执行去处。
     *
     * @param sandboxEnabled 沙箱开关
     * @param serviceUrl 沙箱服务地址（可空）
     * @return 执行去处
     */
    public static Mode resolve(final boolean sandboxEnabled, final String serviceUrl) {
        if (!sandboxEnabled) {
            return Mode.LOCAL;
        }
        return serviceUrl == null || serviceUrl.isBlank() ? Mode.NOT_CONFIGURED : Mode.SANDBOX;
    }

    /**
     * 给执行通道绑定去处（宿主装配时调用）。
     *
     * @param channel 执行通道
     * @param mode 执行去处
     * @return 绑定后的去处
     */
    public static DaWorkspaceRouting bind(final SysOperation channel, final Mode mode) {
        DaWorkspaceRouting routing = new DaWorkspaceRouting(mode, channel);
        BOUND.put(channel, routing);
        return routing;
    }

    /**
     * 取执行通道的去处：绑定过的按绑定，没绑定的按卡上的模式推定（推定结果随通道缓存，同步状态不丢）。
     *
     * @param channel 执行通道（null 按本地）
     * @return 执行去处
     */
    public static DaWorkspaceRouting of(final SysOperation channel) {
        if (channel == null) {
            return DETACHED_LOCAL;
        }
        synchronized (BOUND) {
            return BOUND.computeIfAbsent(channel, key -> new DaWorkspaceRouting(
                    key.getMode() == OperationMode.SANDBOX ? Mode.SANDBOX : Mode.LOCAL, key));
        }
    }

    /**
     * 执行去处。
     *
     * @return 执行去处
     */
    public Mode mode() {
        return mode;
    }

    /**
     * 是否经沙箱执行。
     *
     * @return 沙箱态为 true
     */
    public boolean isSandbox() {
        return mode == Mode.SANDBOX;
    }

    /**
     * 工具动工作区之前调用：没配沙箱地址时给出拒绝原因；沙箱态先把会话目录建好、把本地输入同步进沙箱。
     *
     * @param sessionRoot 会话工作区根（本地路径；沙箱里是同一路径）
     * @return 不能执行的原因（可以执行时为空）
     */
    public Optional<String> prepare(final Path sessionRoot) {
        if (mode == Mode.NOT_CONFIGURED) {
            return Optional.of(NOT_CONFIGURED_MESSAGE);
        }
        return sync == null ? Optional.empty() : sync.prepare(sessionRoot);
    }

    /**
     * {@link #prepare} 的工具信封形态：不能执行时返回失败信封。
     *
     * @param channel 工具持有的执行通道
     * @param sessionRoot 会话工作区根
     * @return 失败信封（可以执行时为空）
     */
    public static Optional<ToolOutput> blocked(final SysOperation channel, final Path sessionRoot) {
        return of(channel).prepare(sessionRoot).map(ToolArgs::fail);
    }

    /**
     * 路径是不是目录（沙箱态看沙箱里）。
     *
     * @param path 绝对路径
     * @return 是目录为 true
     */
    public boolean isDirectory(final Path path) {
        return isSandbox() ? kindInSandbox(path).filter(Boolean::booleanValue).isPresent() : Files.isDirectory(path);
    }

    /**
     * 路径是不是普通文件（沙箱态看沙箱里）。
     *
     * @param path 绝对路径
     * @return 是文件为 true
     */
    public boolean isRegularFile(final Path path) {
        return isSandbox() ? kindInSandbox(path).filter(isDir -> !isDir).isPresent() : Files.isRegularFile(path);
    }

    /**
     * 路径是否存在（沙箱态看沙箱里）。
     *
     * @param path 绝对路径
     * @return 存在为 true
     */
    public boolean exists(final Path path) {
        return isSandbox() ? kindInSandbox(path).isPresent() : Files.exists(path);
    }

    /**
     * 递归列出目录下的文件（只在沙箱态用；本地态由调用方直接遍历）。
     *
     * @param dir 目录绝对路径
     * @return 文件条目（列失败时为空表）
     */
    public List<FileSystemItem> listFilesRecursively(final Path dir) {
        var listed = channel.fs().listFiles(dir.toString(), true, null, null, false, null, Map.of()).join();
        if (listed.getCode() != StatusCode.SUCCESS.getCode()) {
            return List.of();
        }
        List<FileSystemItem> items = listed.getData() == null || listed.getData().getListItems() == null
                ? List.of() : listed.getData().getListItems();
        List<FileSystemItem> files = new ArrayList<>();
        for (FileSystemItem item : items) {
            if (!item.isDirectory()) {
                files.add(item);
            }
        }
        return files;
    }

    /**
     * 文件大小（沙箱态按父目录列一层取列表里的大小，不读内容）。读整份内容之前先用它判上限。
     *
     * @param file 绝对路径
     * @return 字节数；不存在或不是普通文件时为空
     */
    public OptionalLong fileSize(final Path file) {
        if (!isSandbox()) {
            try {
                return Files.isRegularFile(file) ? OptionalLong.of(Files.size(file)) : OptionalLong.empty();
            } catch (IOException ex) {
                return OptionalLong.empty();
            }
        }
        Path parent = file.getParent();
        if (parent == null) {
            return OptionalLong.empty();
        }
        var files = channel.fs().listFiles(parent.toString(), false, null, null, false, null, Map.of()).join();
        if (files.getCode() != StatusCode.SUCCESS.getCode() || files.getData() == null) {
            return OptionalLong.empty();
        }
        return find(files.getData().getListItems(), normalized(file.toString()))
                .map(item -> OptionalLong.of(listedSize(item))).orElseGet(OptionalLong::empty);
    }

    /**
     * 读整份文件（沙箱态从沙箱读）。会把内容整个放进内存，调用方先用 {@link #fileSize} 判上限。
     *
     * @param file 绝对路径
     * @return 文件内容
     * @throws IOException 不存在或读不了
     */
    public byte[] readBytes(final Path file) throws IOException {
        if (!isSandbox()) {
            return Files.readAllBytes(file);
        }
        var read = channel.fs().readFile(file.toString(), FileMode.BYTES, null, null, null, null, 0, Map.of())
                .join();
        if (read.getCode() != StatusCode.SUCCESS.getCode() || read.getData() == null
                || read.getData().getContent() == null) {
            throw new NoSuchFileException(file.toString());
        }
        Object content = read.getData().getContent();
        return content instanceof byte[] bytes ? bytes : String.valueOf(content).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 取一份能在本地读的文件：本地态就是原文件；沙箱态先按列表大小判上限，再从沙箱下载进临时目录（文件名不变），
     * 用完交 {@link #discard} 删掉。推送时用：下载副本由前端后端从本地输出目录提供。
     *
     * <p>沙箱态超过上限的文件不下载：通道的下载会把整份内容先读进内存。</p>
     *
     * @param file 会话内的绝对路径
     * @param maxBytes 沙箱态允许下载的最大字节数
     * @return 本地可读的文件；不存在时为空
     * @throws FileTooLargeException 沙箱里的文件超过上限
     * @throws IOException 下载或写临时文件失败
     */
    public Optional<Path> fetch(final Path file, final long maxBytes) throws IOException {
        if (!isSandbox()) {
            return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
        }
        OptionalLong size = fileSize(file);
        if (size.isEmpty()) {
            return Optional.empty();
        }
        if (size.getAsLong() > maxBytes) {
            throw new FileTooLargeException(file.toString(), size.getAsLong(), maxBytes);
        }
        Path dir = Files.createTempDirectory("da-sandbox-fetch-");
        Path name = file.getFileName();
        Path target = dir.resolve(name == null ? "file" : name.toString());
        var downloaded = channel.fs().downloadFile(file.toString(), target.toString(), true, true, false, 0,
                Map.of()).join();
        if (downloaded.getCode() != StatusCode.SUCCESS.getCode() || !Files.isRegularFile(target)) {
            discard(target);
            throw new IOException("sandbox download failed: " + downloaded.getMessage());
        }
        return Optional.of(target);
    }

    /**
     * 删掉 {@link #fetch} 在沙箱态建的临时文件（本地态什么都不做）。
     *
     * @param fetched fetch 的返回值
     */
    public void discard(final Path fetched) {
        if (!isSandbox() || fetched == null) {
            return;
        }
        try {
            Files.deleteIfExists(fetched);
            Path dir = fetched.getParent();
            if (dir != null) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException ignored) {
            // 临时目录由系统回收
        }
    }

    /**
     * 写一个执行期临时文件（动态工具的入参文件）：沙箱态写进沙箱，脚本在沙箱里才读得到。
     *
     * @param file 绝对路径
     * @param content 文本内容
     * @throws IOException 写失败
     */
    public void writeTransient(final Path file, final String content) throws IOException {
        if (!isSandbox()) {
            Files.writeString(file, content, StandardCharsets.UTF_8);
            return;
        }
        Path parent = file.getParent();
        if (parent != null) {
            var made = channel.shell().executeCmd("mkdir -p -- " + shellQuote(parent.toString()), "/",
                    SHELL_TIMEOUT_SECONDS, Map.of(), Map.of());
            if (made.getCode() != StatusCode.SUCCESS.getCode() || made.getData() == null
                    || made.getData().getExitCode() != 0) {
                throw new IOException("sandbox mkdir failed: " + made.getMessage());
            }
        }
        var write = channel.fs().writeFile(file.toString(), content, FileMode.TEXT, false, false, false, true,
                null, "utf-8", Map.of()).join();
        if (write.getCode() != StatusCode.SUCCESS.getCode()) {
            throw new IOException("sandbox write failed: " + write.getMessage());
        }
    }

    /**
     * 删掉 {@link #writeTransient} 写的文件（尽力而为）。
     *
     * @param file 绝对路径
     */
    public void deleteTransient(final Path file) {
        if (!isSandbox()) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // 删不掉不影响本次结果
            }
            return;
        }
        channel.shell().executeCmd("rm -f -- " + shellQuote(file.toString()), "/", SHELL_TIMEOUT_SECONDS,
                Map.of(), Map.of());
    }

    /**
     * 单引号包起来给 shell 用。
     *
     * @param value 原文
     * @return 引好的参数
     */
    static String shellQuote(final String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * 沙箱里这个路径是什么：目录为 true，文件为 false，不存在为空。按父目录列一层来判断。
     *
     * @param path 绝对路径
     * @return 种类
     */
    private Optional<Boolean> kindInSandbox(final Path path) {
        Path parent = path.getParent();
        if (parent == null) {
            return Optional.of(Boolean.TRUE);
        }
        String target = normalized(path.toString());
        var dirs = channel.fs().listDirectories(parent.toString(), false, null, null, false, Map.of()).join();
        if (dirs.getCode() == StatusCode.SUCCESS.getCode() && dirs.getData() != null
                && find(dirs.getData().getListItems(), target).isPresent()) {
            return Optional.of(Boolean.TRUE);
        }
        var files = channel.fs().listFiles(parent.toString(), false, null, null, false, null, Map.of()).join();
        if (files.getCode() == StatusCode.SUCCESS.getCode() && files.getData() != null
                && find(files.getData().getListItems(), target).isPresent()) {
            return Optional.of(Boolean.FALSE);
        }
        return Optional.empty();
    }

    private static Optional<FileSystemItem> find(final List<FileSystemItem> items, final String target) {
        if (items == null) {
            return Optional.empty();
        }
        for (FileSystemItem item : items) {
            if (item.getPath() != null && normalized(item.getPath()).equals(target)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }

    // 列表里的大小是 int：负数只可能是超过 2GB 溢出了，按超大处理
    private static long listedSize(final FileSystemItem item) {
        return item.getSize() < 0 ? Long.MAX_VALUE : item.getSize();
    }

    private static String normalized(final String path) {
        String unified = path.replace('\\', '/');
        while (unified.length() > 1 && unified.endsWith("/")) {
            unified = unified.substring(0, unified.length() - 1);
        }
        return unified;
    }

    /**
     * 沙箱里的文件超过允许下载的上限。
     */
    public static final class FileTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        private final long limit;

        /**
         * 构造。
         *
         * @param file 文件路径
         * @param size 文件字节数
         * @param limit 上限字节数
         */
        public FileTooLargeException(final String file, final long size, final long limit) {
            super(file + " is " + size + " bytes, over the limit of " + limit + " bytes");
            this.limit = limit;
        }

        /**
         * 上限。
         *
         * @return 上限字节数
         */
        public long limit() {
            return limit;
        }
    }
}
