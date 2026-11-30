/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 检索饱和检测器（DA agent-runner.ts SearchSaturationDetector 策略迁移）：
 * 记录每次检索类工具的结果键集合，最近 3 次检索两两重叠度均达阈值（0.8）即判定饱和——
 * 继续检索大概率没有新信息。
 *
 * <p>结果键提取：Map 形态取 results/items/data/records 列表元素的 id/url/path/title/name
 * 字段（缺省退化为元素内容哈希）；String 形态按非空行哈希。重叠度 = |交集| / max(|A|,|B|)。
 * 判定只看键不看内容，不引入模型调用。</p>
 *
 * @since 0.1.1
 */
class SearchSaturationDetector {
    private static final int MAX_HISTORY = 10;
    private static final int MIN_SATURATED_WINDOW = 3;
    private static final int MAX_STRING_KEYS = 64;
    private static final double OVERLAP_THRESHOLD = 0.8;
    private static final List<String> LIST_KEYS = List.of("results", "items", "data", "records");
    private static final List<String> ID_KEYS = List.of("id", "doc_id", "url", "path", "title", "name");

    private final Deque<Set<String>> history = new ArrayDeque<>();

    /**
     * 记录一次检索结果。
     *
     * @param result 工具结果（Map 或 String 形态；无法提取键时忽略）
     */
    void record(Object result) {
        Set<String> keys = extractKeys(result);
        if (keys.isEmpty()) {
            return;
        }
        history.addLast(keys);
        if (history.size() > MAX_HISTORY) {
            history.removeFirst();
        }
    }

    /**
     * 是否已饱和（最近 3 次检索两两重叠度均达阈值）。
     *
     * @return true 表示饱和
     */
    boolean isSaturated() {
        if (history.size() < MIN_SATURATED_WINDOW) {
            return false;
        }
        List<Set<String>> window = List.copyOf(history);
        List<Set<String>> lastThree = window.subList(window.size() - MIN_SATURATED_WINDOW, window.size());
        return overlap(lastThree.get(0), lastThree.get(1)) >= OVERLAP_THRESHOLD
                && overlap(lastThree.get(1), lastThree.get(2)) >= OVERLAP_THRESHOLD;
    }

    private static double overlap(Set<String> first, Set<String> second) {
        if (first.isEmpty() || second.isEmpty()) {
            return 0.0;
        }
        Set<String> intersection = new HashSet<>(first);
        intersection.retainAll(second);
        return (double) intersection.size() / Math.max(first.size(), second.size());
    }

    private static Set<String> extractKeys(Object result) {
        if (result instanceof Map<?, ?> map) {
            return extractFromMap(map);
        }
        if (result instanceof String text) {
            return extractFromText(text);
        }
        return Set.of();
    }

    private static Set<String> extractFromMap(Map<?, ?> map) {
        for (String listKey : LIST_KEYS) {
            if (map.get(listKey) instanceof List<?> items && !items.isEmpty()) {
                Set<String> keys = new HashSet<>();
                for (Object item : items) {
                    keys.add(keyOf(item));
                }
                return keys;
            }
        }
        return Set.of();
    }

    private static String keyOf(Object item) {
        if (item instanceof Map<?, ?> entry) {
            for (String idKey : ID_KEYS) {
                Object value = entry.get(idKey);
                if (value != null) {
                    return String.valueOf(value);
                }
            }
        }
        return String.valueOf(item == null ? null : item.hashCode());
    }

    private static Set<String> extractFromText(String text) {
        Set<String> keys = new HashSet<>();
        for (String line : text.split("\n")) {
            if (!line.isBlank() && keys.size() < MAX_STRING_KEYS) {
                keys.add(String.valueOf(line.strip().hashCode()));
            }
        }
        return keys;
    }
}
