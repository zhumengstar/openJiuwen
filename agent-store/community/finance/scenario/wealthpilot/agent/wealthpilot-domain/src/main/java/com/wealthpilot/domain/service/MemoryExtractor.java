/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.service;

import com.wealthpilot.domain.store.MemoryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * P0 简化版 L2 记忆提取：长回复中含记忆性关键词时，截取关键句入库 customer_memory。
 *
 * <p>逐行移植 Python backend/app/api/sessions.py 的 {@code _maybe_extract_memory}
 * （模块级常量 {@code _MEMORY_KEYWORDS} 一并移植）。升级路径（Python 注释原文）：
 * 换 openjiuwen core.memory 引擎（scope_id=customer:{id}）。</p>
 *
 * <p>算法（与 Python 严格一致）：</p>
 * <ol>
 * <li>{@code len(content) < 80} 直接返回（短回复不提取）；</li>
 * <li>按行拆分，过滤空白行，每行做 {@code strip("- ").strip()}（去两端 '-'/' ' 再去两端空白，
 * 对齐 Python {@code [ln.strip("- ").strip() for ln in content.splitlines() if ln.strip()]}）；</li>
 * <li>命中任一关键词（偏好/厌恶/倾向/结论/建议关注/承诺/跟进）的行取前 3——
 * <b>先取前 3 再做长度过滤</b>：命中但超长/超短的行仍占用 3 条配额
 * （Python {@code hits = [...][:3]} 后才 {@code if 10 <= len(hit) <= 200}）；</li>
 * <li>行长 10~200（含端点）才入库；</li>
 * <li>kind 判定：含 偏好/厌恶/倾向 → preference，否则 insight
 * （Python {@code "preference" if any(k in hit for k in ("偏好","厌恶","倾向")) else "insight"}）。</li>
 * </ol>
 *
 * @since 0.1.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryExtractor {
    /**
     * Python sessions.py _MEMORY_KEYWORDS
     */
    static final List<String> MEMORY_KEYWORDS =
            List.of("偏好", "厌恶", "倾向", "结论", "建议关注", "承诺", "跟进");

    /**
     * Python kind 判定三元组（命中即 preference）
     */
    static final List<String> PREFERENCE_KEYWORDS = List.of("偏好", "厌恶", "倾向");

    /**
     * Python: if len(content) < 80: return
     */
    static final int MIN_CONTENT_LENGTH = 80;

    /**
     * Python: hits = [...][:3]
     */
    static final int MAX_HITS = 3;

    /**
     * Python: if 10 <= len(hit) <= 200
     */
    static final int MIN_LINE_LENGTH = 10;
    static final int MAX_LINE_LENGTH = 200;

    private final MemoryStore memoryStore;

    /**
     * 对应 Python sessions.py {@code _maybe_extract_memory(store, customer_id, content)}。
     * 由 chat 链路在 assistant 消息落库后调用（SessionController onComplete）。
     *
     * @param customerId customerId
     * @param content content
     */
    public void maybeExtract(int customerId, String content) {
        // Python: if len(content) < 80: return
        if (content == null || content.length() < MIN_CONTENT_LENGTH) {
            return;
        }

        // Python: lines = [ln.strip("- ").strip() for ln in content.splitlines() if ln.strip()]
        List<String> lines = new ArrayList<>();
        for (String raw : content.split("\\R")) { // \R ≈ Python splitlines（\r\n/\n/\r 等）
            if (raw.strip().isEmpty()) {
                continue; // 过滤空白行（Python if ln.strip()）
            }
            lines.add(stripChars(raw, "- ").strip()); // strip("- ") 后再 .strip()
        }
        int hits = 0;
        for (String line : lines) {
            if (hits >= MAX_HITS) {
                break; // 只处理前 3 条命中行
            }
            if (MEMORY_KEYWORDS.stream().noneMatch(line::contains)) {
                continue;
            }
            hits++; // 命中即占配额（长度不合格的命中行也被 [:3] 切掉，不再补位）
            if (line.length() < MIN_LINE_LENGTH || line.length() > MAX_LINE_LENGTH) {
                continue; // Python: if 10 <= len(hit) <= 200 才入库
            }
            String kind = PREFERENCE_KEYWORDS.stream().anyMatch(line::contains) ? "preference" : "insight";
            memoryStore.addMemory(customerId, kind, line);
        }
    }

    /**
     * Python {@code str.strip("- ")}：去除两端出现的任意 '-' 与 ' ' 字符
     * （Java String.strip 只去空白，无字符集重载，故手写）。
     *
     * @param s s
     * @param chars chars
     * @return result
     */
    private static String stripChars(String s, String chars) {
        int start = 0;
        int end = s.length();
        while (start < end && chars.indexOf(s.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && chars.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(start, end);
    }
}
