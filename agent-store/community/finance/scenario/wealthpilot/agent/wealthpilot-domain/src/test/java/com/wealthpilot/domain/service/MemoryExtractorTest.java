/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.service;

import com.wealthpilot.domain.store.MemoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * MemoryExtractor 单测（对照 Python backend/app/api/sessions.py _maybe_extract_memory 语义）。
 * 覆盖任务清单：<80 字不提取 / 关键词命中前 3 行 / 行长 10-200 过滤 / kind 判定。
 */
@ExtendWith(MockitoExtension.class)
class MemoryExtractorTest {
    /**
     * 凑长度用的无关键词填充行（16 字，不含任何 _MEMORY_KEYWORDS）
     */
    private static final String PADDING = "今天天气不错，适合出门散步走走。";

    @Mock
    private MemoryStore memoryStore;

    @InjectMocks
    private MemoryExtractor extractor;

    @Test
    void shortContentIsNotExtracted() {
        // Python: if len(content) < 80: return —— 短内容含关键词也不提取
        String content = "客户偏好稳健型产品。".repeat(3); // 30 字
        assertThat(content.length()).isLessThan(80);

        extractor.maybeExtract(1, content);

        verify(memoryStore, never()).addMemory(anyInt(), anyString(), anyString());
    }

    @Test
    void nullContentIsNotExtracted() {
        extractor.maybeExtract(1, null);
        verify(memoryStore, never()).addMemory(anyInt(), anyString(), anyString());
    }

    @Test
    void exactly80CharsIsExtracted() {
        // 边界：len(content) == 80 → 处理（Python 条件是 < 80 才 return）
        String content = padTo("- 客户风险偏好为稳健型，适合中低波动产品。", 80);
        assertThat(content.length()).isEqualTo(80);

        extractor.maybeExtract(7, content);

        // "- " 前缀被 strip("- ") 剥离
        verify(memoryStore).addMemory(7, "preference", "客户风险偏好为稳健型，适合中低波动产品。");
    }

    @Test
    void onlyFirstThreeKeywordLinesAreTaken() {
        // Python: hits = [...][:3] —— 第 4、5 条命中行被丢弃
        String content = String.join("\n",
                "第一条：客户偏好低波动产品。",
                "第二条：客户厌恶本金亏损。",
                "第三条：客户倾向于长期持有。",
                "第四条：结论是配置固收为主。",
                "第五条：建议关注 R2 级产品。",
                PADDING, PADDING);
        assertThat(content.length()).isGreaterThanOrEqualTo(80);

        extractor.maybeExtract(2, content);

        ArgumentCaptor<String> kinds = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> contents = ArgumentCaptor.forClass(String.class);
        verify(memoryStore, times(3)).addMemory(anyInt(), kinds.capture(), contents.capture());
        assertThat(kinds.getAllValues()).containsExactly("preference", "preference", "preference");
        assertThat(contents.getAllValues()).containsExactly(
                "第一条：客户偏好低波动产品。",
                "第二条：客户厌恶本金亏损。",
                "第三条：客户倾向于长期持有。");
    }

    @Test
    void overlongHitLineConsumesQuotaButIsNotStored() {
        // Python 语义：先 [:3] 再长度过滤——超长命中行占用配额且不入库，后续命中行不补位
        String overlong = "偏好" + "长".repeat(200); // 202 字 > 200
        String content = String.join("\n",
                overlong,
                "第二条：结论是维持现有配置。",
                "第三条：承诺下周回访客户。",
                "第四条：跟进产品到期提醒。", // 第 4 条命中，被 [:3] 切掉
                PADDING);

        extractor.maybeExtract(3, content);

        ArgumentCaptor<String> contents = ArgumentCaptor.forClass(String.class);
        verify(memoryStore, times(2)).addMemory(anyInt(), anyString(), contents.capture());
        assertThat(contents.getAllValues()).containsExactly(
                "第二条：结论是维持现有配置。",
                "第三条：承诺下周回访客户。");
    }

