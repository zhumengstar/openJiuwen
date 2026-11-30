/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillSysOpAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillHubLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncScheduler;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;
import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.HubCapabilities;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/** Proves that a new adapter starts without either legacy SPI or openjiuwen connection settings. */
class SkillHubCatalogAssemblyTest {
    private static final String PREFIX = "openjiuwen.service.middleware.skillhub";

    @TempDir
    Path root;

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(
                AutoConfigurations.of(
                SkillHubMiddlewareAutoConfiguration.class, SkillSyncAutoConfiguration.class,
                SkillSysOpAutoConfiguration.class))
                .withPropertyValues(
                PREFIX + ".enabled=true", PREFIX + ".type=contract-test", PREFIX + ".local-dir=" + root);
    }

    @Test
    void neutralAdapterNeedsOnlyItsOwnNewSpiAndHasOneLifecycleOwner() {
        TestCatalog catalog = new TestCatalog();
        runner().withBean("neutralCatalog", SkillHubCatalogProvider.class, () -> catalog).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SkillHubCatalogProvider.class);
                    assertThat(context).doesNotHaveBean(SkillHubProvider.class)
                            .doesNotHaveBean(SkillHubRuntimeProvider.class)
                            .doesNotHaveBean(OpenJiuwenSkillHubProvider.class);
                    assertThat(context.getBean(SkillHubMiddlewareProperties.class).getEndpoint()).isEmpty();
                    assertThat(catalog.started).hasValue(1);
                    assertThat(SkillDirectoryBridge.snapshot())
                            .contains(root.resolve(".skillhub/active").toAbsolutePath().normalize().toString());
                    var lifecycle = context.getBean(SkillHubLifecycleCoordinator.class);
                    lifecycle.start();
                    lifecycle.start();
                    awaitCompleted(context.getBean(SkillSyncService.class));
                    assertThat(catalog.started).hasValue(1);
                    assertThat(catalog.fetched).hasValue(1);
                    assertThat(catalog.context.type()).isEqualTo("contract-test");
                    assertThat(catalog.context.localDir()).isEqualTo(root.toAbsolutePath().normalize());
                    assertThat(context.getBean(SkillSyncService.class).report().lastCompleted().result())
                            .isEqualTo("SUCCESS");
                });
        assertThat(catalog.stopped).hasValue(1);
    }

    @Test
    void lifecycleBeanFactoryDoesNotPerformInitializationOrNetworkIo() {
        var store = mock(SkillManifestStore.class);
        var service = mock(SkillSyncService.class);
        var scheduler = mock(SkillSyncScheduler.class);
        var catalog = new TestCatalog();
        var properties = new SkillHubMiddlewareProperties();
        properties.setType("contract-test");
        properties.setLocalDir(root.toString());

        var lifecycle = new SkillSyncAutoConfiguration()
                .skillHubLifecycleCoordinator(store, catalog, service, scheduler, properties);

        assertThat(lifecycle).isNotNull();
        assertThat(catalog.started).hasValue(0);
        assertThat(catalog.fetched).hasValue(0);
        verifyNoInteractions(store, service, scheduler);
    }

    @Test
    void duplicateCatalogRegistrationsFailInsteadOfChoosingOne() {
        runner().withBean("firstCatalog", SkillHubCatalogProvider.class, TestCatalog::new)
                .withBean("secondCatalog", SkillHubCatalogProvider.class, TestCatalog::new)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void configuredTypeWithoutCatalogFailsWithoutFallback() {
        runner().run(context -> assertThat(context).hasFailed());
    }

    @Test
    void unsupportedTypeFailsWithConfigurationDiagnostic() {
        runner().withPropertyValues(PREFIX + ".type=mock-x").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasRootCauseMessage(
                    "SkillHub type 'mock-x' has no catalog provider; supported types: [openjiuwen]"
                            + " or provide a SkillHubCatalogProvider bean");
        });
    }

    @Test
    void synchronizationAndRuntimeAccessShareNeutralPublishedCache() {
        TestCatalog catalog = new TestCatalog();
        runner().withConfiguration(AutoConfigurations.of(SkillHubRuntimeAccessAutoConfiguration.class))
                .withPropertyValues(PREFIX + ".runtime-access.enabled=true")
                .withBean("neutralCatalog", SkillHubCatalogProvider.class, () -> catalog).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SkillHubRuntimeAccess.class);
                    awaitCompleted(context.getBean(SkillSyncService.class));
                    assertThat(context.getBean(SkillHubRuntimeAccess.class).search("")).isEmpty();
                    assertThat(catalog.started).hasValue(1);
                    assertThat(catalog.fetched).hasValue(1);
                    assertThat(context).doesNotHaveBean(OpenJiuwenSkillHubProvider.class);
                });
        assertThat(catalog.stopped).hasValue(1);
    }

    @Test
    void defaultOpenJiuwenAndRuntimeAccessAssembleCleanly() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/api/v1/plugins", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"code\":200,\"data\":{\"items\":[],\"total\":0,\"page\":1,\"page_size\":200}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        hub.start();
        try {
            runner().withConfiguration(AutoConfigurations.of(SkillHubRuntimeAccessAutoConfiguration.class))
                    .withPropertyValues(
                    PREFIX + ".type=openjiuwen", PREFIX + ".runtime-access.enabled=true", PREFIX
                    + ".endpoint=http://127.0.0.1:" + hub.getAddress().getPort()).run(context -> {
                        assertThat(context).hasNotFailed().hasSingleBean(OpenJiuwenSkillHubProvider.class)
                                .hasSingleBean(SkillHubRuntimeAccess.class)
                                .hasSingleBean(SkillHubCatalogProvider.class);
                        awaitCompleted(context.getBean(SkillSyncService.class));
                        assertThat(context.getBean(SkillSyncService.class).report().lastCompleted().result())
                                .isEqualTo("SUCCESS");
                        assertThat(context.getBean(SkillHubRuntimeAccess.class).search("")).isEmpty();
                        assertThat(requests).hasValue(1);
                    });
        } finally {
            hub.stop(0);
        }
    }

    private static void awaitCompleted(SkillSyncService service) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (service.report().lastCompleted() == null && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        assertThat(service.report().lastCompleted()).isNotNull();
    }

    private static final class TestCatalog implements SkillHubCatalogProvider {
        private final AtomicInteger started = new AtomicInteger();
        private final AtomicInteger stopped = new AtomicInteger();
        private final AtomicInteger fetched = new AtomicInteger();
        private SkillHubAdapterContext context;

        @Override
        public void start(SkillHubAdapterContext value) {
            context = value;
            started.incrementAndGet();
        }

        @Override
        public CatalogSnapshot fetchCatalog() {
            fetched.incrementAndGet();
            return new CatalogSnapshot(
                    List.of(), CatalogSnapshot.Consistency.OBSERVED, null,
                    new CatalogSnapshot.Validation(1, 0, 0, true));
        }

        @Override
        public SkillPackageCandidate fetchPackageMetadata(String id, String version) {
            throw new AssertionError("empty catalog must not resolve packages");
        }

        @Override
        public SkillDownloadResult download(SkillPackageCandidate candidate, Path stagingDir) {
            throw new AssertionError("empty catalog must not download packages");
        }

        @Override
        public void releaseCandidate(SkillPackageCandidate candidate) {
        }

        @Override
        public void verify(SkillDownloadResult result) {
        }

        @Override
        public HubCapabilities capabilities() {
            return new HubCapabilities(true, false, false, false, false);
        }

        @Override
        public void stop() {
            stopped.incrementAndGet();
        }
    }
}
