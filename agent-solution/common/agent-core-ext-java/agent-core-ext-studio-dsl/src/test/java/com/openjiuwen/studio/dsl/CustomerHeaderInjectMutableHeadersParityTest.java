/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.kb.CustomerHeaderInject;
import com.openjiuwen.studio.dsl.kb.KnowledgeRequestContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * H15 parity: KB outbound headers must be mutable so {@link CustomerHeaderInject#applyToKb} can
 * {@code putAll} (Python adapters use plain dict).
 *
 * <p>M22 contract: the rename is config-driven and disabled by default (Python
 * {@code CUSTOMER_HEADER_ENABLED}/{@code CUSTOMER_HEADER_MAPPINGS}), so the cases below declare
 * both through the system-property fallback before asserting mutability.
 *
 * @since 2026-09-28
 */
class CustomerHeaderInjectMutableHeadersParityTest {
    private static final String ENABLED_PROP = "studio.dsl.customer-header.enabled";

    private static final String MAPPINGS_PROP = "studio.dsl.customer-header.mappings";

    @BeforeEach
    void setUp() {
        // Env vars win over properties — a CI exporting STUDIO_DSL_CUSTOMER_HEADER_* would change
        // the effective config (same guard as CustomerHeaderInjectTest).
        Assumptions.assumeTrue(
                System.getenv("STUDIO_DSL_CUSTOMER_HEADER_ENABLED") == null
                        && System.getenv("STUDIO_DSL_CUSTOMER_HEADER_MAPPINGS") == null,
                "STUDIO_DSL_CUSTOMER_HEADER_* env set — config cases are property-driven, skipping");
        System.setProperty(ENABLED_PROP, "true");
        System.setProperty(MAPPINGS_PROP, "cust-userid=userId,cust-token=token");
        CustomerHeaderInject.reset();
        KnowledgeRequestContext.setHeaders(Map.of("cust-userid", "u1", "cust-token", "t1"));
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(ENABLED_PROP);
        System.clearProperty(MAPPINGS_PROP);
        KnowledgeRequestContext.clear();
        CustomerHeaderInject.reset();
    }

    @Test
    void applyToKb_mutatesLinkedHashMap() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        CustomerHeaderInject.applyToKb(headers);
        assertThat(headers).containsEntry("userId", "u1").containsEntry("token", "t1");
    }

    @Test
    void applyToKb_immutableMapOf_throwsIllegalState() {
        Map<String, String> headers = Map.of("Content-Type", "application/json");
        assertThatThrownBy(() -> CustomerHeaderInject.applyToKb(headers))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutable");
    }
}
