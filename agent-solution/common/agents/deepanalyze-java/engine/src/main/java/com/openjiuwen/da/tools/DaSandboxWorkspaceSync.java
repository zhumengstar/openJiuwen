/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.agents.toolguardrail.workspace.WorkspacePaths;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.SysOperation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 沙箱态的会话目录同步：工具动工作区之前，先在沙箱里建好会话目录，再把本地会话目录里新出现或变过的文件
 * 传进沙箱（同一路径）。本地会话目录里的文件都不是工具写的——工具在沙箱态只写沙箱——而是别处放进来的：
 * 前端后端存的对话附件、push_file 暂存的下载副本。传过去之后沙箱里那份就是工作副本，本地那份不再变就不重传，
 * 所以沙箱里改过、删过的文件不会被本地旧副本盖回去。
 *
 * <p>已传文件的「大小:修改时间」记在会话目录的推送保留区（{@value DaSessionWorkspace#PUSH_AREA}/
 * {@value #STATE_FILE}），引擎重启后不重传。保留区本身不同步。同一会话目录的同步在整个进程内串行
 * （不论经哪个通道实例），记录每次在锁内从文件读、改完写回，不同实例之间不会互相盖掉记录。</p>
 */
final class DaSandboxWorkspaceSync {
    /** 同步记录文件名（放在推送保留区里）。 */
    static final String STATE_FILE = "sandbox-sync.json";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaSandboxWorkspaceSync.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int MKDIR_TIMEOUT_SECONDS = 30;

    private static final Map<Path, Object> LOCKS = new ConcurrentHashMap<>();

    private final SysOperation channel;

    private final Set<Path> ensured = ConcurrentHashMap.newKeySet();

    DaSandboxWorkspaceSync(final SysOperation channel) {
        this.channel = channel;
    }

    /**
     * 建会话目录、传本地输入。同一会话串行，避免并行工具调用重复上传。
     *
     * @param sessionRoot 会话工作区根
     * @return 失败原因（成功为空）
     */
    Optional<String> prepare(final Path sessionRoot) {
        Path root = sessionRoot.toAbsolutePath().normalize();
        synchronized (LOCKS.computeIfAbsent(root, key -> new Object())) {
            if (!ensured.contains(root)) {
                Optional<String> failure = ensureDirectory(root);
                if (failure.isPresent()) {
                    return failure;
                }
                ensured.add(root);
            }
            Map<String, String> known = loadState(root);
            boolean isChanged = false;
            // 没有会话上下文时 root 是所有会话的父目录，不能整个传进沙箱
            List<Path> inputs = DaSessionWorkspace.currentSessionId().isPresent() ? localInputs(root) : List.of();
            for (Path file : inputs) {
                String relative = WorkspacePaths.relative(root, file);
                String stamp = stampOf(file);
                if (stamp.equals(known.get(relative))) {
                    continue;
                }
                var uploaded = channel.fs().uploadFile(file.toString(), file.toString(), true, true, false, 0,
                        Map.of()).join();
                if (uploaded.getCode() != StatusCode.SUCCESS.getCode()) {
                    return Optional.of("sandbox workspace sync failed for " + relative + ": "
                            + WorkspacePaths.sanitize(uploaded.getMessage(), root));
                }
                known.put(relative, stamp);
                isChanged = true;
            }
            if (isChanged) {
                saveState(root, known);
            }
            return Optional.empty();
        }
    }

    private Optional<String> ensureDirectory(final Path root) {
        var made = channel.shell().executeCmd("mkdir -p -- " + DaWorkspaceRouting.shellQuote(root.toString()),
                "/", MKDIR_TIMEOUT_SECONDS, Map.of(), Map.of());
        boolean isOk = made.getCode() == StatusCode.SUCCESS.getCode() && made.getData() != null
                && made.getData().getExitCode() == 0;
        if (isOk) {
            return Optional.empty();
        }
        String stderr = made.getData() == null ? null : made.getData().getStderr();
        String detail = stderr != null && !stderr.isBlank() ? stderr : String.valueOf(made.getMessage());
        return Optional.of("sandbox workspace is not available: " + WorkspacePaths.sanitize(detail, root));
    }

    // 本地会话目录里的普通文件（不含推送保留区；链接到会话目录外的不传）
    private static List<Path> localInputs(final Path root) {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return files;
        }
        Path reserved = root.resolve(DaSessionWorkspace.PUSH_AREA);
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                    return dir.equals(reserved) || !WorkspacePaths.isRealPathInside(root, dir)
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                    boolean isPlain = attrs.isRegularFile();
                    boolean isLinkedInside = !isPlain && WorkspacePaths.isRealPathInside(root, file)
                            && Files.isRegularFile(file);
                    if (isPlain || isLinkedInside) {
                        files.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(final Path file, final IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            LOGGER.warn("sandbox sync could not scan the local session directory: {}", ex.getMessage());
        }
        return files;
    }

    private static String stampOf(final Path file) {
        try {
            return Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis();
        } catch (IOException ex) {
            return "unreadable";
        }
    }

    private static Map<String, String> loadState(final Path root) {
        Path state = root.resolve(DaSessionWorkspace.PUSH_AREA).resolve(STATE_FILE);
        if (!Files.isRegularFile(state)) {
            return new TreeMap<>();
        }
        try {
            return new TreeMap<>(JSON.readValue(state.toFile(), new TypeReference<Map<String, String>>() {
            }));
        } catch (IOException ex) {
            LOGGER.warn("sandbox sync state unreadable, local inputs will be uploaded again: {}", ex.getMessage());
            return new TreeMap<>();
        }
    }

    private static void saveState(final Path root, final Map<String, String> known) {
        Path dir = root.resolve(DaSessionWorkspace.PUSH_AREA);
        try {
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, STATE_FILE, ".tmp");
            JSON.writeValue(temp.toFile(), known);
            Files.move(temp, dir.resolve(STATE_FILE), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            LOGGER.warn("sandbox sync state not saved, local inputs may be uploaded again: {}", ex.getMessage());
        }
    }
}
