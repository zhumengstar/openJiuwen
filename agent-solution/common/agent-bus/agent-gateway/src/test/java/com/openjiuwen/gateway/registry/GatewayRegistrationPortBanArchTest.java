/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.registry;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * FEAT-048 v2: agent-gateway must not depend on any registry artifact — the
 * routing client ({@code HttpRdcRouteClient}) owns its RDC unified API v2 HTTP
 * calls outright, so neither the SPI nor an implementation may appear on the
 * classpath (decision D2 — independently deployable, no in-process registry
 * coupling; the Nacos SDK is likewise banned).
 *
 * @since 2026-09-17
 */
@AnalyzeClasses(packages = "com.openjiuwen.gateway",
        importOptions = ImportOption.DoNotIncludeTests.class)
class GatewayRegistrationPortBanArchTest {
    /**
     * Ban any dependency on the registry family (SPI, rdc, nacos) under
     * {@code com.openjiuwen.gateway}: the gateway reaches RDC only over its own
     * V2 HTTP client.
     */
    @ArchTest
    static final ArchRule GATEWAY_MUST_NOT_DEPEND_ON_REGISTRY = noClasses()
            .that().resideInAPackage("com.openjiuwen.gateway..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("com.openjiuwen.agent.registry..", "com.alibaba.nacos..");
}
