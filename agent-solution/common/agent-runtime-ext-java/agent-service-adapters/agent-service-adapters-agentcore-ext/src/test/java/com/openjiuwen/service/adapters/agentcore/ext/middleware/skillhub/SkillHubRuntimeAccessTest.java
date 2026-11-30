/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SkillHubRuntimeAccess 单测：search/download/verify 委托、无启动期整批拉取生命周期、
 * 未启动报错、校验失败分类。
 *
 * @since 2026-09-16
 */
class SkillHubRuntimeAccessTest {
    private final FakeRuntimeProvider provider = new FakeRuntimeProvider();
    private final SkillHubConfig config = buildConfig();

    @Test
    void startThenSearchDownloadVerify_delegatesToProvider() {
        // Given
        SkillHubRuntimeAccess access = new SkillHubRuntimeAccess(provider, config, "token");
        // When
        access.start();
        List<SkillHubSearchResult> results = access.search("doc");
        Path downloaded = access.download("skill-1");
        boolean verified = access.verify(downloaded);
        // Then：委托到位且只启动 provider、不触发整批下载
        assertThat(provider.startCount).isEqualTo(1);
        assertThat(provider.batchDownloadCount).isZero();
        assertThat(results).hasSize(1);
        assertThat(downloaded).isEqualTo(Path.of("build/skills/skill-1"));
        assertThat(verified).isTrue();
        assertThat(access.isStarted()).isTrue();
    }

    @Test
    void methodsBeforeStart_throwIllegalStateException() {
        // Given
        SkillHubRuntimeAccess access = new SkillHubRuntimeAccess(provider, config, "token");
        // When / Then
        assertThatThrownBy(() -> access.search("x")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not started");
        assertThatThrownBy(() -> access.download("x")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not started");
        assertThatThrownBy(() -> access.verify(Path.of("x"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not started");
    }

    @Test
    void download_verifyFails_throwsChecksumMismatch() {
        // Given
        provider.verifyResult = false;
        SkillHubRuntimeAccess access = new SkillHubRuntimeAccess(provider, config, "token");
        access.start();
        // When / Then
        assertThatThrownBy(() -> access.download("skill-1")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("CHECKSUM_MISMATCH");
    }

    @Test
    void startTwice_thenCloseTwice_lifecycleIdempotent() {
        // Given
        SkillHubRuntimeAccess access = new SkillHubRuntimeAccess(provider, config, "token");
        // When
        access.start();
        access.start();
        access.close();
        access.close();
        // Then
        assertThat(provider.startCount).isEqualTo(1);
        assertThat(provider.stopCount).isEqualTo(1);
        assertThat(access.isStarted()).isFalse();
    }

    @Test
    void constructWithNonRuntimeProvider_throwsIllegalStateException() {
        // Given：只实现启动期方法面的 provider
        SkillHubProvider startupOnly = new StartupOnlyProvider();
        // When / Then
        assertThatThrownBy(() -> new SkillHubRuntimeAccess(startupOnly, config, "token"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("SkillHubRuntimeProvider");
    }

    @Test
    void independentProviderReceivesTheCallerConfigUnchanged() {
        try (var access = new SkillHubRuntimeAccess(provider, config, "token")) {
            access.start();
            assertThat(provider.startedConfig).isSameAs(config);
            assertThat(provider.startedConfig.getLocalDir()).isEqualTo("build/skills");
            assertThat(provider.batchDownloadCount).isZero();
        }
    }

    @Test
    void sourcingNotSerialisedButCloseWaitsForUsers() throws Exception {
        var access = new SkillHubRuntimeAccess(provider, config, "token");
        access.start();
        try {
            var first = access.source("skill-1", null);
            assertThat(first.path()).isEqualTo(Path.of("build/skills/skill-1"));
            // Independent mode keeps the pre-FEAT-072 contract: no per-asset lock, so a second
            // lease is granted immediately instead of waiting for the first one to close.
            try (var second = access.source("skill-1", null)) {
                assertThat(second.path()).isEqualTo(first.path());
            }
            assertThat(provider.singleDownloads.get()).isEqualTo(2);
            access.close();
            assertThat(provider.stopCount).isZero();
            first.close();
            first.close();
            assertThat(provider.stopCount).isEqualTo(1);
        } finally {
            access.close();
        }
    }

    private static SkillHubConfig buildConfig() {
        SkillHubConfig config = new SkillHubConfig();
        config.setEndpoint("https://skillhub.example.com");
        config.setLocalDir("build/skills");
        return config;
    }

    /**
     * 假运行期 Provider：记录调用、可编程 verify 结果。
     */
    private static final class FakeRuntimeProvider implements SkillHubRuntimeProvider {
        private int startCount;
        private int stopCount;
        private int batchDownloadCount;
        private boolean verifyResult = true;
        private SkillHubConfig startedConfig;
        private final AtomicInteger singleDownloads = new AtomicInteger();

        @Override
        public void start(SkillHubConfig config, String decryptedToken) {
            startCount++;
            startedConfig = config;
        }

        @Override
        public boolean download(SkillHubConfig config, String decryptedToken) {
            batchDownloadCount++;
            return true;
        }

        @Override
        public boolean verify(Path skillPath) {
            return verifyResult;
        }

        @Override
        public void stop() {
            stopCount++;
        }

        @Override
        public List<SkillHubSearchResult> search(String keyword) {
            List<SkillHubSearchResult> results = new ArrayList<>();
            results.add(new SkillHubSearchResult("skill-1", "doc-skill", "1.0.0", "desc"));
            return results;
        }

        @Override
        public Path download(String skillId) {
            singleDownloads.incrementAndGet();
            return Path.of("build/skills/" + skillId);
        }
    }

    /**
     * 只实现启动期方法面的 Provider（用于构造拒绝路径）。
     */
    private static final class StartupOnlyProvider implements SkillHubProvider {
        @Override
        public void start(SkillHubConfig config, String decryptedToken) {
        }

        @Override
        public boolean download(SkillHubConfig config, String decryptedToken) {
            return true;
        }

        @Override
        public boolean verify(Path skillPath) {
            return true;
        }

        @Override
        public void stop() {
        }
    }
}
