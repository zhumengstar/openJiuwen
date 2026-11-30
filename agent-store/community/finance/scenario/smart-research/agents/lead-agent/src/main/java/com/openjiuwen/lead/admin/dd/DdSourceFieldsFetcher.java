/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import com.openjiuwen.framework.citation.CitationRecord;
import com.openjiuwen.framework.citation.WebCitationProvider;
import com.openjiuwen.framework.derivation.TicketFieldFetcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 尽调（DD）输入源拉取器 —— sessionId → Web 检索来源（{@link WebCitationProvider}）→
 * 章号分组，实现 {@link TicketFieldFetcher} 供推导图 analyzer 与 fetchAllFields 直接复用。
 * 
 * <p>DD 无工单号：analyzer 的 ticketNo 参数即 sessionId。返回形态
 * {@code {"5": "12 条来源：示例财经门户A；示例财经门户B…"}}——计数前置（输入节点 40 字符截断窗内
 * 仍可读），来源名去重保序、最多列 5 个。</p>
 * 
 * <p><b>章节归属口径</b>（2026-09-16 真会话实证）：写作层落库的 web 来源 sectionId 多为空
 * （会话级共享检索池，未分章），按章号分组会全落空 → 输入节点集体显示「未读取到任何栏位值」。
 * 兜底：sectionId 非空且章号匹配 → 计入该章；sectionId 空/无法解析 → 计入「会话共享检索池」
 * 对任意章可用（值文案显式披露 {@code （会话共享检索池，未分章）}，不虚报章节精确归属）；
 * 无任何来源章返回空 Map（输入节点诚实显示「未读取到任何栏位值」，不脑补）。
 * <b>§11#7 分章诚实计数</b>（2026-09-19）：有本章来源时 headline=本章实际条数、名称只列本章，
 * 共享池改「另有 N 条会话共享池」附注（此前 tagged+pool 合并进总数=每章都显示全会话量，
 * 章级来源量虚高）；tagged==0 保留池披露原文案。
 * {@code fromMock()=false}（真实溯源读回，非 mock 兜底）。</p>
 * 
 * <p>溯源读回失败降级空 Map（不阻断推导图，与场景质检降级语义一致）。
 * resolver 函数注入缝便于单测隔离 RuntimeCitationRecorder 静态存储。</p>
 *
 * @author framework-sdk（DD 场景层）
 * @since v1.0.0
 */
public class DdSourceFieldsFetcher implements TicketFieldFetcher {
    private static final Logger log = LoggerFactory.getLogger(DdSourceFieldsFetcher.class);

    /** 来源名展示上限（计数前置，超出的以「等」收尾）。 */
    private static final int MAX_NAMES = 5;

    private final String sessionId;
    private final Function<String, List<CitationRecord>> resolver;

    public DdSourceFieldsFetcher(String sessionId) {
        this(sessionId, null);
    }

    public DdSourceFieldsFetcher(String sessionId, Function<String, List<CitationRecord>> resolver) {
        this.sessionId = sessionId;
        this.resolver = resolver != null ? resolver : WebCitationProvider.get()::resolveBySession;
    }

    @Override
    public Map<String, String> fetchFields(String ticketNo, String chapterId) {
        String sid = ticketNo != null && !ticketNo.isBlank() ? ticketNo : sessionId;
        int ch = leadingChapterNo(chapterId);
        if (sid == null || sid.isBlank() || ch <= 0) {
            return Map.of();
        }
        List<CitationRecord> records = resolveRecords(sid);
        if (records.isEmpty()) {
            return Map.of();
        }
        ChapterCounts counts = countByChapter(records, ch);
        if (counts.total() == 0) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put(String.valueOf(ch), renderValue(counts));
        return out;
    }

    /**
     * 解析会话来源；溯源存储未就绪/读回失败时降级为空列表。
     *
     * @param sid 会话 ID。
     * @return 来源记录；无数据或异常时为空列表。
     */
    private List<CitationRecord> resolveRecords(String sid) {
        try {
            List<CitationRecord> records = resolver.apply(sid);
            return records == null ? List.of() : records;
        } catch (IllegalStateException e) {
            // 边界兜底：溯源存储未就绪/读回失败，降级空 Map 不阻断推导图
            return List.of();
        }
    }

