/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.repository;

import com.wealthpilot.domain.entity.CustomerMemory;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * CustomerMemoryRepository.
 *
 * @since 0.1.0
 */
@Repository
public interface CustomerMemoryRepository extends JpaRepository<CustomerMemory, String> {
    /**
     * findByCustomerIdOrderByCreatedAtDesc.
     *
     * @param customerId customerId
     * @return result
     */
    List<CustomerMemory> findByCustomerIdOrderByCreatedAtDesc(Integer customerId);

    /**
     * findTop50ByCustomerIdOrderByCreatedAtDesc.
     *
     * @param customerId customerId
     * @return result
     */
    List<CustomerMemory> findTop50ByCustomerIdOrderByCreatedAtDesc(Integer customerId);

    /**
     * created_at 倒序 + 动态 limit（MemoryStore.recent，对齐 Python list_memory LIMIT ?）
     *
     * @param customerId customerId
     * @param pageable pageable
     * @return result
     */
    List<CustomerMemory> findByCustomerIdOrderByCreatedAtDesc(Integer customerId, Pageable pageable);
}
