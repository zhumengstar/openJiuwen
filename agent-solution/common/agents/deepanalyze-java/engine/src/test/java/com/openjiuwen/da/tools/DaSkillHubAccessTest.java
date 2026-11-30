/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubRuntimeAccess;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 技能中心访问面解析：ext 运行期访问组件在场时包装成 SPI 视图交给两件工具（检索、下载带校验），
 * 生命周期仍归组件；组件缺席且无 ServiceLoader 注册时为 null（两件报未配置）。
 */
class DaSkillHubAccessTest {
    private final RecordingProvider provider = new RecordingProvider();

    private SkillHubRuntimeAccess startedAccess() {
        SkillHubRuntimeAccess access = new SkillHubRuntimeAccess(provider, new SkillHubConfig(), "");
        access.start();
        return access;
    }

    @Test
    void resolveWrapsRuntimeAccessAndDelegates() {
        SkillHubRuntimeProvider view = DaSkillHubAccess.resolve(startedAccess());

        assertThat(view.search("pdf")).extracting(SkillHubSearchResult::assetId).containsExactly("0cc8");
        assertThat(view.download("0cc8")).isEqualTo(Path.of("hub", "0cc8", "pdf-structured-extract"));
        assertThat(provider.calls).containsExactly("start", "search:pdf", "download:0cc8", "verify");
    }

    @Test
    void viewDownloadRejectsPackageThatFailsVerify() {
        provider.verifyResult = false;
        SkillHubRuntimeProvider view = DaSkillHubAccess.resolve(startedAccess());

        assertThatThrownBy(() -> view.download("0cc8")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("CHECKSUM_MISMATCH");
    }

    @Test
    void viewLeavesLifecycleToTheComponent() {
        SkillHubRuntimeAccess access = startedAccess();
        SkillHubRuntimeProvider view = DaSkillHubAccess.resolve(access);

        view.start(new SkillHubConfig(), "");
        view.stop();

        assertThat(access.isStarted()).isTrue();
        assertThat(provider.calls).containsExactly("start");
        assertThatThrownBy(() -> view.download(new SkillHubConfig(), "")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("UNSUPPORTED");
    }

    @Test
    void resolveWithoutComponentOrServiceLoaderIsNull() {
        assertThat(DaSkillHubAccess.resolve(null)).isNull();
    }

    /**
     * 记录调用顺序的桩 Provider。
     */
    private static final class RecordingProvider implements SkillHubRuntimeProvider {
        private final List<String> calls = new ArrayList<>();

        private boolean verifyResult = true;

        @Override
        public List<SkillHubSearchResult> search(final String keyword) {
            calls.add("search:" + keyword);
            return List.of(new SkillHubSearchResult("0cc8", "pdf-structured-extract", "1.0.0", "PDF"));
        }

        @Override
        public Path download(final String skillId) {
            calls.add("download:" + skillId);
            return Path.of("hub", skillId, "pdf-structured-extract");
        }

        @Override
        public void start(final SkillHubConfig config, final String decryptedToken) {
            calls.add("start");
        }

        @Override
        public boolean download(final SkillHubConfig config, final String decryptedToken) {
            calls.add("batch");
            return true;
        }

        @Override
        public boolean verify(final Path skillPath) {
            calls.add("verify");
            return verifyResult;
        }

        @Override
        public void stop() {
            calls.add("stop");
        }
    }
}