    /**
     * 按章归属统计来源条数与展示名。
     *
     * @param records 来源记录。
     * @param ch 目标章号。
     * @return 统计结果。
     */
    private static ChapterCounts countByChapter(List<CitationRecord> records, int ch) {
        int tagged = 0;
        int pool = 0;
        Set<String> taggedNames = new LinkedHashSet<>();
        Set<String> poolNames = new LinkedHashSet<>();
        for (CitationRecord r : records) {
            if (r == null) {
                continue;
            }
            String sec = r.sectionId();
            int recCh = leadingChapterNo(sec);
            String name = displayLabel(r);
            if (recCh == ch) {
                tagged++;
                addName(taggedNames, name);
            } else if (sec == null || sec.isBlank() || recCh < 0) {
                // 会话级来源（未分章归属）→ 共享检索池，对任意章可用
                pool++;
                addName(poolNames, name);
            } else {
                // 有归属章号但属于其他章：不计入本章也不计入共享池（G.CTL.02 补全 else，行为不变）
                log.debug("citation tagged to chapter {} not counted for chapter {}", recCh, ch);
            }
        }
        return new ChapterCounts(tagged, pool, taggedNames, poolNames);
    }

    /**
     * 展示名非空时收集。
     *
     * @param names 名称集合。
     * @param name 展示名。
     */
    private static void addName(Set<String> names, String name) {
        if (!name.isBlank()) {
            names.add(name);
        }
    }

    /**
     * 渲染来源说明文案。
     *
     * @param counts 章级统计。
     * @return 展示文本。
     */
    private static String renderValue(ChapterCounts counts) {
        // §11#7（2026-09-19）分章诚实计数：有本章来源时 headline=本章实际条数（名称只列本章），
        // 共享池不并入总数虚报章级来源量，改「另有 N 条会话共享池」附注披露（不丢数据）；
        // tagged==0 保留原文案「N 条来源（会话共享检索池，未分章）」——现状语义零变化。
        Set<String> shown = counts.tagged() > 0 && !counts.taggedNames().isEmpty()
            ? counts.taggedNames() : counts.poolNames();
        StringBuilder v = new StringBuilder();
        if (counts.tagged() > 0) {
            v.append(counts.tagged()).append(" 条本章来源");
            if (counts.pool() > 0) {
                v.append("（另有 ").append(counts.pool()).append(" 条会话共享池，未分章）");
            }
        } else {
            v.append(counts.pool()).append(" 条来源（会话共享检索池，未分章）");
        }
        v.append("：").append(String.join("；", shown.stream().limit(MAX_NAMES).toList()));
        if (shown.size() > MAX_NAMES) {
            v.append(" 等");
        }
        return v.toString();
    }

    /**
     * 章级来源统计结果（本章条数 / 共享池条数 / 各自展示名）。
     *
     * @param tagged 本章来源条数。
     * @param pool 会话共享池条数。
     * @param taggedNames 本章来源展示名。
     * @param poolNames 共享池展示名。
     */
    private record ChapterCounts(int tagged, int pool, Set<String> taggedNames, Set<String> poolNames) {
        /**
         * 总条数。
         *
         * @return 本章 + 共享池条数。
         */
        int total() {
            return tagged + pool;
        }
    }

    @Override
    public boolean fromMock() {
        return false;
    }

    /**
     * 来源展示名：sourceName 优先，退 payload.title / link（溯源记录去标识后仍可读）。 
     *
     * @param r 参数 r。
     * @return 返回显示文本的结果。
     */
    private static String displayLabel(CitationRecord r) {
        if (r.sourceName() != null && !r.sourceName().isBlank()) {
            return r.sourceName().trim();
        }
        Object title = r.payload() == null ? null : r.payload().get("title");
        if (title != null && !String.valueOf(title).isBlank()) {
            return String.valueOf(title).trim();
        }
        return r.link() == null ? "" : r.link().trim();
    }

    /**
     * 段/章 id 首个整数（"5.2"→5，"ch5"→5，"summary"→-1）。 
     *
     * @param sectionId 章节ID。
     * @return 返回处理结果。
     */
    private static int leadingChapterNo(String sectionId) {
        if (sectionId == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+")
                .matcher(sectionId.trim());
        return m.find() ? Integer.parseInt(m.group()) : -1;
    }
}
