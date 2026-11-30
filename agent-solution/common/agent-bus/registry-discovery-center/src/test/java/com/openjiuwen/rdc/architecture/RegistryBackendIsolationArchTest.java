/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import org.junit.jupiter.api.Test;

/**
 * Unified API v2 layer-isolation harness (FEAT-048 L2 §4.3): the API layer
 * and the core facade/SPI never see the backend adapters, the store, or raw
 * JDBC; backend adapters never depend on the API layer; the config
 * composition root is the only place that may see both sides.
 *
 * @since 0.1.0 (2026)
 */
class RegistryBackendIsolationArchTest {
    private static final JavaClasses RUNTIME = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.openjiuwen.rdc");

    @Test
    void api_and_core_never_depend_on_backend_adapters_or_the_store() {
        noClasses().that().resideInAnyPackage("com.openjiuwen.rdc.api.v2..", "com.openjiuwen.rdc.core..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.openjiuwen.rdc.backend..", "com.openjiuwen.rdc.repository..")
                .because("the unified face must stay backend-agnostic (FEAT-048 L2 §4.3).")
                .check(RUNTIME);
    }

    @Test
    void api_and_core_stay_free_of_raw_persistence_technologies() {
        noClasses().that().resideInAnyPackage("com.openjiuwen.rdc.api.v2..", "com.openjiuwen.rdc.core..")
                .should().dependOnClassesThat().resideInAnyPackage("java.sql..", "javax.sql..",
                        "org.springframework.jdbc..")
                .because("persistence technologies live in repository.. / backend adapters only.")
                .check(RUNTIME);
    }

    @Test
    void backend_adapters_never_depend_on_the_api_layer() {
        noClasses().that().resideInAPackage("com.openjiuwen.rdc.backend..")
                .should().dependOnClassesThat().resideInAPackage("com.openjiuwen.rdc.api.v2..")
                .because("the dependency direction is api → core ← backend (FEAT-048 L2 §4.3).")
                .check(RUNTIME);
    }
}
