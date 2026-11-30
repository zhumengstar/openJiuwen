/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.app.hosting.HostedIngressResolver.SelectionException;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 阶段二缺口 P2-9: runtime 未就绪（ER-8，可选增强）.
 *
 * <p>验证 HostedRuntimeCatalog 在 publish() 调用前（runtime 未就绪状态），
 * 所有读取操作均抛出 {@link SelectionException}（503, AGENT_NOT_READY）。</p>
 *
 * <p>对应验收项：ER-8 runtime 托管未就绪 / P2-9 runtime 未就绪启动失败提示。</p>
 */
@DisplayName("P2-9: runtime 未就绪 — HostedRuntimeCatalog publish 前抛 503 AGENT_NOT_READY")
class RuntimeNotReadyTest {
    @Test
    @DisplayName("resolve(null) 在未 publish 时抛 503 AGENT_NOT_READY")
    void resolveDefaultBeforePublish_throws503() {
        HostedRuntimeCatalog catalog = createUnpublishedCatalog();
        assertThatThrownBy(() -> catalog.resolve(null))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(503);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    @Test
    @DisplayName("resolve(agentId) 在未 publish 时抛 503 AGENT_NOT_READY")
    void resolveByIdBeforePublish_throws503() {
        HostedRuntimeCatalog catalog = createUnpublishedCatalog();
        assertThatThrownBy(() -> catalog.resolve("alpha"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(503);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    @Test
    @DisplayName("defaultRuntime() 在未 publish 时抛 503 AGENT_NOT_READY")
    void defaultRuntimeBeforePublish_throws503() {
        HostedRuntimeCatalog catalog = createUnpublishedCatalog();
        assertThatThrownBy(() -> catalog.defaultRuntime())
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(503);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    @Test
    @DisplayName("instances() 在未 publish 时抛 503 AGENT_NOT_READY")
    void instancesBeforePublish_throws503() {
        HostedRuntimeCatalog catalog = createUnpublishedCatalog();
        assertThatThrownBy(() -> catalog.instances())
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(503);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    @Test
    @DisplayName("defaultAgentId() 在未 publish 时抛 503 AGENT_NOT_READY")
    void defaultAgentIdBeforePublish_throws503() {
        HostedRuntimeCatalog catalog = createUnpublishedCatalog();
        assertThatThrownBy(() -> catalog.defaultAgentId())
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(503);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    @Test
    @DisplayName("HostedIngressResolver 在 catalog 未就绪时透传 503 AGENT_NOT_READY")
    void ingressResolver_notReady_throws503() {
        HostedRuntimeCatalog catalog = createUnpublishedCatalog();
        com.openjiuwen.service.app.hosting.HostedIngressResolver resolver =
                new com.openjiuwen.service.app.hosting.HostedIngressResolver(catalog);
        assertThatThrownBy(() -> resolver.resolveOrDefault(null))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(503);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    private HostedRuntimeCatalog createUnpublishedCatalog() {
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .add("beta", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();
        return new HostedRuntimeCatalog(definitions);
    }
}
