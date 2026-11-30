/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.push;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 推送历史仓的直接单测（补 channel 级测试覆盖不到的三个边界面）：
 * 上限逐出与判重的交互（逐出最旧后同内容重推不再判重——原版口径；jsonl 回载同样只保留末尾
 * 上限条）、回载失败的可观测性（WARN 带 sessionRoot、失明只及于既有历史，此后的新内容仍正常
 * 去重），与落盘失败的可观测性（WARN 带 sessionRoot、内存账本照常可用）。
 */
class DaPushHistoryStoreTest {
    @TempDir
    Path baseRoot;

    private final Level previousLevel = storeLogger().getLevel();
    private final ListAppender<ILoggingEvent> logs = attachAppender();

    /**
     * 收尾摘除探针，避免污染后续测试的 logger 挂载。
     */
    @AfterEach
    void detachAppender() {
        storeLogger().detachAppender(logs);
        storeLogger().setLevel(previousLevel);
        logs.stop();
    }

    @Test
    void evictionBeyondMaxEntriesMakesDedupForgetOldest() {
        DaPushHistoryStore store = new DaPushHistoryStore();
        Path sessionRoot = baseRoot.resolve("session");
        for (int i = 1; i <= DaPushHistoryStore.MAX_ENTRIES; i++) {
            store.append(sessionRoot, entry("hash-" + i));
        }
        assertThat(store.entries(sessionRoot)).hasSize(DaPushHistoryStore.MAX_ENTRIES);
        // 未逐出前：最旧条目仍参与判重
        assertThat(store.appendUnlessDuplicate(sessionRoot, entry("hash-1"))).isPresent();

        store.append(sessionRoot, entry("hash-" + (DaPushHistoryStore.MAX_ENTRIES + 1)));
        assertThat(store.entries(sessionRoot)).hasSize(DaPushHistoryStore.MAX_ENTRIES);
        // 逐出后：判重对最旧内容失明（原版 _sessionPushedEntries 口径），最新内容仍命中
        assertThat(store.appendUnlessDuplicate(sessionRoot, entry("hash-1"))).isEmpty();
        assertThat(store.appendUnlessDuplicate(sessionRoot,
                entry("hash-" + (DaPushHistoryStore.MAX_ENTRIES + 1)))).isPresent();
    }

    @Test
    void reloadFromJsonlKeepsLastMaxEntries() {
        Path sessionRoot = baseRoot.resolve("session");
        DaPushHistoryStore first = new DaPushHistoryStore();
        for (int i = 1; i <= DaPushHistoryStore.MAX_ENTRIES + 2; i++) {
            first.append(sessionRoot, entry("hash-" + i));
        }
        // 新实例经 history.jsonl 回载：同样只保留末尾 MAX_ENTRIES 条（文件末尾 500 行重建）
        DaPushHistoryStore reloaded = new DaPushHistoryStore();
        List<DaPushHistoryStore.Entry> entries = reloaded.entries(sessionRoot);
        assertThat(entries).hasSize(DaPushHistoryStore.MAX_ENTRIES);
        assertThat(entries.get(entries.size() - 1).contentHash())
                .isEqualTo("hash-" + (DaPushHistoryStore.MAX_ENTRIES + 2));
    }

    @Test
    void reloadFailureWarnsWithSessionRootAndDedupContinuesForNewContent() throws Exception {
        Path sessionRoot = baseRoot.resolve("session");
        Path history = sessionRoot.resolve(".push").resolve("history.jsonl");
        Files.createDirectories(history.getParent());
        // 模拟崩溃残留的半行：回载整单失败（全有或全无——现状声明行为），
        // WARN 须带 sessionRoot
        Files.writeString(history, "{\"contentHash\": \"trunc", StandardCharsets.UTF_8);

        DaPushHistoryStore store = new DaPushHistoryStore();
        assertThat(store.entries(sessionRoot)).isEmpty();
        assertThat(logs.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("reload failed").contains("sessionRoot");
        });

        // 失明只及于既有历史：此后的新内容正常入账与去重
        assertThat(store.appendUnlessDuplicate(sessionRoot, entry("hash-new"))).isEmpty();
        assertThat(store.appendUnlessDuplicate(sessionRoot, entry("hash-new"))).isPresent();
    }

    @Test
    void persistFailureWarnsWithSessionRootButMemoryLedgerStillWorks() throws Exception {
        Path sessionRoot = baseRoot.resolve("session");
        Path history = sessionRoot.resolve(".push").resolve("history.jsonl");
        Files.createDirectories(history.getParent());
        Files.createDirectory(history); // history.jsonl 为目录 → 落盘必败；内存账本仍可用

        DaPushHistoryStore store = new DaPushHistoryStore();
        store.append(sessionRoot, entry("hash-mem"));
        assertThat(store.entries(sessionRoot)).hasSize(1);
        assertThat(store.appendUnlessDuplicate(sessionRoot, entry("hash-mem"))).isPresent();
        assertThat(logs.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("persist failed").contains("sessionRoot");
        });
    }

    private static DaPushHistoryStore.Entry entry(String contentHash) {
        return new DaPushHistoryStore.Entry(contentHash, "push_content", "t", "ts", null, null, null);
    }

    private static ListAppender<ILoggingEvent> attachAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        storeLogger().setLevel(Level.DEBUG);
        storeLogger().addAppender(appender);
        return appender;
    }

    private static Logger storeLogger() {
        if (LoggerFactory.getLogger(DaPushHistoryStore.class) instanceof Logger logback) {
            return logback;
        }
        throw new AssertionError("logback classic logger expected for DaPushHistoryStore");
    }
}
