/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 结构化日志 marker 探针：轮询 SUT 日志文件，检查 FEAT-049 契约 marker
 * （{@code [EDP-SANDBOX-FALLBACK*} / [EDP-SANDBOX-REDEPLOY] / [EDP-SANDBOX-HOOK]}）是否出现。
 *
 * @since 0.1.2
 */
public final class LogTailProbe {
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final Path logFile;

    public LogTailProbe(Path logFile) {
        this.logFile = logFile;
    }

    /**
     * 等待日志中出现任一 marker（含历史与新增），超时返回 false。
     *
     * @param markers 待匹配的日志 marker
     * @param timeout 最大等待时长
     * @return 超时前出现任一 marker 返回 true，否则 false
     */
    public boolean waitForAny(List<String> markers, Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (containsAny(markers)) {
                return true;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        return containsAny(markers);
    }

    /**
     * 使用默认超时等待日志中出现任一 marker。
     *
     * @param markers 待匹配的日志 marker
     * @return 超时前出现任一 marker 返回 true，否则 false
     */
    public boolean waitForAny(List<String> markers) {
        return waitForAny(markers, DEFAULT_TIMEOUT);
    }

    /**
     * 立即检查日志中是否含任一 marker。
     *
     * @param markers 待匹配的日志 marker
     * @return 含任一 marker 返回 true，否则 false
     */
    public boolean containsAny(List<String> markers) {
        if (!Files.exists(logFile)) {
            return false;
        }
        try {
            String content = Files.readString(logFile, StandardCharsets.UTF_8);
            for (String marker : markers) {
                if (content.contains(marker)) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 计数某个 marker 在日志中出现的次数。
     *
     * @param marker 待统计的日志 marker
     * @return marker 出现次数
     */
    public long count(String marker) {
        if (!Files.exists(logFile)) {
            return 0;
        }
        try {
            String content = Files.readString(logFile, StandardCharsets.UTF_8);
            return countOccurrences(content, marker);
        } catch (IOException e) {
            return 0;
        }
    }

    private static long countOccurrences(String haystack, String needle) {
        long count = 0L;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}