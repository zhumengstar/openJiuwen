/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.da.tools.DaPushTools;
import com.openjiuwen.da.tools.DaSessionWorkspace;
import com.openjiuwen.da.tools.env.PushContentRequest;
import com.openjiuwen.da.tools.env.PushFileRequest;
import com.openjiuwen.da.tools.env.PushResult;
import com.openjiuwen.da.tools.env.PushedHistory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * 会话输出通道契约测试——TS 原版三态结果形态、去重身份、落账与重建
 * （桩会话上下文注入工具调用窗口，临时目录承载工作区）。
 */
class DaPushChannelTest {
    private static final String URL_TEMPLATE = "/api/sessions/{sessionId}/output/{fileName}";

    @TempDir
    Path baseRoot;

    /**
     * 并发臂的每迭代共享上下文：通道与会话身份供工作线程绑定，结果与意外失败分列收集。
     *
     * @param channel 本迭代通道（每迭代独立，隔断历史）
     * @param sessionId 会话 id（每迭代独立）
     * @param startTogether 双发屏障
     * @param results 推送结果收集
     * @param workerFailures 工作线程失败收集
     */
    private record ConcurrentPushContext(DaSessionOutputChannel channel, String sessionId,
            CyclicBarrier startTogether, List<PushResult> results, List<Throwable> workerFailures) {
    }

    @BeforeEach
    void bindSession() {
        DaToolContextHolder.set(new DaToolContext("s1", "default-user", List.of()));
    }

    @AfterEach
    void unbindSession() {
        DaToolContextHolder.clear();
    }

