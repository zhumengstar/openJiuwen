/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.SkillNetExceptions.SkillNetEmptyDownloadError;
import com.openjiuwen.swarm.server.runtime.skill.SkillNetExceptions.SkillNetInstallError;

/**
 * Tests for the migrated exception + mapping portion of
 * {@code skill_manager.py}.
 */
class SkillNetExceptionsTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void downloadTimeoutDefaultIs60() {
            assertThat(SkillNetExceptions.SKILLNET_DOWNLOAD_TIMEOUT).isEqualTo(60);
        }

        @Test
        void retryCountDefaultIs3() {
            assertThat(SkillNetExceptions.SKILLNET_MAX_RETRIES).isEqualTo(3);
        }

        @Test
        void proxyEnvKeysCoverBothCases() {
            assertThat(SkillNetExceptions.SKILLNET_PROXY_ENV_KEYS)
                    .contains("HTTP_PROXY", "HTTPS_PROXY", "http_proxy");
        }

        @Test
        void emptyDownloadDetailKeyMatchesPython() {
            assertThat(SkillNetExceptions.EMPTY_DOWNLOAD_DETAIL_KEY)
                    .isEqualTo("skills.skillNet.errors.emptyDownloadResult");
        }
    }

    @Nested
    @DisplayName("SkillNetEmptyDownloadError")
    class EmptyDownload {

        @Test
        void noArgConstructorUsesDefaultMessage() {
            SkillNetEmptyDownloadError e = new SkillNetEmptyDownloadError();
            assertThat(e.getMessage()).isEqualTo("empty download path");
            assertThat(e.getGithubContext()).isEmpty();
        }

        @Test
        void argConstructorTrimsContext() {
            SkillNetEmptyDownloadError e = new SkillNetEmptyDownloadError("  abc  ");
            assertThat(e.getGithubContext()).isEqualTo("abc");
            assertThat(e.getMessage()).isEqualTo("abc");
        }

        @Test
        void nullContextIsTreatedAsEmpty() {
            SkillNetEmptyDownloadError e = new SkillNetEmptyDownloadError(null);
            assertThat(e.getGithubContext()).isEmpty();
        }

        @Test
        void detailParamsContainHint() {
            SkillNetEmptyDownloadError e = new SkillNetEmptyDownloadError("hello world");
            assertThat(e.getDetailParams()).containsKey("hint");
            assertThat((String) e.getDetailParams().get("hint"))
                    .contains("hello world");
        }
    }

    @Nested
    @DisplayName("SkillNetInstallError")
    class InstallError {

        @Test
        void singleArgConstructorUsesKeyAsMessage() {
            SkillNetInstallError e = new SkillNetInstallError("skills.skillNet.errors.x");
            assertThat(e.getMessage()).isEqualTo("skills.skillNet.errors.x");
            assertThat(e.getDetailKey()).isEqualTo("skills.skillNet.errors.x");
            assertThat(e.getDetail()).isEmpty();
            assertThat(e.getDetailParams()).isEmpty();
        }

        @Test
        void twoArgConstructorSeparatesKeyAndDetail() {
            SkillNetInstallError e = new SkillNetInstallError("k", "boom");
            assertThat(e.getDetailKey()).isEqualTo("k");
            assertThat(e.getDetail()).isEqualTo("boom");
            assertThat(e.getMessage()).isEqualTo("boom");
        }

        @Test
        void threeArgConstructorRetainsParams() {
            java.util.Map<String, Object> params = java.util.Map.of("hint", "see logs");
            SkillNetInstallError e = new SkillNetInstallError("k", "boom", params);
            assertThat(e.getDetailParams()).containsEntry("hint", "see logs");
        }

        @Test
        void nullDetailParamsBecomesEmpty() {
            SkillNetInstallError e = new SkillNetInstallError("k", "boom", null);
            assertThat(e.getDetailParams()).isEmpty();
        }
    }

    @Nested
    @DisplayName("mapGithubApiError")
    class MapError {

        @Test
        void status404MapsToNotFound() {
            FakeGithubApiError exc = new FakeGithubApiError(404, "not found");
            SkillNetInstallError e = SkillNetExceptions.mapGithubApiError(exc);
            assertThat(e.getDetailKey())
                    .isEqualTo(SkillNetExceptions.GITHUB_NOT_FOUND_DETAIL_KEY);
            assertThat(e.getDetail()).contains("not found");
        }

        @Test
        void status403MapsToForbidden() {
            SkillNetInstallError e = SkillNetExceptions.mapGithubApiError(
                    new FakeGithubApiError(403, "rate limit"));
            assertThat(e.getDetailKey())
                    .isEqualTo(SkillNetExceptions.GITHUB_FORBIDDEN_DETAIL_KEY);
        }

        @Test
        void otherStatusMapsToGithubOther() {
            SkillNetInstallError e = SkillNetExceptions.mapGithubApiError(
                    new FakeGithubApiError(500, "boom"));
            assertThat(e.getDetailKey())
                    .isEqualTo(SkillNetExceptions.GITHUB_OTHER_ERROR_DETAIL_KEY);
        }

        @Test
        void exceptionWithoutStatusCodeMapsToGithubOther() {
            SkillNetInstallError e = SkillNetExceptions.mapGithubApiError(
                    new RuntimeException("plain"));
            assertThat(e.getDetailKey())
                    .isEqualTo(SkillNetExceptions.GITHUB_OTHER_ERROR_DETAIL_KEY);
        }

        @Test
        void nullExceptionProducesGithubOther() {
            SkillNetInstallError e = SkillNetExceptions.mapGithubApiError(null);
            assertThat(e.getDetailKey())
                    .isEqualTo(SkillNetExceptions.GITHUB_OTHER_ERROR_DETAIL_KEY);
            assertThat(e.getDetail()).isEmpty();
        }
    }

    /** Minimal stand-in for a GitHub-API exception that exposes a status_code attr. */
    private static final class FakeGithubApiError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int statusCode;
        FakeGithubApiError(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
        public int getStatusCode() { return statusCode; }
    }
}
