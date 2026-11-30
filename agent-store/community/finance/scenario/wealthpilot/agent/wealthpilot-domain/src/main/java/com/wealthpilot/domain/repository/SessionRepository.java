/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.repository;

import com.wealthpilot.domain.entity.Session;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * SessionRepository.
 *
 * @since 0.1.0
 */
@Repository
public interface SessionRepository extends JpaRepository<Session, String> {
    /**
     * findByCustomerIdAndStatusOrderByUpdatedAtDesc.
     *
     * @param customerId customerId
     * @param status status
     * @return result
     */
    List<Session> findByCustomerIdAndStatusOrderByUpdatedAtDesc(Integer customerId, String status);

    /**
     * findByCustomerIdOrderByUpdatedAtDesc.
     *
     * @param customerId customerId
     * @return result
     */
    List<Session> findByCustomerIdOrderByUpdatedAtDesc(Integer customerId);
}
