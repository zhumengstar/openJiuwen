/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.wealthpilot.domain.entity.CustomerMemory;
import com.wealthpilot.domain.repository.CustomerMemoryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SystemPromptBuilder 单测：模板变量注入 / 记忆行格式 / 空记忆（暂无）/ 50 条上限。
 * 基线：Python backend/app/agent/runtime.py 的 SYSTEM_PROMPT_TEMPLATE +
 * _build_system_prompt（mem_text = "\n".join("- [kind] content") or "（暂无）"）。
 */
@ExtendWith(MockitoExtension.class)
class SystemPromptBuilderTest {
    @Mock
    private CustomerMemoryRepository customerMemoryRepository;

    @InjectMocks
    private SystemPromptBuilder builder;

    private static CustomerMemory memory(String kind, String content) {
        CustomerMemory m = new CustomerMemory();
        m.setCustomerId(7);
        m.setKind(kind);
        m.setContent(content);
        return m;
    }

    @Test
    void templateVariablesInjected() {
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(7))
                .thenReturn(List.of());

        String prompt = builder.build(7, "客户A", "sess-9");

        assertThat(prompt).contains("当前客户：客户A（customerId=7）");
        assertThat(prompt).contains("当前会话：sess-9");
        assertThat(prompt).contains("任何工具调用的 customerId 必须是 7，禁止访问其他客户");

        // 占位符全部替换干净
        assertThat(prompt).doesNotContain("{customer_name}", "{customer_id}",
                "{session_id}", "{customer_memory}");

        // 模板固定段（逐字移植 Python SYSTEM_PROMPT_TEMPLATE）
        assertThat(prompt).contains("你是银行客户经理的财富助理 Agent，工作在会话式工作台中。");
        assertThat(prompt).contains("产品推荐必须核对客户风险承受等级与产品风险等级（R1-R5）的适当性");
    }

    @Test
    void nullCustomerName_fallsBackToQuestionMark() {
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(1))
                .thenReturn(List.of());

        String prompt = builder.build(1, null, "s1");

        // Python: customer.get("CUST_NAME") or customer.get("name") or "?"
        assertThat(prompt).contains("当前客户：?（customerId=1）");
    }

    @Test
    void nullSessionId_rendersEmpty() {
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(1))
                .thenReturn(List.of());

        String prompt = builder.build(1, "客户B", null);

        assertThat(prompt).contains("当前会话：\n");
    }

    @Test
    void memoryLinesFormatted() {
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(7))
                .thenReturn(List.of(
                        memory("preference", "偏好稳健型产品"),
                        memory("insight", "关注养老规划")));

        String prompt = builder.build(7, "客户A", "sess-9");

        // Python: "\n".join(f"- [{m['kind']}] {m['content']}")；DESC 查询结果 [::-1] 反转 → 旧→新
        assertThat(prompt).contains("- [insight] 关注养老规划\n- [preference] 偏好稳健型产品");
        assertThat(prompt).doesNotContain("（暂无）");
    }

    @Test
    void memoriesInjectedOldestFirst_pythonListMemoryReversal() {
        // 回归（发现1/2/9）：Python store/db.py list_memory = ORDER BY created_at DESC LIMIT 50
        // 后 [::-1] → 升序（旧→新）注入 system prompt；repo 按 DESC 返回 [新→旧]，
        // memoryText 必须反转后拼接（与 SessionController.customerMemory 同款复刻）。
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(7))
                .thenReturn(List.of(
                        memory("insight", "最新记忆"),
                        memory("insight", "中间记忆"),
                        memory("insight", "最旧记忆")));

        String prompt = builder.build(7, "客户A", "sess-9");

        assertThat(prompt).contains("- [insight] 最旧记忆\n- [insight] 中间记忆\n- [insight] 最新记忆");

        // 最新记忆最后出现（紧邻对话位置，Python 基线的注意力权重排布）
        assertThat(prompt.indexOf("最旧记忆")).isLessThan(prompt.indexOf("最新记忆"));
    }

    @Test
    void emptyMemories_rendersPlaceholder() {
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(7))
                .thenReturn(List.of());

        assertThat(builder.build(7, "客户A", "sess-9")).contains("（暂无）");
    }

    @Test
    void nullMemories_rendersPlaceholder() {
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(7))
                .thenReturn(null);

        assertThat(builder.build(7, "客户A", "sess-9")).contains("（暂无）");
    }

    @Test
    void fiftyMemories_allRenderedViaTop50Query() {
        List<CustomerMemory> memories = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            memories.add(memory("insight", "记忆条目" + i));
        }
        when(customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(7))
                .thenReturn(memories);

        String prompt = builder.build(7, "客户A", "sess-9");

        // 50 条上限由派生查询方法名 findTop50... 锁定（对齐 Python memory_loader limit=50）
        verify(customerMemoryRepository).findTop50ByCustomerIdOrderByCreatedAtDesc(7);
        assertThat(prompt).contains("- [insight] 记忆条目0");
        assertThat(prompt).contains("- [insight] 记忆条目49");
        assertThat(prompt.lines().filter(l -> l.startsWith("- [insight] ")).count()).isEqualTo(50);
    }
}
