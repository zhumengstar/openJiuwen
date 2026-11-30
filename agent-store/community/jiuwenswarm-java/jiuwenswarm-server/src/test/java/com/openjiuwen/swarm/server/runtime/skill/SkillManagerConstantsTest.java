/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SkillManagerConstants}.
 */
class SkillManagerConstantsTest {

    @Test
    @DisplayName("FREE_SEARCH_SSL_VERIFY_ENV matches the Python env-var name")
    void freeSearchSslVerifyEnv() {
        assertThat(SkillManagerConstants.FREE_SEARCH_SSL_VERIFY_ENV)
                .isEqualTo("FREE_SEARCH_SSL_VERIFY");
    }

    @Test
    @DisplayName("SKILLNET_PROXY_ENV_KEYS contains both upper and lower case")
    void skillnetProxyEnvKeys() {
        assertThat(SkillManagerConstants.SKILLNET_PROXY_ENV_KEYS)
                .containsExactly("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
                        "http_proxy", "https_proxy", "all_proxy");
    }

    @Test
    @DisplayName("SKILLNET_NO_PROXY_ENV_KEYS has both casings")
    void skillnetNoProxyEnvKeys() {
        assertThat(SkillManagerConstants.SKILLNET_NO_PROXY_ENV_KEYS)
                .containsExactly("NO_PROXY", "no_proxy");
    }

    @Test
    @DisplayName("FREE_SEARCH_DEFAULT_NO_PROXY starts with loopback and ends with wildcards")
    void freeSearchDefaultNoProxy() {
        String s = SkillManagerConstants.FREE_SEARCH_DEFAULT_NO_PROXY;
        assertThat(s).startsWith("127.0.0.1,.huawei.com");
        assertThat(s).endsWith(".myhuaweicloud.com");
    }

    @Test
    @DisplayName("TEAM_SKILLS_HUB_BASE_URL_DEFAULT matches the Python default")
    void teamSkillsHubBaseUrlDefault() {
        assertThat(SkillManagerConstants.TEAM_SKILLS_HUB_BASE_URL_DEFAULT)
                .isEqualTo("https://teamskills.openjiuwen.com");
    }

    @Test
    @DisplayName("TEAM_SKILLS_HUB_DEFAULT_ALLOWED_DOWNLOAD_HOSTS has three entries")
    void teamSkillsHubAllowedHosts() {
        assertThat(SkillManagerConstants.TEAM_SKILLS_HUB_DEFAULT_ALLOWED_DOWNLOAD_HOSTS)
                .hasSize(3)
                .contains("openjiuwen-market.obs.*.myhuaweicloud.com")
                .contains("127.0.0.1")
                .contains("localhost");
    }

    @Test
    @DisplayName("IMPORT_LOCAL_REMOTE_TIMEOUT default is 60 seconds")
    void importLocalRemoteTimeout() {
        assertThat(SkillManagerConstants.IMPORT_LOCAL_REMOTE_TIMEOUT).isEqualTo(60.0);
    }

    @Test
    @DisplayName("IMPORT_LOCAL_DEFAULT_ALLOWED_DOWNLOAD_HOSTS has one entry")
    void importLocalDefaultAllowedHosts() {
        assertThat(SkillManagerConstants.IMPORT_LOCAL_DEFAULT_ALLOWED_DOWNLOAD_HOSTS)
                .containsExactly("*.obs.*.myhuaweicloud.com");
    }

    @Test
    @DisplayName("IMPORT_LOCAL_FORBIDDEN_DIRS_ENV matches the Python env-var name")
    void importLocalForbiddenDirsEnv() {
        assertThat(SkillManagerConstants.IMPORT_LOCAL_FORBIDDEN_DIRS_ENV)
                .isEqualTo("IMPORT_LOCAL_FORBIDDEN_DIRS");
    }

    @Test
    @DisplayName("ONLINE_SEARCH_RRF_K is 60")
    void onlineSearchRrfK() {
        assertThat(SkillManagerConstants.ONLINE_SEARCH_RRF_K).isEqualTo(60);
    }

    @Test
    @DisplayName("ONLINE_SEARCH_SOURCE_ORDER orders skillnet before clawhub")
    void onlineSearchSourceOrder() {
        assertThat(SkillManagerConstants.ONLINE_SEARCH_SOURCE_ORDER)
                .containsEntry("skillnet", 0)
                .containsEntry("clawhub", 1);
    }
}
