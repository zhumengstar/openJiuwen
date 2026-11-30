/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.store;

import com.wealthpilot.domain.entity.CustomerMemory;
import com.wealthpilot.domain.repository.CustomerMemoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 客户记忆聚合存储（自 StorageService 上帝类按聚合平移；行为对齐 Python backend/app/store/db.py
 * 的 add_memory/list_memory）。
 *
 * @since 0.1.0
 */
@Service
@RequiredArgsConstructor
public class MemoryStore {
    private final CustomerMemoryRepository customerMemoryRepository;

    /**
     * addMemory.
     *
     * @param customerId customerId
     * @param kind kind
     * @param content content
     * @return result
     */

    @Transactional
    public CustomerMemory addMemory(Integer customerId, String kind, String content) {
        CustomerMemory memory = new CustomerMemory();
        memory.setId(SessionStore.genId("mem"));
        memory.setCustomerId(customerId);
        memory.setKind(kind == null ? "insight" : kind);
        memory.setContent(content);
        return customerMemoryRepository.save(memory);
    }

    /**
     * listMemory.
     *
     * @param customerId customerId
     * @return result
     */
    @Transactional(readOnly = true)
    public List<CustomerMemory> listMemory(Integer customerId) {
        return customerMemoryRepository.findTop50ByCustomerIdOrderByCreatedAtDesc(customerId);
    }

    /**
     * 最近 limit 条客户记忆（created_at 倒序）。对齐 Python db.py list_memory 的
     * {@code ORDER BY created_at DESC LIMIT ?}（Python 返回前会 [::-1] 反转成升序，
     * 反转属展示层语义，由调用方决定；memory_loader 即 SystemPromptBuilder/控制器）。
     *
     * @param customerId customerId
     * @param limit limit
     * @return result
     */
    @Transactional(readOnly = true)
    public List<CustomerMemory> recent(Integer customerId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return customerMemoryRepository.findByCustomerIdOrderByCreatedAtDesc(customerId, PageRequest.of(0, limit));
    }
}
