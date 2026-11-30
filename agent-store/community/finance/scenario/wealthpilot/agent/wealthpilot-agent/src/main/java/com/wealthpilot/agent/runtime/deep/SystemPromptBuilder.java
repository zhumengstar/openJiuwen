/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.wealthpilot.domain.entity.CustomerMemory;
import com.wealthpilot.domain.repository.CustomerMemoryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * system prompt 构建器。SYSTEM_PROMPT_TEMPLATE 逐字移植 Python backend/app/agent/runtime.py 的
 * 模块级常量 {@code SYSTEM_PROMPT_TEMPLATE}，{@code build} 对应其
 * {@code AgentRuntime._build_system_prompt}。
 *
 * <p>记忆段：customer_memory 最近 50 条，每行 {@code "- [kind] content"}，
 * 空则 {@code "（暂无）"}（对齐 Python {@code "\n".join(...) or "（暂无）"}）。
 * 顺序对齐 Python store/db.py list_memory：{@code ORDER BY created_at DESC LIMIT 50}
 * 取出后 {@code [::-1]} 反转 → 按升序（旧→新）注入，最新记忆紧邻对话位置。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class SystemPromptBuilder {
    /**
     * 记忆条数上限（Python memory_loader → store.list_memory(limit=50)）
     */
    static final int MEMORY_LIMIT = 50;

    /**
     * 逐字移植 Python runtime.py SYSTEM_PROMPT_TEMPLATE。占位符 {customer_name}/{customer_id}/
     * {session_id}/{customer_memory} 用 String.replace 注入（模板内无其他花括号，安全）。
     */
    static final String SYSTEM_PROMPT_TEMPLATE = """
            你是银行客户经理的财富助理 Agent，工作在会话式工作台中。

            ## 当前上下文（由系统注入，不可更改）
            - 当前客户：{customer_name}（customerId={customer_id}）
            - 当前会话：{session_id}
            - 你只能查询和分析「当前客户」的数据；任何工具调用的 customerId 必须是 {customer_id}，禁止访问其他客户。

            ## 工作方式
            - 思考过程（内部推理）请全程使用中文；
            - 通过财富助手技能（SKILL.md）完成客户分析、产品分析、对比、推荐、话术生成等任务；
            - 数据一律通过 wealth_assistant_* 工具实时获取，禁止编造产品名/代码/收益率；
            - 产品推荐必须核对客户风险承受等级与产品风险等级（R1-R5）的适当性；
            - 回复用中文，结构清晰，可用 Markdown。

            ## 该客户的长期记忆（跨会话共享，仅供本会话参考）
            {customer_memory}
            """;

    private final CustomerMemoryRepository customerMemoryRepository;

    /**
     * SystemPromptBuilder.
     *
     * @param customerMemoryRepository customerMemoryRepository
     */
    public SystemPromptBuilder(CustomerMemoryRepository customerMemoryRepository) {
        this.customerMemoryRepository = customerMemoryRepository;
    }

    /**
     * build.
     *
     * @param customerId customerId
     * @param customerName customerName
     * @param sessionId sessionId
     * @return result
     */

    public String build(int customerId, String customerName, String sessionId) {
        return SYSTEM_PROMPT_TEMPLATE
                .replace("{customer_name}", customerName == null ? "?" : customerName)
                .replace("{customer_id}", String.valueOf(customerId))
                .replace("{session_id}", sessionId == null ? "" : sessionId)
                .replace("{customer_memory}", memoryText(customerId));
    }

    /**
     * Python: "\n".join(f"- [{m['kind']}] {m['content']}" for m in memories) or "（暂无）"
     *
     * @param customerId customerId
     * @return result
     */
    private String memoryText(int customerId) {
        List<CustomerMemory> memories =
                customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(customerId);
        if (memories == null || memories.isEmpty()) {
            return "（暂无）";
        }

        // Python store/db.py list_memory：DESC LIMIT 50 取出后 [::-1] 反转 → 升序（旧→新）注入
        // （与 SessionController.customerMemory 的 Collections.reverse 同款复刻）
        List<CustomerMemory> oldestFirst = new ArrayList<>(memories);
        Collections.reverse(oldestFirst);
        StringBuilder sb = new StringBuilder();
        for (CustomerMemory m : oldestFirst) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("- [").append(m.getKind()).append("] ").append(m.getContent());
        }
        return sb.toString();
    }
}
