/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools.file;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * glob pattern matching engine using java.nio PathMatcher.
 *
 * <p>收集与排序分离：{@link #collect(int)} 全量遍历（保留上限仅作内存护栏，
 * 超限部分继续计数），排序由调用方决定——截断必须发生在结果身份确立
 * （排序）之后，且以显式标记暴露给调用方。</p>
 *
 * @since 0.1.3
 */
final class PathMatcherGlob {
    private final transient Path root;
    private final transient PathMatcher matcher;

    PathMatcherGlob(final Path rootDir, final String pattern) {
        this.root = rootDir;
        this.matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
    }

    /**
     * 收集结果：保留集与真实总数（保留上限被触发时两者不等，截断标记由此判定）。
     *
     * @param keepCeiling 保留上限（内存护栏，非结果语义）
     * @return 收集结果（kept ≤ keepCeiling，total 为真实命中总数）
     * @throws IOException 文件系统遍历失败
     */
    GlobCollect collect(final int keepCeiling) throws IOException {
        List<Path> matches = new ArrayList<>();
        AtomicLong counter = new AtomicLong();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                Path relative = root.relativize(file);
                if (matcher.matches(relative)) {
                    counter.incrementAndGet();
                    if (matches.size() < keepCeiling) {
                        matches.add(file);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return new GlobCollect(List.copyOf(matches), counter.get());
    }

    /**
     * 按修改时间降序排序（最新在前）。
     *
     * @param paths 待排序路径列表（就地排序）
     */
    static void sortByModifiedTimeDesc(final List<Path> paths) {
        paths.sort(Comparator.comparing(PathMatcherGlob::lastModifiedSafe).reversed());
    }

    /**
     * 相对化路径（相对收集根）。
     *
     * @param path 绝对路径
     * @return 相对路径文本
     */
    String relativize(final Path path) {
        return root.relativize(path).toString();
    }

    /**
     * 安全获取修改时间（失败返回 epoch）。
     *
     * @param path 文件路径
     * @return 修改时间（IO 失败返回 epoch 0）
     */
    private static FileTime lastModifiedSafe(final Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException ex) {
            return FileTime.fromMillis(0);
        }
    }

    /**
     * 收集结果载体。
     *
     * @param kept 保留集（≤ keepCeiling）
     * @param total 遍历期间的真实命中总数
     */
    record GlobCollect(List<Path> kept, long total) {
    }
}
