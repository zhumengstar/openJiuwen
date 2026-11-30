/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.host;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.swarm.plugin.spi.ModelService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PluginServiceRegistryTest {

    @AfterEach
    void clearRegistry() {
        ModelServiceRegistry.clear();
    }

    @Test
    void installAndClearRoundTripsCurrent() {
        ModelService service = new StubModelService();
        ModelServiceRegistry.install(service);
        assertThat(ModelServiceRegistry.current()).contains(service);
        ModelServiceRegistry.clear();
        assertThat(ModelServiceRegistry.current()).isEmpty();
    }

    @Test
    void installReplacesPrevious() {
        ModelServiceRegistry.install(new StubModelService());
        ModelService second = new StubModelService();
        ModelServiceRegistry.install(second);
        assertThat(ModelServiceRegistry.current()).contains(second);
    }

    private static final class StubModelService implements ModelService {
        @Override
        public boolean isConfigured() {
            return false;
        }

        @Override
        public Model build(com.openjiuwen.service.app.config.llm.ResolvedLlmConfig config) {
            throw new UnsupportedOperationException("not used in this test");
        }

        @Override
        public Collection<String> availableProviders() {
            return List.of();
        }
    }
}