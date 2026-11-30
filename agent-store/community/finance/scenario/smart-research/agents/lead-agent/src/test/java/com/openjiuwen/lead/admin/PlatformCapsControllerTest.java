/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PlatformCapsController} 候选 URL 列表回落契约锁（2026-10-20）。
 *
 * <p>背景：{@code fin-mcp.sources-url} 原默认值是裸 docker 服务名 {@code __YOUR_BASE_URL__/sources}
 * ——灰度环境 lead 是裸进程，该名字解析不了，拉取静默失败 → 编排页「检索引擎」下拉恒空。
 * 修法=默认改为逗号分隔两候选（docker 名 + 宿主回环），按序试、首个 200 胜出。
 *
 * <p>零 Spring 上下文：真起 {@link HttpServer} 当假 示例检索服务，反射注 {@code sourcesUrl}
 * （字段是 {@code @Value} 注入的私有字段，单测不经容器）。红证据=把回落循环退回「只试第一个」
 * 后本类第一个用例必红（第一个候选是死端口）。
 */
class PlatformCapsControllerTest {
    /** 假 /sources 响应体。提供方名用占位（本类只验 JSON 透传与候选回落，不依赖真名）。 */
    private static final String SOURCES_BODY =
            "{\"providers\":[{\"name\":\"providerA\",\"domains\":false},{\"name\":\"providerB\",\"domains\":true}]}";

    /**
     * 起一个假 示例检索服务，返回其端口；body 为空则回 500（用于「非 200」分支）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     * @throws Exception 异常。
     */
    private static HttpServer startSourcesServer(String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sources", ex -> {
            if (body == null) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, raw.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(raw);
            }
        });
        server.start();
        return server;
    }

    /**
     * 取一个「本机可连但无人监听」的端口（bind 后立刻放掉）。 
     *
     * @return 返回处理结果。
     * @throws Exception 异常。
     */
    private static int deadPort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    private static PlatformCapsController withSourcesUrl(String url) throws Exception {
        PlatformCapsController c = new PlatformCapsController();
        Field f = PlatformCapsController.class.getDeclaredField("sourcesUrl");
        f.setAccessible(true);
        f.set(c, url);
        return c;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> providersOf(PlatformCapsController c) {
        return (List<Map<String, Object>>) c.caps().get("searchProviders");
    }

    @Test
    void fallsBackToSecondCandidateWhenFirstUnreachable() throws Exception {
        HttpServer live = startSourcesServer(SOURCES_BODY);
        try {
            int livePort = live.getAddress().getPort();
            PlatformCapsController c = withSourcesUrl(
                    "http://127.0.0.1:" + deadPort() + "/sources,http://127.0.0.1:" + livePort + "/sources");
            List<Map<String, Object>> ps = providersOf(c);
            assertEquals(2, ps.size(), "第一个候选不可达时必须回落到第二个候选");
            assertEquals("providerA", ps.get(0).get("name"));
            assertEquals(Boolean.FALSE, ps.get(0).get("domains"));
            assertEquals("providerB", ps.get(1).get("name"));
            assertEquals(Boolean.TRUE, ps.get(1).get("domains"));
        } finally {
            live.stop(0);
        }
    }

    @Test
    void firstCandidateWinsWhenBothReachable() throws Exception {
        HttpServer first = startSourcesServer(SOURCES_BODY);
        HttpServer second = startSourcesServer("{\"providers\":[{\"name\":\"only-second\",\"domains\":false}]}");
        try {
            PlatformCapsController c = withSourcesUrl(
                    "http://127.0.0.1:" + first.getAddress().getPort() + "/sources,http://127.0.0.1:"
                            + second.getAddress().getPort() + "/sources");
            List<Map<String, Object>> ps = providersOf(c);
            assertEquals(2, ps.size(), "首个候选 200 即胜出，不再试第二个");
            assertEquals("providerA", ps.get(0).get("name"));
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    @Test
    void skipsNon200CandidateAndUsesNext() throws Exception {
        HttpServer bad = startSourcesServer(null);
        HttpServer good = startSourcesServer(SOURCES_BODY);
        try {
            PlatformCapsController c = withSourcesUrl(
                    "http://127.0.0.1:" + bad.getAddress().getPort() + "/sources,http://127.0.0.1:"
                            + good.getAddress().getPort() + "/sources");
            assertEquals(2, providersOf(c).size(), "非 200 候选必须继续试下一个");
        } finally {
            bad.stop(0);
            good.stop(0);
        }
    }

    @Test
    void degradesToEmptyWhenAllCandidatesFail() throws Exception {
        PlatformCapsController c = withSourcesUrl(
                "http://127.0.0.1:" + deadPort() + "/sources,http://127.0.0.1:" + deadPort() + "/sources");
        assertTrue(providersOf(c).isEmpty(), "全候选失败必须 fail-soft 空列表（不抛，caps 仍下发）");
        assertTrue(c.caps().containsKey("sourceAnnotationMax"), "降级不得影响同端点其它常量下发");
    }

    @Test
    void blankSegmentsAreIgnored() throws Exception {
        HttpServer live = startSourcesServer(SOURCES_BODY);
        try {
            PlatformCapsController c = withSourcesUrl(
                    " , http://127.0.0.1:" + live.getAddress().getPort() + "/sources , ");
            assertEquals(2, providersOf(c).size(), "空白/多余逗号段须跳过，不当作候选 URL");
        } finally {
            live.stop(0);
        }
    }
}
