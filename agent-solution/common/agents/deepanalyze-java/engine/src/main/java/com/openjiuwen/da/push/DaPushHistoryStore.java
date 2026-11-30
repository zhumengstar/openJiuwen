/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.push;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 推送历史仓——会话级推送账本的内存缓存与 jsonl 持久化。
 *
 * <p>双形态：进程内按会话缓存（每会话上限 500 条，超出逐出最旧）＋
 * {@code {sessionRoot}/.push/history.jsonl} 追加写（每推送一行，字段覆盖去重
 * 与列表所需）。重启或换实例后首次访问取文件末尾 500 行重建——修复原版
 * 进程内存态重启即丢的问题。{@code .push/} 不在 {@code output/} 下，下载
 * 路由不可达；文件工具拒绝访问该区。</p>
 *
 * <p>线程纪律：跨会话经 ConcurrentHashMap 隔离；单会话条目载体内置同步
 * （追加持锁含落盘、读取出不可变快照），同会话并发工具调用下无交错无
 * ConcurrentModificationException。</p>
 *
 * <p>并发边界：{@link #appendUnlessDuplicate} 的原子性以本 store 实例内的会话条目为锁——
 * 同实例内并发判重收口；跨 store 实例（跨 channel 装配）的并发同内容不去重保证，
 * 由上游同会话串行化守卫（ext 会话槽位）关闭，本类不做文件锁。</p>
 *
 * @since 0.1.3
 */
public final class DaPushHistoryStore {
    /** 每会话内存/文件回放条数上限（同原版 _sessionPushedEntries 口径）。 */
    static final int MAX_ENTRIES = 500;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, SessionEntries> cache = new ConcurrentHashMap<>();

    /**
     * 会话条目载体——追加持锁、读取出快照；上限逐出最旧（同原版
     * _sessionPushedEntries 口径）。
     */
    private static final class SessionEntries {
        private final List<Entry> entries = new ArrayList<>();

        synchronized void add(final Entry entry) {
            entries.add(entry);
            if (entries.size() > MAX_ENTRIES) {
                entries.subList(0, entries.size() - MAX_ENTRIES).clear();
            }
        }

        synchronized List<Entry> snapshot() {
            return List.copyOf(entries);
        }
    }

    /**
     * 取会话推送历史快照（缓存未命中时从 jsonl 末尾重建；恒返回不可变快照——
     * 并发工具调用下读者不与追加者共享可变列表）。
     *
     * @param sessionRoot 会话工作区根
     * @return 推送序条目快照（可能为空列表，恒非 null）
     */
    public List<Entry> entries(final Path sessionRoot) {
        return cache.computeIfAbsent(keyOf(sessionRoot), ignored -> reload(sessionRoot))
                .snapshot();
    }

    /**
     * 追加一条推送记录（内存入账＋jsonl 落盘，全程持锁——同会话并发推送下
     * 文件追加不交错、读者快照一致）。
     *
     * @param sessionRoot 会话工作区根
     * @param entry 推送条目
     */
    public void append(final Path sessionRoot, final Entry entry) {
        SessionEntries list = cache.computeIfAbsent(keyOf(sessionRoot), ignored -> reload(sessionRoot));
        synchronized (list) {
            list.add(entry);
            writeEntry(sessionRoot, entry);
        }
    }

    /**
     * 原子判重追加（#470：此前去重检查与追加是两步非原子，并行工具调用可同时通过
     * 检查双双落库——判重权威收拢到本临界区，进入后才算数）。匹配键＝contentHash×toolName
     * 自然键（与通道面的同工具去重口径一致）；命中即不追加。
     *
     * @param sessionRoot 会话工作区根
     * @param candidate 待追加条目
     * @return 命中的既有条目（未追加）；追加成功为空
     */
    public Optional<Entry> appendUnlessDuplicate(final Path sessionRoot, final Entry candidate) {
        SessionEntries list = cache.computeIfAbsent(keyOf(sessionRoot), ignored -> reload(sessionRoot));
        synchronized (list) {
            for (Entry entry : list.snapshot()) {
                if (entry.matches(candidate.toolName(), candidate.contentHash())) {
                    return Optional.of(entry);
                }
            }
            list.add(candidate);
            writeEntry(sessionRoot, candidate);
            return Optional.empty();
        }
    }

    private static void writeEntry(final Path sessionRoot, final Entry entry) {
        try {
            Path file = historyFile(sessionRoot);
            Files.createDirectories(file.getParent());
            Files.writeString(file, MAPPER.writeValueAsString(entry.toMap()) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            // 落盘失败不阻断推送：内存账本仍可用于本进程去重与列表（带 sessionRoot 供定位）
            org.slf4j.LoggerFactory.getLogger(DaPushHistoryStore.class)
                    .warn("push history persist failed sessionRoot={}: {}", sessionRoot, ex.getMessage());
        }
    }

    private SessionEntries reload(final Path sessionRoot) {
        Path file = historyFile(sessionRoot);
        if (!Files.isRegularFile(file)) {
            return new SessionEntries();
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - MAX_ENTRIES);
            SessionEntries entries = new SessionEntries();
            for (int i = from; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.isBlank()) {
                    continue;
                }
                Entry.fromJson(MAPPER.readValue(line,
                        new TypeReference<Map<String, Object>>() {
                        })).ifPresent(entries::add);
            }
            return entries;
        } catch (IOException ex) {
            // #470 同族的不可观测面：回载失败此前静默返回空账本——去重因此失明（重复落库）。
            // 空账本经 computeIfAbsent 缓存后本进程内不再重试回载：失败前的既有历史对去重
            // 持续不可见直到重启，此后新推内容仍正常去重
            org.slf4j.LoggerFactory.getLogger(DaPushHistoryStore.class)
                    .warn("push history reload failed sessionRoot={} "
                            + "(pre-existing history invisible to dedup until restart): {}",
                            sessionRoot, ex.getMessage());
            return new SessionEntries();
        }
    }

    private static Path historyFile(final Path sessionRoot) {
        return sessionRoot.resolve(com.openjiuwen.da.tools.DaSessionWorkspace.PUSH_AREA)
                .resolve("history.jsonl");
    }

    private static String keyOf(final Path sessionRoot) {
        return sessionRoot.toAbsolutePath().normalize().toString();
    }

    /**
     * 推送条目（字段＝TS SessionPushedEntry：hash/toolName/title/timestamp，
     * fileName/fileSize/mimeType 可空缺席）。
     *
     * @param contentHash 内容 SHA-256（完整 64 位十六进制）
     * @param toolName 推送工具名（push_content / push_file）
     * @param title 标题
     * @param timestamp ISO 时间戳
     * @param fileName 文件名（可空）
     * @param fileSize 文件字节数（可空）
     * @param mimeType MIME（可空）
     */
    public record Entry(String contentHash, String toolName, String title, String timestamp,
            String fileName, Long fileSize, String mimeType) {

        /**
         * 序列化形态（可空字段缺席不出现——与原版 JSON 形态一致）。
         *
         * @return 行 map
         */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("hash", contentHash);
            map.put("toolName", toolName);
            map.put("title", title);
            map.put("timestamp", timestamp);
            if (fileName != null) {
                map.put("fileName", fileName);
            }
            if (fileSize != null) {
                map.put("fileSize", fileSize);
            }
            if (mimeType != null) {
                map.put("mimeType", mimeType);
            }
            return map;
        }

        /**
         * 从 jsonl 行 map 解析。
         *
         * @param raw 行 map
         * @return 条目（缺核心字段为空）
         */
        public static Optional<Entry> fromJson(final Map<?, ?> raw) {
            if (!(raw.get("hash") instanceof String hash) || hash.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new Entry(hash,
                    stringOrEmpty(raw.get("toolName")),
                    stringOrEmpty(raw.get("title")),
                    stringOrEmpty(raw.get("timestamp")),
                    raw.get("fileName") instanceof String name ? name : null,
                    raw.get("fileSize") instanceof Number size ? size.longValue() : null,
                    raw.get("mimeType") instanceof String mime ? mime : null));
        }

        /**
         * 判重自然键匹配（同工具名＋同内容哈希）——快速路径与权威临界区共用，
         * 键加分量时只改这里。
         *
         * @param toolName 工具名
         * @param contentHash 内容哈希
         * @return true＝重复条目
         */
        public boolean matches(final String toolName, final String contentHash) {
            return toolName.equals(this.toolName) && contentHash.equals(this.contentHash);
        }

        private static String stringOrEmpty(final Object raw) {
            return raw instanceof String text ? text : "";
        }
    }
}