    private DaSessionOutputChannel channel() {
        return new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 1000L);
    }

    private static Logger channelLogger() {
        if (LoggerFactory.getLogger(DaSessionOutputChannel.class) instanceof Logger logback) {
            return logback;
        }
        throw new AssertionError("logback classic logger expected for DaSessionOutputChannel");
    }

    @Test
    void pushContentDataModePushesAndAppendsHistory() {
        DaSessionOutputChannel channel = channel();

        PushResult result = channel.pushContent(new PushContentRequest("markdown", "卡片",
                "content body", null, "markdown", false));

        assertThat(result.isPushed()).isTrue();
        assertThat(result.fields().keySet()).as("字段集与插入序＝TS 原版")
                .containsExactly("pushed", "type", "title", "data", "dataLength", "format",
                        "timestamp", "pushedHistory");
        assertThat(result.fields().get("data")).isEqualTo("content body");
        assertThat(result.fields().get("dataLength")).isEqualTo("content body".length());
        assertThat(result.fields()).doesNotContainKey("qualityWarning");
        Object history = result.fields().get("pushedHistory");
        if (history instanceof Map<?, ?> pushed) {
            assertThat(pushed.get("totalPushed")).isEqualTo(1);
        } else {
            throw new AssertionError("pushedHistory expected Map but was " + history);
        }
    }

    @Test
    void pushContentQualityWarningFiresForShallowTitle() {
        PushResult result = channel().pushContent(
                new PushContentRequest("text", "分析报告", "short", null, null, false));

        assertThat(result.isPushed()).isTrue();
        assertThat(String.valueOf(result.fields().get("qualityWarning")))
                .contains("深度不匹配");
    }

    @Test
    void pushContentDedupSkipsSameDataAndForceBypasses() {
        DaSessionOutputChannel channel = channel();
        channel.pushContent(new PushContentRequest("text", "t1", "same content", null, null, false));

        PushResult duplicate = channel.pushContent(
                new PushContentRequest("text", "t2", "same content", null, null, false));

        assertThat(duplicate.isSkipped()).isTrue();
        assertThat(duplicate.isPushed()).isFalse();
        assertThat(String.valueOf(duplicate.fields().get("reason")))
                .contains("Duplicate push_content").contains("force=true");
        assertThat(String.valueOf(duplicate.fields().get("contentHash"))).hasSize(64);
        assertThat(duplicate.fields().get("previousPush"))
                .as("previousPush 携带既有条目").isInstanceOf(Map.class);

        PushResult forced = channel.pushContent(
                new PushContentRequest("text", "t2", "same content", null, null, true));
        assertThat(forced.isPushed()).isTrue();
    }

    /**
     * 跨任务去重：两次装配产生两个 channel/store 实例，同会话根先后两次推送
     * 字节级相同的 push_content，第二次应跳过。跨实例去重依赖 history.jsonl
     * 回载（{@code DaPushHistoryStore.reload}），本测试锁定持久化去重行为。
     */
    @Test
    void pushContentDedupAcrossChannelInstancesSameSessionRoot() {
        PushResult first = channel().pushContent(
                new PushContentRequest("text", "task-1", "byte-identical body", null, null, false));
        assertThat(first.isPushed()).isTrue();

        // 模拟下一任务的装配：全新 channel＋store 实例，同一会话上下文（同根）
        PushResult second = channel().pushContent(
                new PushContentRequest("text", "task-2", "byte-identical body", null, null, false));

        assertThat(second.isSkipped())
                .as("跨实例去重应通过 history.jsonl 回载命中").isTrue();
    }

    /**
     * 并发去重：同一 channel、同会话根、两个并行工具调用窗口同时推送字节级
     * 相同内容。dedupCheck 与 append 两步不原子，若缺少并发判重保护，两次推送
     * 可能同时落库；本测试要求恰一次成功、一次跳过。
     *
     * @throws Exception 等待中断
     */
    @Test
    void pushContentDedupUnderConcurrentIdenticalPushes() throws Exception {
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            for (int attempt = 1; attempt <= 50; attempt++) {
                // 每次迭代使用新会话，避免历史记录让后续迭代直接跳过，确保覆盖并发判重路径；
                // 三臂共用 harness（Holder 线程窗口绑定／屏障失败与意外异常入列／等待环单源）
                ConcurrentPushContext context = new ConcurrentPushContext(channel(), "s1-" + attempt,
                        new CyclicBarrier(2), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
                pool.submit(() -> pushContentInContext(context));
                pool.submit(() -> pushContentInContext(context));
                awaitBothResults(context, attempt, "并发推送");
                List<PushResult> results = context.results();
                long pushed = results.stream().filter(PushResult::isPushed).count();
                long skipped = results.stream().filter(PushResult::isSkipped).count();
                // 恰一推成＋恰一跳过：双推成＝TOCTOU 复现；双 error/双跳过＝测试没打到判重面
                if (pushed != 1 || skipped != 1) {
                    fail("并发推送第 %d 次：期望恰一 pushed 恰一 skipped，实际 pushed=%d skipped=%d：%s",
                            attempt, pushed, skipped, results);
                }
            }
        } finally {
            // shutdownNow 中断仍挡在屏障等待的工作线程（屏障等待可中断，即刻退出）；awaitTermination
            // 兜底防其存续到 @TempDir 清理之后
            pool.shutdownNow();
            pool.awaitTermination(5L, TimeUnit.SECONDS);
        }
    }

    @Test
    void pushContentFilePathModeReadsSessionFileAndRejectsBinary() throws Exception {
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("report.md"), "long report body", StandardCharsets.UTF_8);

        PushResult result = channel.pushContent(
                new PushContentRequest("markdown", "报告", null, "report.md", null, false));

        assertThat(result.isPushed()).isTrue();
        assertThat(result.fields().get("data")).isEqualTo("long report body");
        assertThat(String.valueOf(result.fields().get("filePath"))).contains("report.md");

        Files.write(sessionRoot.resolve("chart.png"), new byte[] {1, 2, 3});
        PushResult binary = channel.pushContent(
                new PushContentRequest("image", "图", null, "chart.png", null, false));
        assertThat(binary.error()).hasValueSatisfying(message -> assertThat(message).contains("Use push_file instead"));

        Files.writeString(sessionRoot.resolve("empty.md"), "", StandardCharsets.UTF_8);
        PushResult empty = channel.pushContent(
                new PushContentRequest("markdown", "空", null, "empty.md", null, false));
        assertThat(empty.fields().get("pushed")).isEqualTo(false);
        assertThat(empty.error()).hasValueSatisfying(message -> assertThat(message).contains("is empty"));
    }

    @Test
    void pushContentFilePathModeMissingFileReportsNotFound() throws Exception {
        Files.createDirectories(DaSessionWorkspace.effectiveRoot(baseRoot));

        PushResult missing = channel().pushContent(
                new PushContentRequest("markdown", "缺失", null, "missing.md", null, false));

        assertThat(missing.error()).hasValue("Failed to read file: missing.md — file not found");
    }

    @Test
    void pushContentFilePathModeRespectsSizeLimit() throws Exception {
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("big.md"), "a".repeat(2_000), StandardCharsets.UTF_8);

        PushResult result = channel().pushContent(
                new PushContentRequest("markdown", "超限", null, "big.md", null, false));

        assertThat(result.error()).hasValue(
                "Failed to read file: big.md — file exceeds push size limit (max 1000 bytes)");
    }

    /**
     * 文件路径模式的有界读界桩：超过读取上限（MAX_FILE_CONTENT_CHARS）的文件按上限截断读取，
     * dataLength 为实际读取长度，且 qualityWarning 披露截断（不静默丢尾）；恰好等于上限的
     * 完整文件不算截断。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushContentFilePathModeTruncatesAtCapWithWarning() throws Exception {
        DaSessionOutputChannel channel = new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 64_000_000L);
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("huge.txt"),
                "x".repeat(DaSessionOutputChannel.MAX_FILE_CONTENT_CHARS) + "TRUNCATED-TAIL",
                StandardCharsets.UTF_8);

        PushResult result = channel.pushContent(
                new PushContentRequest("text", "超限文件", null, "huge.txt", null, false));

        assertThat(result.isPushed()).isTrue();
        assertThat(result.fields().get("data"))
                .asString().hasSize(DaSessionOutputChannel.MAX_FILE_CONTENT_CHARS);
        assertThat(result.fields().get("dataLength")).isEqualTo(DaSessionOutputChannel.MAX_FILE_CONTENT_CHARS);
        assertThat(String.valueOf(result.fields().get("qualityWarning")))
                .contains("截断").contains(String.valueOf(DaSessionOutputChannel.MAX_FILE_CONTENT_CHARS));

        Files.writeString(sessionRoot.resolve("exact.txt"),
                "y".repeat(DaSessionOutputChannel.MAX_FILE_CONTENT_CHARS), StandardCharsets.UTF_8);
        PushResult exact = channel.pushContent(
                new PushContentRequest("text", "恰好上限", null, "exact.txt", null, false));
        assertThat(exact.isPushed()).isTrue();
        assertThat(String.valueOf(exact.fields().get("qualityWarning"))).doesNotContain("截断");
    }

    /**
     * 非法 UTF-8 文件的读取口径（与 Files.readString 一致）：REPORT 解码抛
     * MalformedInputException → 工具错误，不静默替换内容（容错替换会改写用户数据且无披露）。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushContentFilePathModeRejectsMalformedUtf8LikeReadString() throws Exception {
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        // 0xC3 0x28 是非法 UTF-8 序列（C3 后必须接延续字节）
        Files.write(sessionRoot.resolve("bad.bin"), new byte[] {'a', (byte) 0xC3, 0x28, 'b'});

        PushResult result = channel.pushContent(
                new PushContentRequest("text", "非法编码", null, "bad.bin", null, false));

        assertThat(result.error()).hasValueSatisfying(message -> assertThat(message)
                .contains("Failed to read file").contains("MalformedInputException"));
    }

    /**
     * data 模式的展示截断同样经 qualityWarning 披露（与文件模式「截断一律披露」同口径）：超过
     * MAX_DATA_CHARS 的 data 截断展示、dataLength 保留原始长度；恰等于上限不披露。
     */
    @Test
    void pushContentDataModeTruncationIsDisclosed() {
        DaSessionOutputChannel channel = channel();
        String oversized = "d".repeat(DaSessionOutputChannel.MAX_DATA_CHARS + 5);

        PushResult result = channel.pushContent(
                new PushContentRequest("text", "超长数据", oversized, null, null, false));

        assertThat(result.isPushed()).isTrue();
        assertThat(result.fields().get("data")).asString().hasSize(DaSessionOutputChannel.MAX_DATA_CHARS);
        assertThat(result.fields().get("dataLength")).isEqualTo(DaSessionOutputChannel.MAX_DATA_CHARS + 5);
        assertThat(String.valueOf(result.fields().get("qualityWarning")))
                .contains("展示上限").contains("截断").contains("原始长度");

        PushResult exact = channel.pushContent(new PushContentRequest("text", "恰好上限",
                "e".repeat(DaSessionOutputChannel.MAX_DATA_CHARS), null, null, false));
        assertThat(exact.isPushed()).isTrue();
        assertThat(String.valueOf(exact.fields().get("qualityWarning"))).doesNotContain("截断");
    }

    /**
     * push_file 错误面不外露服务器绝对路径：暂存失败（output 被占为普通文件）→ 用户文案只含相对
     * 路径＋异常类名，服务端 WARN 留完整诊断（自身 message＋原因链）；链路其余位置的意外失败
     * → "Failed to push file" 兜底文案同样只带类名。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushFileErrorFaceNeverLeaksAbsolutePaths() throws Exception {
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.write(sessionRoot.resolve("note.txt"), new byte[] {1, 2, 3});
        Files.write(sessionRoot.resolve("output"), new byte[] {0});
        String absoluteRoot = baseRoot.toAbsolutePath().toString();
        Logger logger = channelLogger();
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        warnings.start();
        logger.addAppender(warnings);
        try {
            PushResult staging = channel().pushFile(new PushFileRequest("note.txt", "暂存失败", null, false));
            assertThat(staging.error()).hasValueSatisfying(message -> assertThat(message)
                    .contains("Failed to stage file into session output: note.txt")
                    .contains("FileAlreadyExistsException").doesNotContain(absoluteRoot));
            assertThat(warnings.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("stage file failed")
                        .contains("cause=java.nio.file.FileAlreadyExistsException");
            });
        } finally {
            logger.detachAppender(warnings);
            warnings.stop();
        }

        Files.delete(sessionRoot.resolve("output"));
        DaPushHistoryStore failingStore = mock(DaPushHistoryStore.class);
        when(failingStore.entries(any())).thenThrow(new IllegalStateException("leak " + absoluteRoot));
        PushResult unexpected = new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 1000L, failingStore)
                .pushFile(new PushFileRequest("note.txt", "链路失败", null, false));
        assertThat(unexpected.error()).hasValueSatisfying(message -> assertThat(message)
                .contains("Failed to push file: note.txt").contains("IllegalStateException")
                .doesNotContain(absoluteRoot));
    }

    /**
     * 源文件在暂存前被并发删除：不可恢复，stageFile 直出 NoSuchFileException（不在重试环里空转，
     * 也不把诊断误标为命名竞争耗尽）。桩 store 在判重快速路径（早于暂存）里删除源文件，确定性
     * 复现该交错。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushFileSourceVanishingBeforeStagingFailsFastWithPreciseCause() throws Exception {
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Path source = sessionRoot.resolve("vanish.txt");
        Files.write(source, new byte[] {4, 5, 6});
        DaPushHistoryStore deletingStore = mock(DaPushHistoryStore.class);
        when(deletingStore.entries(any())).thenAnswer(invocation -> {
            Files.delete(source);
            return List.of();
        });
        Logger logger = channelLogger();
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        warnings.start();
        logger.addAppender(warnings);
        try {
            PushResult result = new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 1000L, deletingStore)
                    .pushFile(new PushFileRequest("vanish.txt", "源被删", null, false));
            assertThat(result.error()).hasValueSatisfying(message -> assertThat(message)
                    .contains("Failed to stage file into session output: vanish.txt")
                    .contains("NoSuchFileException"));
            assertThat(warnings.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("cause=java.nio.file.NoSuchFileException")
                    .doesNotContain("contention exhausted"));
        } finally {
            logger.detachAppender(warnings);
            warnings.stop();
        }
    }

    @Test
    void pushFileStagesIntoOutputWithTemplateUrlAndDedups() throws Exception {
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.write(sessionRoot.resolve("report.pdf"), new byte[] {1, 2, 3, 4});

        PushResult result = channel.pushFile(
                new PushFileRequest("report.pdf", "附件", null, false));

        assertThat(result.isPushed()).isTrue();
        assertThat(result.fields().get("type")).isEqualTo("file");
        String fileName = String.valueOf(result.fields().get("fileName"));
        assertThat(fileName).as("下载文件名保持原名").isEqualTo("report.pdf");
        assertThat(Files.exists(sessionRoot.resolve("output").resolve(fileName))).isTrue();
        assertThat(String.valueOf(result.fields().get("mimeType"))).isEqualTo("application/pdf");
        assertThat(String.valueOf(result.fields().get("downloadUrl")))
                .isEqualTo("/api/sessions/s1/output/"
                        + DaSessionOutputChannel.encodeUriComponent(fileName));

        PushResult duplicate = channel.pushFile(
                new PushFileRequest("report.pdf", "附件", null, false));
        assertThat(duplicate.isSkipped()).isTrue();

        PushResult forced = channel.pushFile(
                new PushFileRequest("report.pdf", "附件", null, true));
        assertThat(forced.isPushed()).isTrue();
    }

    /**
     * 判重命中只返回 skipped，不删任何本次复制的副本（串行快速路径与权威临界区两臂）：曾按「评审
     * 发现 5」在判重命中后清理本次副本（孤儿清理），其删除发生在判重临界区外、凭本次调用的局部记忆
     * 判定、不复验账本引用——并发 force 复用者可能正持有该文件已交付的下载链接，删除会把已交付链接
     * 拆成死链（K7，评审裁决回退发现 5，理由记入 MR 描述）。本测锁「skipped 后文件仍在」：重引入
     * 无条件删除或异名守卫删除（旧 stagedHere 谓词）在本测的异名场景即红。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushFileDuplicateSkipsWithoutDeletingStaging() throws Exception {
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.write(sessionRoot.resolve("note.txt"), new byte[] {9, 8, 7});

        PushResult first = channel.pushFile(
                new PushFileRequest("note.txt", "两臂", null, false));
        assertThat(first.isPushed()).isTrue();
        Path staged = sessionRoot.resolve("output").resolve("note.txt");
        assertThat(Files.exists(staged)).as("首推暂存在场").isTrue();

        // 臂①：串行重复在入口快速路径短路——预存在的暂存文件保留
        PushResult fastPathDuplicate = channel.pushFile(
                new PushFileRequest("note.txt", "两臂", null, false));
        assertThat(fastPathDuplicate.isSkipped()).isTrue();
        assertThat(Files.exists(staged)).as("快速路径短路的重复不删预存在暂存").isTrue();

        // 臂②：桩 store（快速路径 entries 恒空→过；权威临界区命中异名条目→skipped）
        DaPushHistoryStore stubStore = mock(DaPushHistoryStore.class);
        when(stubStore.entries(any())).thenReturn(List.of());
        DaPushHistoryStore.Entry existing = new DaPushHistoryStore.Entry(
                "hash-arm2", "push_file", "原推", "ts", "note_v1.txt", 3L, "text/plain");
        when(stubStore.appendUnlessDuplicate(any(), any())).thenReturn(Optional.of(existing));
        DaSessionOutputChannel authoritativeChannel = new DaSessionOutputChannel(
                baseRoot, URL_TEMPLATE, 1000L, stubStore);

        Files.write(sessionRoot.resolve("note_v2.txt"), new byte[] {9, 8, 7});
        PushResult authoritativeDuplicate = authoritativeChannel.pushFile(
                new PushFileRequest("note_v2.txt", "两臂", null, false));
        assertThat(authoritativeDuplicate.isSkipped())
                .as("权威面经桩 store 命中判重").isTrue();
        // 回退「评审发现 5」：判重命中不删本次副本（重引入删除谓词即红——这是 K7 的删除决策点）
        assertThat(Files.exists(sessionRoot.resolve("output").resolve("note_v2.txt")))
                .as("权威面命中后本次复制副本保留（不再清理）").isTrue();
        assertThat(Files.exists(staged)).as("臂①的预存在暂存不受臂②影响").isTrue();
    }

    /**
     * 判重命中不删本次副本的无条件形态：曾按胜者条目与暂存名是否同名的守卫区别保留/删除——
     * 同名保留分支只是交错特例，异名删除分支正是 K7 的删除路径（force 复用者的文件与胜者异名）。
     * 无条件删除回归即红；守卫形态（异名才删）由 {@link #pushFileDuplicateSkipsWithoutDeletingStaging}
     * 与 K7 回归锁锁定。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushFileDuplicateNeverDeletesStagingRegardlessOfWinnerName() throws Exception {
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.write(sessionRoot.resolve("note_v3.txt"), new byte[] {9, 8, 7});
        DaPushHistoryStore sameNameStore = mock(DaPushHistoryStore.class);
        when(sameNameStore.entries(any())).thenReturn(List.of());
        when(sameNameStore.appendUnlessDuplicate(any(), any())).thenReturn(Optional.of(
                new DaPushHistoryStore.Entry("hash-arm3", "push_file", "胜者", "ts", "note_v3.txt", 3L,
                        "text/plain")));
        DaSessionOutputChannel racedChannel = new DaSessionOutputChannel(
                baseRoot, URL_TEMPLATE, 1000L, sameNameStore);

        PushResult racedLoser = racedChannel.pushFile(new PushFileRequest("note_v3.txt", "交错", null, false));

        assertThat(racedLoser.isSkipped()).as("权威面命中判重").isTrue();
        assertThat(Files.exists(sessionRoot.resolve("output").resolve("note_v3.txt")))
                .as("判重命中后本次暂存保留（同名胜者条目形态）").isTrue();
    }

    /**
     * K7 回归锁（确定性桩交错，无需真实线程）：败者 W 暂存发布 b.txt 后、权威判重前，并发方先用
     * 同内容异名落账（T 条目），再由 force 复用者认领 b.txt 并落账交付（L 条目）——W 的判重命中
     * 返回 skipped 时，b.txt 必须仍在场：它已是 L 已交付下载链接的兑现物。曾经的「孤儿清理」会
     * 凭 W 的调用局部记忆把它删掉（已交付链接变 404）；重引入「删除暂存」谓词在本测的异名场景即红
     * （同名形态由 pushFileDuplicateNeverDeletesStagingRegardlessOfWinnerName 锁定）。
     * 交错用桩 store 在权威临界区回调内同步注入，确定性复现生产交错。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushFileDedupLoserKeepsFileClaimedByConcurrentForceReuse() throws Exception {
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        // 败者 W、胜者 T、force 复用者 L 三方共用同内容；b.txt 将被 W 暂存发布为 output/b.txt
        Files.write(sessionRoot.resolve("b.txt"), new byte[] {5, 5});

        // T：并发方以同内容异名先落账（模拟在 W 暂存与判重之间插入的第三方）
        DaPushHistoryStore.Entry tEntry = new DaPushHistoryStore.Entry(
                "hash-k7", "push_file", "T 方", "ts", "a.txt", 2L, "text/plain");

        // 桩 store：W 入口快速路径失明（entries 恒空）；权威临界区命中时返回 T 条目（首匹配）
        DaPushHistoryStore victimStore = mock(DaPushHistoryStore.class);
        when(victimStore.entries(any())).thenReturn(List.of());
        when(victimStore.appendUnlessDuplicate(any(), any())).thenReturn(Optional.of(tEntry));
        DaSessionOutputChannel victimChannel = new DaSessionOutputChannel(
                baseRoot, URL_TEMPLATE, 1000L, victimStore);

        // W 的推送：暂存发布 output/b.txt，随后权威判重命中 T 条目 → skipped
        PushResult loser = victimChannel.pushFile(new PushFileRequest("b.txt", "W 方", null, false));
        assertThat(loser.isSkipped()).as("W 权威判重命中 T 条目").isTrue();
        // 承重断言（时点＝W 判重返回的瞬间）：b.txt 已被发布，删除谓词若重引入（曾在场的孤儿清理），
        // 会在此处把它删掉——这正是 K7 的删除决策点，串行等价态下删除同样可见
        assertThat(Files.exists(sessionRoot.resolve("output").resolve("b.txt")))
                .as("W 返回 skipped 的瞬间 b.txt 仍在场（K7 删除决策点）").isTrue();

        // L：force 复用者认领 b.txt——b.txt 已在场且同内容 → 免拷复用、无条件落账、交付下载链接
        // （b.txt 与胜者条目异名，K7 的删除谓词曾在 W 侧放行删除；真实交错里 L 与 W 并发，此处
        // 串行等价态——W 判重返回后 b.txt 仍在场才能支撑 L 的认领）
        DaPushHistoryStore claimStore = mock(DaPushHistoryStore.class);
        when(claimStore.entries(any())).thenReturn(List.of());
        doNothing().when(claimStore).append(any(), any());
        DaSessionOutputChannel claimChannel = new DaSessionOutputChannel(
                baseRoot, URL_TEMPLATE, 1000L, claimStore);
        PushResult forceClaim = claimChannel.pushFile(new PushFileRequest("b.txt", "L 方", null, true));
        assertThat(forceClaim.isPushed()).as("L force 复用并交付").isTrue();
        assertThat(String.valueOf(forceClaim.fields().get("fileName"))).isEqualTo("b.txt");

        // K7 断言：W 已返回 skipped，L 已交付 fileName=b.txt——该文件必须在场
        assertThat(Files.exists(sessionRoot.resolve("output").resolve("b.txt")))
                .as("L 已交付的 b.txt 不被 W 的判重落败删除（K7 回归锁）").isTrue();
    }

    /**
     * 并发同内容 push_file 的暂存竞态收敛臂（stageFile 的独有暂存＋硬链接发布）：屏障同起步
     * 的两个线程只有一个发布成功，另一个或在取名时已见同内容文件、或发布撞
     * FileAlreadyExistsException——都应视同预存在，由权威判重收口为恰一
     * pushed＋恰一 skipped，而不是把并发交错暴露为用户可见 error；暂存文件不得静默残留。
     *
     * @throws Exception 等待中断
     */
    @Test
    void pushFileConcurrentSameContentConvergesToPushedPlusSkipped() throws Exception {
        Logger logger = channelLogger();
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        warnings.start();
        logger.addAppender(warnings);
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            byte[] payload = new byte[262_144];
            for (int attempt = 1; attempt <= 50; attempt++) {
                // channel() 助手限额 1000B——竞态臂用 256KB 源加宽 copy 竞态窗，需大限额通道；
                // 三臂共用 harness（主线程短暂绑定定位工作区，随后交由工作线程各自绑定）
                ConcurrentPushContext context = new ConcurrentPushContext(
                        new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 4_000_000L), "race-" + attempt,
                        new CyclicBarrier(2), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
                DaToolContextHolder.set(new DaToolContext(context.sessionId(), "default-user", List.of()));
                Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
                DaToolContextHolder.clear();
                Files.createDirectories(sessionRoot);
                Files.write(sessionRoot.resolve("big.bin"), payload);
                pool.submit(() -> pushFileInContext(context, "big.bin", "竞态"));
                pool.submit(() -> pushFileInContext(context, "big.bin", "竞态"));
                awaitBothResults(context, attempt, "暂存竞态");
                List<PushResult> results = context.results();
                assertStagingConverged(results, sessionRoot, attempt);
                assertNoSilentStagingLeftovers(sessionRoot.resolve("output"), warnings.list, attempt);
            }
        } finally {
            logger.detachAppender(warnings);
            warnings.stop();
            pool.shutdownNow();
            pool.awaitTermination(5L, TimeUnit.SECONDS);
        }
    }

    /**
     * 并发异内容同名收敛臂（no-clobber 发布与名↔内容绑定的判别锁）：不同子目录的同名文件（内容
     * 不同）屏障同起步并发推送——两者都应成功：恰好两个下载文件在场（静默覆盖＝只剩一个，本臂
     * 红），且每个推送返回的文件名都指向它自己的内容（复用并发方刚发布的异内容同名文件＝错配，
     * 本臂红）。两个 worker 用不同标题，断言按标题认领各自的源内容。统计判别器：50 迭代覆盖发布
     * 交错窗口。
     *
     * @throws Exception 等待中断
     */
    @Test
    void pushFileConcurrentDifferentContentBothDelivered() throws Exception {
        Logger logger = channelLogger();
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        warnings.start();
        logger.addAppender(warnings);
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            byte[] first = new byte[262_144];
            byte[] second = new byte[262_144];
            second[0] = 1;
            Map<String, byte[]> contentByTitle = Map.of("异内容甲", first, "异内容乙", second);
            for (int attempt = 1; attempt <= 50; attempt++) {
                ConcurrentPushContext context = new ConcurrentPushContext(
                        new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 4_000_000L), "diff-" + attempt,
                        new CyclicBarrier(2), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
                Path sessionRoot = prepareDifferentContentSources(context.sessionId(), first, second);
                pool.submit(() -> pushFileInContext(context, "data/dual.bin", "异内容甲"));
                pool.submit(() -> pushFileInContext(context, "tmp/dual.bin", "异内容乙"));
                awaitBothResults(context, attempt, "异内容并发");
                assertDifferentContentDelivered(context.results(), sessionRoot, contentByTitle, attempt);
                assertNoSilentStagingLeftovers(sessionRoot.resolve("output"), warnings.list, attempt);
            }
        } finally {
            logger.detachAppender(warnings);
            warnings.stop();
            pool.shutdownNow();
            pool.awaitTermination(5L, TimeUnit.SECONDS);
        }
    }

    /**
     * 为异内容并发臂准备本迭代的两个同名源文件（不同子目录、内容不同），返回会话工作区根。
     *
     * @param sessionId 会话 id
     * @param first 第一源内容
     * @param second 第二源内容
     * @return 会话工作区根
     * @throws Exception 文件 IO
     */
    private Path prepareDifferentContentSources(final String sessionId, final byte[] first,
            final byte[] second) throws Exception {
        DaToolContextHolder.set(new DaToolContext(sessionId, "default-user", List.of()));
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        DaToolContextHolder.clear();
        Files.createDirectories(sessionRoot.resolve("data"));
        Files.createDirectories(sessionRoot.resolve("tmp"));
        Files.write(sessionRoot.resolve("data/dual.bin"), first);
        Files.write(sessionRoot.resolve("tmp/dual.bin"), second);
        return sessionRoot;
    }

    /**
     * 工作线程体：绑定会话上下文，屏障同起步后推送一个源文件；屏障失败族与意外异常族都入列
     * 显式失败（不被 submit 的 Future 吞掉）。
     *
     * @param context 本迭代共享上下文
     * @param filePath 推送的源文件路径
     * @param title 推送标题（竞态臂两 worker 同标题；异内容臂各用一个，供断言按标题认领源内容）
     */
    private static void pushFileInContext(final ConcurrentPushContext context, final String filePath,
            final String title) {
        DaToolContextHolder.set(new DaToolContext(context.sessionId(), "default-user", List.of()));
        try {
            context.startTogether().await(2L, TimeUnit.SECONDS);
            context.results().add(context.channel()
                    .pushFile(new PushFileRequest(filePath, title, null, false)));
        } catch (InterruptedException | BrokenBarrierException | TimeoutException barrierFailure) {
            context.workerFailures().add(barrierFailure);
        } catch (RuntimeException | Error unexpected) {
            context.workerFailures().add(unexpected);
        } finally {
            DaToolContextHolder.clear();
        }
    }

    /**
     * 工作线程体（push_content 形态）：绑定会话上下文，屏障同起步后推送固定同内容卡片；
     * 屏障失败族与意外异常族都入列显式失败（不被 submit 的 Future 吞掉）。
     *
     * @param context 本迭代共享上下文
     */
    private static void pushContentInContext(final ConcurrentPushContext context) {
        DaToolContextHolder.set(new DaToolContext(context.sessionId(), "default-user", List.of()));
        try {
            context.startTogether().await(2L, TimeUnit.SECONDS);
            context.results().add(context.channel().pushContent(
                    new PushContentRequest("text", "parallel", "concurrent identical body",
                            null, null, false)));
        } catch (InterruptedException | BrokenBarrierException | TimeoutException barrierFailure) {
            context.workerFailures().add(barrierFailure);
        } catch (RuntimeException | Error unexpected) {
            context.workerFailures().add(unexpected);
        } finally {
            DaToolContextHolder.clear();
        }
    }

    /**
     * 等两发结果就位（5000ms 上界防悬挂），工作线程意外失败显式报因（不 5s 空等后无因红）。
     *
     * @param context 本迭代共享上下文
     * @param attempt 迭代号（诊断用）
     * @param label 臂名（诊断用）
     * @throws InterruptedException 等待中断
     */
    private static void awaitBothResults(final ConcurrentPushContext context, final int attempt,
            final String label) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (context.results().size() < 2 && context.workerFailures().isEmpty()
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        if (!context.workerFailures().isEmpty()) {
            fail("%s第 %d 次：工作线程意外异常：%s", label, attempt, context.workerFailures());
        }
        assertThat(context.results()).as("第 %d 次：两发都应有结果", attempt).hasSize(2);
    }

    /**
     * 异内容并发臂的收敛断言：双双 pushed＋零 error、恰好两个下载文件在场（静默覆盖＝只剩一个，
     * 本臂红）、每个推送返回的文件名都指向它自己的源内容（按标题认领）。
     *
     * @param results 两个工作线程的推送结果
     * @param sessionRoot 会话工作区根
     * @param contentByTitle 推送标题到该 worker 源内容的映射
     * @param attempt 迭代号（诊断用）
     * @throws IOException 列目录或读文件失败
     */
    private static void assertDifferentContentDelivered(final List<PushResult> results,
            final Path sessionRoot, final Map<String, byte[]> contentByTitle, final int attempt)
            throws IOException {
        long pushed = results.stream().filter(PushResult::isPushed).count();
        long errors = results.stream().filter(result -> result.error().isPresent()).count();
        if (pushed != 2 || errors != 0) {
            fail("异内容并发第 %d 次：期望双双 pushed＋零 error，实际 pushed=%d errors=%d：%s",
                    attempt, pushed, errors, results);
        }
        Path output = sessionRoot.resolve("output");
        try (Stream<Path> files = Files.list(output)) {
            assertThat(files.filter(file -> !isStagingTemp(file)).toList())
                    .as("第 %d 次：恰好两个下载文件（静默覆盖＝只剩一个）", attempt).hasSize(2);
        }
        for (PushResult result : results) {
            String title = String.valueOf(result.fields().get("title"));
            String fileName = String.valueOf(result.fields().get("fileName"));
            if (!Arrays.equals(Files.readAllBytes(output.resolve(fileName)), contentByTitle.get(title))) {
                fail("异内容并发第 %d 次：%s 返回的文件名 %s 指向的不是它自己的内容", attempt, title, fileName);
            }
        }
    }

    /**
     * 真权限错（源不可读）直出：一次失败、用户文案带 AccessDeniedException 类名、不被竞争
     * 耗尽文案吞掉（若回退到 FSE 兜底重试会先耗尽为 IOException——本测红）。POSIX 文件属性
     * 不可用的平台与可读身份（如 root）自动跳过。
     *
     * @throws Exception 文件 IO
     */
    @Test
    void pushFileUnreadableSourceFailsFastWithPreciseCause() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(baseRoot)
                .supportsFileAttributeView(PosixFileAttributeView.class));
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Path locked = sessionRoot.resolve("locked.txt");
        Files.write(locked, new byte[] {7, 7, 7});
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        Assumptions.assumeTrue(!Files.isReadable(locked), "运行身份可读（如 root）——跳过");
        try {
            PushResult result = channel().pushFile(new PushFileRequest("locked.txt", "权限", null, false));
            assertThat(result.error()).hasValueSatisfying(message -> assertThat(message)
                    .contains("Failed to stage file into session output: locked.txt")
                    .contains("AccessDeniedException")
                    .doesNotContain("exhausted"));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    /**
     * 竞态臂单次迭代的收敛断言：恰一 pushed＋恰一 skipped＋零 error，且胜者产物在场。硬链接发布
     * 不暴露半份内容（可见文件必完整），同内容并发恒收敛原名；文件名仍以胜者结果为准（不另断言
     * 特定名字，保持断言与实现解耦）。
     *
     * @param results 两个工作线程的推送结果
     * @param sessionRoot 本迭代会话工作区根
     * @param attempt 迭代号（诊断用）
     * @throws IOException 查产物在场失败
     */
    private static void assertStagingConverged(final List<PushResult> results, final Path sessionRoot,
            final int attempt) throws IOException {
        long pushed = results.stream().filter(PushResult::isPushed).count();
        long skipped = results.stream().filter(PushResult::isSkipped).count();
        long errors = results.stream().filter(result -> result.error().isPresent()).count();
        // 恰一推成＋恰一跳过＋零 error：败者撞 FAE 未分诊＝error（修复前形态），双推成＝判重面失效
        if (pushed != 1 || skipped != 1 || errors != 0) {
            fail("暂存竞态第 %d 次：期望恰一 pushed＋恰一 skipped＋零 error，实际 pushed=%d"
                    + " skipped=%d errors=%d：%s", attempt, pushed, skipped, errors, results);
        }
        String winnerName = results.stream().filter(PushResult::isPushed)
                .map(result -> String.valueOf(result.fields().get("fileName")))
                .findFirst().orElseThrow();
        assertThat(Files.exists(sessionRoot.resolve("output").resolve(winnerName)))
                .as("第 %d 次：胜者（%s）的暂存产物在场", attempt, winnerName).isTrue();
    }

    /**
     * 暂存临时文件判定：按文件名字符串后缀匹配。不可改用 {@code Path.endsWith(String)}——它按路径
     * 名元素整段比较，对「源名-UUID.staging」恒为 false，残留断言会静默变成恒真。
     *
     * @param file output 目录下的条目
     * @return 文件名以暂存后缀结尾时为 true
     */
    private static boolean isStagingTemp(final Path file) {
        return file.getFileName().toString().endsWith(DaSessionOutputChannel.STAGE_TEMP_SUFFIX);
    }

    /**
     * 断言 output 目录里没有不合契约的暂存残留（须对全量列举断言：对已滤除暂存的集合再滤恒真）。
     * 暂存清理是尽力而为（删除失败只记 WARN、不改变推送结果）。POSIX 文件系统上删除刚建的常规文件
     * 没有环境性失败原因，任何残留都是缺陷；其他平台（如 Windows 上被杀毒或索引进程短暂占用）只放行
     * 被清理失败 WARN 点名的残留，未被点名的残留说明清理没有执行。
     *
     * @param output 会话 output 目录
     * @param warnings 本臂捕获的 channel 日志事件
     * @param attempt 迭代号（诊断用）
     * @throws IOException 列目录失败
     */
    private static void assertNoSilentStagingLeftovers(final Path output, final List<ILoggingEvent> warnings,
            final int attempt) throws IOException {
        boolean tolerateLoggedFailures = !Files.getFileStore(output)
                .supportsFileAttributeView(PosixFileAttributeView.class);
        try (Stream<Path> leftovers = Files.list(output)) {
            assertThat(leftovers.filter(DaPushChannelTest::isStagingTemp)
                    .filter(file -> !tolerateLoggedFailures || warnings.stream().noneMatch(event ->
                            event.getFormattedMessage().contains("staging temp cleanup failed fileName="
                                    + file.getFileName())))
                    .toList())
                    .as("第 %d 次：无不合契约的暂存残留（POSIX 零残留；其他平台只放行 WARN 点名的）", attempt)
                    .isEmpty();
        }
    }

    @Test
    void pushFileAfterPushContentOfSameFileIsNotDeduped() throws Exception {
        // 推过卡片后，再推同一文件下载不应被判为重复
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("r.md"), "# 报告", StandardCharsets.UTF_8);

        assertThat(channel.pushContent(new PushContentRequest("markdown", "卡片", null, "r.md", null, false))
                .isPushed()).isTrue();
        assertThat(channel.pushFile(new PushFileRequest("r.md", "下载", null, false)).isPushed()).isTrue();
    }

    @Test
    void pushFileKeepsOriginalNameAndNumbersOnlyDifferentContent() throws Exception {
        // 推送 output/ 以外的文件时，下载名应保持原名，不添加内部前缀
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot.resolve("data"));
        Files.createDirectories(sessionRoot.resolve("tmp"));
        Files.writeString(sessionRoot.resolve("data/quotes.csv"), "a,b;1,2", StandardCharsets.UTF_8);
        Files.writeString(sessionRoot.resolve("tmp/quotes.csv"), "a,b;3,4", StandardCharsets.UTF_8);

        PushResult first = channel.pushFile(new PushFileRequest("data/quotes.csv", "报价", null, false));
        PushResult again = channel.pushFile(new PushFileRequest("data/quotes.csv", "报价", null, true));
        PushResult other = channel.pushFile(new PushFileRequest("tmp/quotes.csv", "报价二", null, false));

        assertThat(first.fields().get("fileName")).isEqualTo("quotes.csv");
        assertThat(again.fields().get("fileName")).as("同一文件再推：沿用原名，不另存").isEqualTo("quotes.csv");
        assertThat(other.fields().get("fileName")).as("同名不同内容：加序号，不覆盖前一次的下载")
                .isEqualTo("quotes (1).csv");
        assertThat(String.valueOf(other.fields().get("downloadUrl"))).endsWith("/output/quotes%20(1).csv");
        assertThat(Files.readString(sessionRoot.resolve("output/quotes.csv"))).contains("1,2");
        assertThat(Files.readString(sessionRoot.resolve("output/quotes (1).csv"))).contains("3,4");
    }

    @Test
    void pushFileFromOutputSubdirectoryIsStagedAtTopLevel() throws Exception {
        // output/ 子目录里的文件原来按“已在 output”处理，下载链接却指向 output/ 顶层，下载不到
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot.resolve("output/charts"));
        Files.write(sessionRoot.resolve("output/charts/c.png"), new byte[] {9, 8, 7});
        Files.write(sessionRoot.resolve("output/direct.bin"), new byte[] {1});

        PushResult nested = channel.pushFile(new PushFileRequest("output/charts/c.png", "图", null, false));
        PushResult direct = channel.pushFile(new PushFileRequest("output/direct.bin", "原地", null, false));

        assertThat(nested.fields().get("fileName")).isEqualTo("c.png");
        assertThat(sessionRoot.resolve("output/c.png")).exists();
        assertThat(direct.fields().get("fileName")).isEqualTo("direct.bin");
    }

    @Test
    void pushContentKeepsFileTypeLikeOriginal() throws Exception {
        // 与原版行为一致：type=file 保留（推送前的确认由 DaPermissionHost 交回引擎按 ask 处理）
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("r.md"), "# 报告正文足够长的内容", StandardCharsets.UTF_8);
        Files.writeString(sessionRoot.resolve("r2.md"), "# 另一份报告的正文内容", StandardCharsets.UTF_8);

        PushResult asFile = channel.pushContent(new PushContentRequest("file", "报告", null, "r.md", null, false));
        PushResult inline = channel.pushContent(new PushContentRequest("markdown", "报告二", null, "r2.md", null,
                false));

        assertThat(asFile.isPushed()).isTrue();
        assertThat(asFile.fields().get("type")).isEqualTo("file");
        assertThat(inline.isPushed()).as("filePath 内联展示照常可用").isTrue();
    }

    @Test
    void pushFileRespectsSizeLimit() throws Exception {
        DaSessionOutputChannel channel = new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 4L);
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot);
        Files.write(sessionRoot.resolve("big.bin"), new byte[] {1, 2, 3, 4, 5});

        PushResult result = channel.pushFile(new PushFileRequest("big.bin", "大文件", null, false));

        assertThat(result.error()).hasValueSatisfying(
                message -> assertThat(message).contains("exceeds push size limit"));
    }

    @Test
    void listPushedReturnsItemsWithHashPrefix() {
        DaSessionOutputChannel channel = channel();
        channel.pushContent(new PushContentRequest("text", "a", "alpha", null, null, false));
        channel.pushFile(prepareSourceFile("note.txt", "note".getBytes(StandardCharsets.UTF_8)));

        PushedHistory history = channel.listPushed(50);

        assertThat(history.totalPushed()).isEqualTo(2);
        assertThat(history.items()).hasSize(2);
        Map<?, ?> last = history.items().get(1);
        assertThat(last.get("pushedVia")).isEqualTo("push_file");
        assertThat(String.valueOf(last.get("fileName"))).isEqualTo("note.txt");
        assertThat(String.valueOf(last.get("contentHash"))).hasSize(8);
    }

    @Test
    void historyRebuildsFromFileForNewInstance() {
        DaSessionOutputChannel first = channel();
        first.pushContent(new PushContentRequest("text", "持久", "persisted body", null, null, false));

        DaSessionOutputChannel restarted = new DaSessionOutputChannel(baseRoot, URL_TEMPLATE, 1000L,
                new DaPushHistoryStore());

        assertThat(restarted.listPushed(50).totalPushed()).isEqualTo(1);
        PushResult duplicate = restarted.pushContent(
                new PushContentRequest("text", "again", "persisted body", null, null, false));
        assertThat(duplicate.isSkipped()).as("换实例后同内容仍去重（jsonl 重建）").isTrue();
    }

    @Test
    void pushAreaIsRejectedByChannel() throws Exception {
        DaSessionOutputChannel channel = channel();
        Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
        Files.createDirectories(sessionRoot.resolve(".push"));
        Files.writeString(sessionRoot.resolve(".push/history.jsonl"), "{}\n");

        PushResult content = channel.pushContent(
                new PushContentRequest("text", "t", null, ".push/history.jsonl", null, false));
        PushResult file = channel.pushFile(new PushFileRequest(".push/history.jsonl", "t", null, false));

        assertThat(content.error()).hasValueSatisfying(message -> assertThat(message).contains("reserved area"));
        assertThat(file.error()).hasValueSatisfying(message -> assertThat(message).contains("reserved area"));
    }

    @Test
    void concurrentAppendKeepsHistoryConsistent() throws Exception {
        DaSessionOutputChannel channel = channel();
        ExecutorService pool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            for (int workerIndex = 0; workerIndex < 4; workerIndex++) {
                final int t = workerIndex;
                pool.submit(() -> {
                    // Holder 是线程窗口——工作线程各自绑定同一会话（会话身份跨线程一致）
                    DaToolContextHolder.set(new DaToolContext("s1", "default-user", List.of()));
                    try {
                        for (int i = 0; i < 25; i++) {
                            channel.pushContent(new PushContentRequest("text", "t" + t,
                                    "body-" + t + "-" + i, null, null, false));
                        }
                    } finally {
                        DaToolContextHolder.clear();
                    }
                });
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        PushedHistory history = channel.listPushed(50);
        assertThat(history.totalPushed()).as("100 并发推送全入账").isEqualTo(100);
        assertThat(history.items()).hasSize(50);
    }

    @Test
    void noSessionContextReturnsError() {
        DaToolContextHolder.clear();

        PushResult content = channel().pushContent(
                new PushContentRequest("text", "t", "data", null, null, false));
        PushResult file = channel().pushFile(new PushFileRequest("x.txt", "t", null, false));

        assertThat(content.error()).hasValueSatisfying(message -> assertThat(message).contains("No session context"));
        assertThat(file.error()).hasValueSatisfying(message -> assertThat(message).contains("No session context"));
    }

    @Test
    void uriComponentEncodingMatchesJsSemantics() {
        assertThat(DaSessionOutputChannel.encodeUriComponent("main_1_报告 v2.txt"))
                .isEqualTo("main_1_%E6%8A%A5%E5%91%8A%20v2.txt");
        assertThat(DaSessionOutputChannel.encodeUriComponent("a!~*'()b"))
                .isEqualTo("a!~*'()b");
    }

    private PushFileRequest prepareSourceFile(final String name, final byte[] bytes) {
        try {
            Path sessionRoot = DaSessionWorkspace.effectiveRoot(baseRoot);
            Files.createDirectories(sessionRoot);
            Files.write(sessionRoot.resolve(name), bytes);
            return new PushFileRequest(name, name, null, false);
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * push 类工具卡的并发安全声明契约（core 并发安全声明门的仓内侧）：push_file/push_content
     * 写会话共享的 output 目录与推送账本，工具卡必须声明 parallelSafe=false——core 的
     * AbilityManager 按该声明把工具当独占屏障（与其余工具调用互斥），这是 K7 类交错在并行派发
     * 下的结构性闸门；声明回归（卡片改回默认 true）即红。
     */
    @Test
    void pushToolCardsDeclareNotParallelSafe() {
        for (ToolCard card : new ToolCard[] {
                new DaPushTools.PushFileTool(null).getCard(),
                new DaPushTools.PushContentTool(null).getCard()}) {
            assertThat(card.isParallelSafe())
                    .as("工具 %s 声明 parallelSafe=false（写会话共享状态，独占屏障）", card.getName())
                    .isFalse();
        }
    }
}
