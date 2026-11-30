/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.config;

import com.openjiuwen.studio.dsl.kb.KnowledgeRetrievalCacheStore;
import com.openjiuwen.studio.dsl.questioner.QuestionerTraceStore;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Auto-installs {@link StudioFakeRedisClient} for studio-dsl unit tests (JUnit autodetection).
 *
 * <p>Production code still requires host {@link StudioDslRedisAccess#install}; tests that need
 * "uninstalled" semantics must call {@link StudioDslRedisAccess#uninstall()} in {@code @BeforeEach}
 * (runs after this extension).
 *
 * @since 0.1.2
 */
public final class StudioDslRedisTestExtension implements BeforeEachCallback, AfterEachCallback {
    @Override
    public void beforeEach(ExtensionContext context) {
        StudioDslRedisAccess.install(new StudioFakeRedisClient());
    }

    @Override
    public void afterEach(ExtensionContext context) {
        ConversationValsStores.setDefault(null);
        ConversationValsStores.memoryStore().clear();
        QuestionerTraceStore.clearMemory();
        KnowledgeRetrievalCacheStore.clearMemory();
        StudioDslRedisAccess.uninstall();
    }
}
