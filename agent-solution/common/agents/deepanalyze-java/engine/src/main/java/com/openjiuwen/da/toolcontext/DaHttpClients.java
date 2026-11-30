/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.common.security.UrlUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

/**
 * 宿主侧共享 HTTP 客户端持有器。
 *
 * <p>修复联调期暴露的连接管理缺口：此前每个 OpenAPI 客户端实例各自裸建
 * HttpClient，连接池随实例散落且代理环境变量不被消费。本类提供进程级共享
 * 客户端——统一连接超时；代理选择按目标地址经 core UrlUtils 判定（含
 * no_proxy 绕过清单），与 core 其余出站面同一口径，判定时机为每次请求
 * （环境变量后改后生效，与 core 一致）。边界口径：代理 URL 不支持内嵌
 * 认证凭据（userinfo 忽略，需认证的代理不适用）；不支持 IPv6 字面量
 * 代理地址（请用主机名）；缺省端口统一按 8080 处理（不分协议）。</p>
 *
 * @since 0.1.4
 */
public final class DaHttpClients {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaHttpClients.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int DEFAULT_PROXY_PORT = 8080;
    private static final HttpClient SHARED = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .proxy(new GlobalProxySelector())
            .build();

    private DaHttpClients() {
    }

    /**
     * 取进程级共享 HttpClient。
     *
     * @return 共享客户端
     */
    public static HttpClient shared() {
        return SHARED;
    }

    /**
     * 按目标地址判定的代理选择器：core 判定结果为空（未配置代理或命中
     * no_proxy 绕过清单）时直连；代理地址非法时降级直连并记日志。
     */
    private static final class GlobalProxySelector extends ProxySelector {
        @Override
        public List<Proxy> select(URI uri) {
            String proxyUrl = UrlUtils.getGlobalProxyUrl(uri == null ? "" : uri.toString());
            if (proxyUrl == null || proxyUrl.isBlank()) {
                return List.of(Proxy.NO_PROXY);
            }
            try {
                URI proxyUri = new URI(proxyUrl.contains("://") ? proxyUrl : "http://" + proxyUrl);
                String host = proxyUri.getHost();
                if (host == null || host.isBlank()) {
                    LOGGER.warn("proxy url without host ignored");
                    return List.of(Proxy.NO_PROXY);
                }
                int port = proxyUri.getPort() > 0 ? proxyUri.getPort() : DEFAULT_PROXY_PORT;
                return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port)));
            } catch (URISyntaxException | IllegalArgumentException error) {
                LOGGER.warn("invalid proxy url ignored: {}", error.getMessage());
                return List.of(Proxy.NO_PROXY);
            }
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException error) {
            LOGGER.warn("proxy connect failed uri={} address={}: {}", uri, address,
                    error == null ? "unknown" : error.getMessage());
        }
    }
}
