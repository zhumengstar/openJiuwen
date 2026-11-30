/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillSysOpAutoConfiguration;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.HubCapabilities;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/** Conditional Spring assembly and actual MVC mapping, with an in-process neutral adapter and no remote HTTP. */
@ExtendWith(OutputCaptureExtension.class)
class SkillSyncSpringManagementMatrixTest {
    private static final String PREFIX = "openjiuwen.service.middleware.skillhub";
    private static final String HEADER = "X-SkillHub-Admin-Token";

    @TempDir
    Path root;

    @Test
    void bothDefaultTogglesAreOffAndHaveNoManagementRoutesOrCatalogCalls() {
        var catalog = new EmptyCatalog();
        runner(catalog).run(context -> {
            assertDisabled(context, catalog);
            assertThat(context).doesNotHaveBean(SkillSyncConfigGuard.class);
        });
    }

    @Test
    void pollingWithHubDisabledWarnsAndStillHasNoRoutesOrCatalogCalls(CapturedOutput output) {
        var catalog = new EmptyCatalog();
        runner(catalog).withPropertyValues(PREFIX + ".enabled=false", PREFIX + ".sync.poll-enabled=true")
                .run(context -> {
                    assertDisabled(context, catalog);
                    assertThat(context).hasSingleBean(SkillSyncConfigGuard.class);
                });
        assertThat(output).contains("SkillHub polling ignored because skillhub.enabled is false");
    }

    @Test
    void pollingOffStartsOnceAndExposesAuthMvcReport() {
        assertEnabled(false);
    }

    @Test
    void pollingOnStartsOnceAndExposesAuthMvcReport() {
        assertEnabled(true);
    }