    @Test
    void shortHitLineIsSkippedButStillConsumesQuota() {
        // 行长 < 10 不入库（但仍占前 3 配额）
        String content = String.join("\n",
                "偏好稳健。", // 5 字 < 10
                "客户厌恶高风险的短线交易行为。",
                PADDING, PADDING, PADDING, PADDING);
        assertThat(content.length()).isGreaterThanOrEqualTo(80);

        extractor.maybeExtract(4, content);

        verify(memoryStore, times(1)).addMemory(4, "preference", "客户厌恶高风险的短线交易行为。");
    }

    @Test
    void lineLengthBoundariesAreInclusive() {
        // Python: 10 <= len(hit) <= 200 —— 10 与 200 均入库
        String exact10 = "客户偏好低风险产品啊";
        assertThat(exact10.length()).isEqualTo(10);
        String exact200 = "结论" + "稳".repeat(198);
        assertThat(exact200.length()).isEqualTo(200);
        String content = exact10 + "\n" + exact200 + "\n" + PADDING;

        extractor.maybeExtract(5, content);

        verify(memoryStore).addMemory(5, "preference", exact10);
        verify(memoryStore).addMemory(5, "insight", exact200);
    }

    @Test
    void kindIsPreferenceForPreferenceKeywordsOtherwiseInsight() {
        // 偏好/厌恶/倾向 → preference；结论/建议关注/承诺/跟进 → insight；
        // 同时含两类 → preference 优先（Python 先判 ("偏好","厌恶","倾向")）
        String content = String.join("\n",
                "本次沟通结论：客户整体资产稳健。", // insight
                "客户建议关注明年到期的存款。",       // insight
                "综合倾向与结论：维持现有配置。",     // preference（含「倾向」，虽然也含「结论」）
                PADDING, PADDING, PADDING);
        assertThat(content.length()).isGreaterThanOrEqualTo(80);

        extractor.maybeExtract(6, content);

        verify(memoryStore).addMemory(6, "insight", "本次沟通结论：客户整体资产稳健。");
        verify(memoryStore).addMemory(6, "insight", "客户建议关注明年到期的存款。");
        verify(memoryStore).addMemory(6, "preference", "综合倾向与结论：维持现有配置。");
    }

    @Test
    void bulletPrefixAndBlankLinesAreStripped() {
        // Python: [ln.strip("- ").strip() for ln in content.splitlines() if ln.strip()]
        String content = String.join("\n",
                "",                                     // 空白行过滤
                "   ",                                   // 空白行过滤
                "  - 客户承诺每月定投五千元。  ",         // 两端空白 + "- " 前缀剥离
                "---跟进理财产品的净值变化。---",         // 两端 '-' 剥离
                PADDING, PADDING, PADDING);
        assertThat(content.length()).isGreaterThanOrEqualTo(80);

        extractor.maybeExtract(8, content);

        verify(memoryStore).addMemory(8, "insight", "客户承诺每月定投五千元。");
        verify(memoryStore).addMemory(8, "insight", "跟进理财产品的净值变化。");
    }

    @Test
    void crlfLineSeparatorsAreHandled() {
        // Python splitlines 认 \r\n；Java 用 \R
        String content = String.join("\r\n",
                "客户偏好低风险理财。",
                "客户厌恶净值大幅回撤。",
                PADDING, PADDING, PADDING, PADDING);
        assertThat(content.length()).isGreaterThanOrEqualTo(80);

        extractor.maybeExtract(9, content);
        verify(memoryStore).addMemory(9, "preference", "客户偏好低风险理财。");
        verify(memoryStore).addMemory(9, "preference", "客户厌恶净值大幅回撤。");
    }

    /**
     * 用无关键词填充行把总长度凑到恰好 target（截断只会切到 PADDING，不引入关键词）。
     *
     * @param hit hit
     * @param target target
     * @return result
     */
    private static String padTo(String hit, int target) {
        StringBuilder sb = new StringBuilder(hit);
        while (sb.length() < target) {
            sb.append('\n').append(PADDING);
        }
        if (sb.length() > target) {
            sb.setLength(target);
        }
        return sb.toString();
    }
}
