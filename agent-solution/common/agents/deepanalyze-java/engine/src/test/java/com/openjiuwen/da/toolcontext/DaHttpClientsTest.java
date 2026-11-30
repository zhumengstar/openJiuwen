/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.security.UrlUtils;

import org.junit.jupiter.api.Test;

import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * 共享 HTTP 客户端测试：进程级单例（连接池复用），连接超时统一 10 秒，
 * 代理选择与 core 全局代理判定（含 no_proxy 绕过）逐请求一致。
 *
 * @since 0.1.4
 */
class DaHttpClientsTest {
    @Test
    void shared_calledTwice_returnsSameInstance() {
        // Given / When / Then
        assertThat(DaHttpClients.shared()).isSameAs(DaHttpClients.shared());
    }

    @Test
    void shared_connectTimeout_isTenSeconds() {
        // Given / When / Then
        assertThat(DaHttpClients.shared().connectTimeout())
                .contains(Duration.ofSeconds(10));
    }

    @Test
    void proxySelector_matchesCoreGlobalProxyDecision() {
        // Given
        ProxySelector selector = DaHttpClients.shared().proxy().orElseThrow();
        URI target = URI.create("http://127.0.0.1:8192/api");
        // When
        List<Proxy> proxies = selector.select(target);
        // Then：与 core 判定同源——core 判定无代理（未配置、空串或命中 no_proxy）则直连，
        // 否则恰好一个 HTTP 代理
        String expected = UrlUtils.getGlobalProxyUrl(target.toString());
        if (expected == null || expected.isBlank()) {
            assertThat(proxies).containsExactly(Proxy.NO_PROXY);
        } else {
            assertThat(proxies).hasSize(1);
            assertThat(proxies.get(0).type()).isEqualTo(Proxy.Type.HTTP);
        }
    }

    @Test
    void proxySelector_nullUri_doesNotThrow() {
        // Given
        ProxySelector selector = DaHttpClients.shared().proxy().orElseThrow();
        // When / Then：空目标按 core 空串判定口径处理，不抛异常
        assertThat(selector.select(null)).isNotEmpty();
    }
}