    @Test
    void blankAdminTokenDoesNotRegisterManagementRoutesEvenWithADecryptor() {
        var catalog = new EmptyCatalog();
        var decryptions = new AtomicInteger();
        enabledRunner(catalog).withPropertyValues(PREFIX + ".sync.encrypted-admin-token=  " + " ")
                .withBean(CredentialDecryptor.class, () -> ciphertext -> {
                    decryptions.incrementAndGet();
                    return "admin-plain";
                }).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SkillSyncService.class)
                            .doesNotHaveBean(SkillSyncController.class);
                    awaitStartup(context.getBean(SkillSyncService.class));
                    assertNoManagementRoutes(mvc(context));
                    assertThat(decryptions).hasValue(0);
                });
    }

    @Test
    void encryptedTokenWithoutDecryptorSkipsManagement() {
        var catalog = new EmptyCatalog();
        enabledRunner(catalog).withPropertyValues(PREFIX + ".sync.encrypted-admin-token=cipher-admin").run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SkillSyncService.class)
                            .doesNotHaveBean(SkillSyncController.class);
                    awaitStartup(context.getBean(SkillSyncService.class));
                    assertNoManagementRoutes(mvc(context));
                });
    }

    @Test
    void failedDecryptionFailsAssemblyWithoutLeakingCause(CapturedOutput output) {
        var catalog = new EmptyCatalog();
        enabledRunner(catalog).withPropertyValues(PREFIX + ".sync.encrypted-admin-token=cipher-admin")
                .withBean(CredentialDecryptor.class, () -> ciphertext -> {
                    throw new IllegalArgumentException("sensitive-decryptor-detail");
                }).run(context -> {
                    assertThat(context).hasFailed();
                    StringWriter detail = new StringWriter();
                    context.getStartupFailure().printStackTrace(new PrintWriter(detail));
                    assertThat(detail.toString()).contains("SkillHub credential decryption" + " failed")
                            .doesNotContain("sensitive-decryptor-detail");
                    assertThat(catalog.started).hasValue(0);
                    assertThat(catalog.fetched).hasValue(0);
                });
        assertThat(output).doesNotContain("sensitive-decryptor-detail");
    }

    @Test
    void blankDecryptionResultFailsAssemblyBeforeAdapterStartup() {
        var catalog = new EmptyCatalog();
        enabledRunner(catalog).withPropertyValues(PREFIX + ".sync.encrypted-admin-token=cipher-admin")
                .withBean(CredentialDecryptor.class, () -> ciphertext -> " ").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(catalog.started).hasValue(0);
                    assertThat(catalog.fetched).hasValue(0);
                });
    }

    private void assertEnabled(boolean polling) {
        var catalog = new EmptyCatalog();
        enabledRunner(catalog)
                .withPropertyValues(
                PREFIX + ".sync.poll-enabled=" + polling, PREFIX + ".sync.encrypted-admin-token=cipher-admin", PREFIX
                + ".encrypted-token=cipher-outbound").withBean(CredentialDecryptor.class, () -> ciphertext -> {
                    assertThat(ciphertext).isEqualTo("cipher-admin");
                    return "admin-plain";
                }).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SkillSyncService.class)
                            .hasSingleBean(SkillSyncScheduler.class).hasSingleBean(SkillSyncController.class);
                    var service = context.getBean(SkillSyncService.class);
                    awaitStartup(service);
                    assertThat(context.getBean(SkillSyncProperties.class).isPollEnabled()).isEqualTo(polling);
                    assertThat(catalog.started).hasValue(1);
                    assertThat(catalog.fetched).hasValue(1);
                    MockMvc mvc = mvc(context);
                    mvc.perform(get("/manage/skillhub/report")).andExpect(status().isUnauthorized());
                    mvc.perform(get("/manage/skillhub/report").header(HEADER, "cipher-admin"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(post("/manage/skillhub/sync").header(HEADER, "cipher-outbound"))
                            .andExpect(status().isUnauthorized());
                    mvc.perform(get("/manage/skillhub/report").header(HEADER, "admin-plain"))
                            .andExpect(status().isOk());
                    assertThat(catalog.fetched)
                            .as("authentication and report reads must not trigger" + " Hub" + " work").hasValue(1);
                });
        assertThat(catalog.stopped).hasValue(1);
    }

    private WebApplicationContextRunner enabledRunner(EmptyCatalog catalog) {
        return runner(catalog).withPropertyValues(PREFIX + ".enabled=true");
    }

    private WebApplicationContextRunner runner(EmptyCatalog catalog) {
        return new WebApplicationContextRunner()
                .withConfiguration(
                AutoConfigurations.of(
                SkillHubMiddlewareAutoConfiguration.class, SkillSyncAutoConfiguration.class,
                SkillSysOpAutoConfiguration.class, SkillSyncConfigGuard.class,
                SkillSyncManagementAutoConfiguration.class)).withUserConfiguration(MvcConfiguration.class)
                .withPropertyValues(
                PREFIX + ".type=matrix-fixture", PREFIX + ".local-dir=" + root, PREFIX
                + ".sync.poll-initial-delay=1h", PREFIX + ".sync.poll-interval=1h", PREFIX + ".sync.poll-jitter=0")
                .withBean(SkillHubCatalogProvider.class, () -> catalog);
    }

    private static void assertDisabled(AssertableWebApplicationContext context, EmptyCatalog catalog) throws Exception {
        assertThat(context).hasNotFailed().doesNotHaveBean(SkillSyncService.class)
                .doesNotHaveBean(SkillSyncScheduler.class).doesNotHaveBean(SkillSyncController.class)
                .doesNotHaveBean(SkillManifestStore.class);
        assertNoManagementRoutes(mvc(context));
        assertThat(catalog.started).hasValue(0);
        assertThat(catalog.fetched).hasValue(0);
    }

    private static MockMvc mvc(AssertableWebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context.getSourceApplicationContext()).build();
    }

    private static void assertNoManagementRoutes(MockMvc mvc) throws Exception {
        mvc.perform(get("/manage/skillhub/report").header(HEADER, "admin-plain")).andExpect(status().isNotFound());
        mvc.perform(post("/manage/skillhub/sync").header(HEADER, "admin-plain")).andExpect(status().isNotFound());
    }

    private static void awaitStartup(SkillSyncService service) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (service.report().lastCompleted() == null && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        assertThat(service.report().lastCompleted()).isNotNull();
        assertThat(service.report().lastCompleted().result()).isEqualTo("SUCCESS");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class MvcConfiguration {
    }

    private static final class EmptyCatalog implements SkillHubCatalogProvider {
        private final AtomicInteger started = new AtomicInteger();
        private final AtomicInteger stopped = new AtomicInteger();
        private final AtomicInteger fetched = new AtomicInteger();

        @Override
        public void start(SkillHubAdapterContext context) {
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
            throw new AssertionError("empty catalog must not resolve a package");
        }

        @Override
        public SkillDownloadResult download(SkillPackageCandidate candidate, Path stagingDir) {
            throw new AssertionError("empty catalog must not download a package");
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
