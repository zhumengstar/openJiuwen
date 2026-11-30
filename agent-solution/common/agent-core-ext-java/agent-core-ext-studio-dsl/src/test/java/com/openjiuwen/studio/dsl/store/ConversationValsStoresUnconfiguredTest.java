/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.config.StudioFakeRedisClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Unconfigured Redis must not self-connect; require install or setDefault (Python + FEAT-003).
 *
 * @since 0.1.2
 */
class ConversationValsStoresUnconfiguredTest {
    @BeforeEach
    void setUp() {
        StudioDslRedisAccess.uninstall();
        ConversationValsStores.setDefault(null);
        ConversationValsStores.memoryStore().clear();
    }

    @AfterEach
    void tearDown() {
        StudioDslRedisAccess.uninstall();
        ConversationValsStores.setDefault(null);
        ConversationValsStores.memoryStore().clear();
    }

    @Test
    void uninstalledWithoutOverrideFailsFast() {
        assertThatThrownBy(ConversationValsStores::get)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STUDIO-DSL-REDIS-CLIENT-UNAVAILABLE");
    }

    @Test
    void installedFakeRoundTripsSessionVals() {
        StudioFakeRedisClient fake = new StudioFakeRedisClient();
        StudioDslRedisAccess.install(fake);

        ConversationValsStore store = ConversationValsStores.get();
        String key = "global.vals.wf-repro.conv-1";
        store.setMap(key, Map.of("gvar", "D1"), 3600);
        assertThat(store.getMap(key)).containsEntry("gvar", "D1");
        assertThat(fake.get(key)).isNotNull();
    }

    @Test
    void setDefaultMemoryBypassesRequire() {
        ConversationValsStores.setDefault(ConversationValsStores.memoryStore());
        ConversationValsStore store = ConversationValsStores.get();
        assertThat(store).isSameAs(ConversationValsStores.memoryStore());
        store.setMap("k", Map.of("a", 1), 60);
        assertThat(store.getMap("k")).containsEntry("a", 1);
    }
}
