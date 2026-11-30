/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * {@link OpenJiuwenSkillHubProvider} against a mock hub that mirrors the real openJiuwen Agentic Hub response shape
 * (list items carry {@code short_desc}, not {@code description}; artifacts return a presigned {@code download_url}
 * + {@code checksum_sha256}; the raw zip has SKILL.md at its root). A download that fails at the I/O layer names the
 * exception type and host but not the presigned query, a dropped connection is retried once, and no empty asset
 * directory is left behind.
 *
 * @since 2026-10-21
 */
class OpenJiuwenSkillHubProviderMockHubTest {
    private static final String SKILL_MD = "---\nname: pdf-structured-extract\n"
            + "description: PDF structured extraction\n---\n\n# body\n";

    private static final String DATA_SKILL_MD = "---\nname: data-analysis\ndescription: data analysis\n---\n\n# body\n";

    @TempDir
    Path tempDir;

    private final List<String> queries = new CopyOnWriteArrayList<>();

    private HttpServer server;

    private OpenJiuwenSkillHubProvider provider;

    private String endpoint;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        provider = startProvider(endpoint);
    }

    @AfterEach
    void tearDown() {
        provider.stop();
        server.stop(0);
    }

    @Test
    void searchDelegatesKeywordToHubAndReadsShortDesc() {
        mountPlugins("{\"code\":200,\"message\":\"ok\",\"data\":{\"page\":1,\"page_size\":50,\"total\":1,"
                + "\"items\":[{\"asset_id\":\"0cc8\",\"name\":\"pdf-structured-extract\","
                + "\"display_name\":\"PDF 正文与表格提取\",\"short_desc\":\"PDF 结构化提取\","
                + "\"latest_version\":\"1.0.0\"}]}}");

        List<SkillHubSearchResult> hits = provider.search(" 数据 分析 ");

        assertThat(hits).containsExactly(
                new SkillHubSearchResult("0cc8", "pdf-structured-extract", "1.0.0", "PDF 结构化提取"));
        assertThat(queries).hasSize(1);
        assertThat(queries.get(0)).contains("plugin_type=skill").contains("search_keyword=数据 分析")
                .contains("page_size=50");
    }

    @Test
    void searchPrefersDescriptionFieldWhenHubProvidesIt() {
        mountPlugins("{\"code\":200,\"data\":{\"total\":1,\"items\":[{\"asset_id\":\"a1\",\"name\":\"n1\","
                + "\"description\":\"long form\",\"short_desc\":\"short\",\"latest_version\":\"2\"}]}}");

        List<SkillHubSearchResult> hits = provider.search("n1");

        assertThat(hits).extracting(SkillHubSearchResult::description).containsExactly("long form");
    }

    @Test
    void blankKeywordListsAllWithoutSearchKeyword() {
        mountPlugins("{\"code\":200,\"data\":{\"total\":2,\"items\":[{\"asset_id\":\"a1\",\"name\":\"n1\"},"
                + "{\"asset_id\":\"a2\",\"name\":\"n2\"}]}}");

        List<SkillHubSearchResult> hits = provider.search("  ");

        assertThat(hits).extracting(SkillHubSearchResult::assetId).containsExactly("a1", "a2");
        assertThat(queries.get(0)).doesNotContain("search_keyword");
    }

    @Test
    void searchHubErrorKeepsCategory() {
        reply("/api/v1/plugins", 401, "{}");

        assertThatThrownBy(() -> provider.search("pdf")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("SkillHub[AUTH_FAILED]");
    }

    @Test
    void downloadByIdExtractsPackageThatPassesVerify() throws Exception {
        byte[] zip = zip("SKILL.md", SKILL_MD, "scripts/run.py", "print('ok')\n");
        server.createContext("/files/pkg.raw.zip", exchange -> respond(exchange, 200, zip));
        reply("/api/v1/artifacts/0cc8", 200, "{\"code\":200,\"data\":{\"download_url\":\"" + endpoint
                + "/files/pkg.raw.zip\",\"name\":\"pdf-structured-extract\",\"version\":\"1.0.0\",\"file_size\":"
                + zip.length + ",\"checksum_sha256\":\"" + sha256Hex(zip) + "\"}}");

        Path extracted = provider.download("0cc8");

        assertThat(extracted.getFileName().toString()).isEqualTo("pdf-structured-extract");
        assertThat(extracted.getParent().getFileName().toString()).isEqualTo("0cc8");
        assertThat(Files.readString(extracted.resolve("SKILL.md"))).isEqualTo(SKILL_MD);
        assertThat(provider.verify(extracted)).isTrue();
    }

    @Test
    void downloadUnknownIdSurfacesNotFound() {
        reply("/api/v1/artifacts/", 404, "{\"detail\":{\"code\":404,\"error\":\"plugin_not_found\"}}");

        assertThatThrownBy(() -> provider.download("pdf-structured-extract")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("SkillHub[NOT_FOUND]");
    }

    @Test
    void downloadIoFailureNamesCauseAndHostButNotQuery() throws IOException {
        int closedPort = closedPort();
        mountArtifact("c9c3", "http://127.0.0.1:" + closedPort
                + "/skills/c9c3/data-analysis.raw.zip?X-Amz-Signature=SECRET123&X-Amz-Security-Token=TOKEN456");

        assertThatThrownBy(() -> provider.download("c9c3")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("SkillHub[DOWNLOAD_FAILED] download io error host=127.0.0.1")
                .hasMessageContaining("ConnectException")
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("SECRET123").doesNotContain("TOKEN456"));
        assertThat(tempDir.resolve("hub").resolve("c9c3")).as("失败后不留空的资产目录").doesNotExist();
    }

    @Test
    void downloadRetriesOnceWhenConnectionIsDropped() throws Exception {
        byte[] zip = zip("SKILL.md", DATA_SKILL_MD);
        AtomicInteger accepts = new AtomicInteger();
        ThreadPoolExecutor serverPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), daemonFactory("flaky-package-server"));
        try (ServerSocket flaky = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            serverPool.execute(() -> serveDropFirst(flaky, zip, accepts));
            mountArtifact("c9c3", "http://127.0.0.1:" + flaky.getLocalPort() + "/pkg.raw.zip?X-Amz-Signature=S");

            Path extracted = provider.download("c9c3");

            assertThat(extracted.getFileName().toString()).isEqualTo("data-analysis");
            assertThat(Files.readString(extracted.resolve("SKILL.md"))).isEqualTo(DATA_SKILL_MD);
            assertThat(accepts.get()).as("第一次连接被断开后重试一次").isEqualTo(2);
        } finally {
            serverPool.shutdownNow();
        }
    }

    @Test
    void apiIoFailureNamesCauseAndHost() throws IOException {
        provider.stop();
        provider = startProvider("http://127.0.0.1:" + closedPort());

        assertThatThrownBy(() -> provider.search("pdf")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("SkillHub[CONNECT_FAILED] http error host=127.0.0.1")
                .hasMessageContaining("ConnectException");
    }

    private OpenJiuwenSkillHubProvider startProvider(String hubEndpoint) {
        OpenJiuwenSkillHubProvider started = new OpenJiuwenSkillHubProvider(hubEndpoint, "", "bearer");
        SkillHubConfig config = new SkillHubConfig();
        config.setEndpoint(hubEndpoint);
        config.setLocalDir(tempDir.resolve("hub").toString());
        started.start(config, "");
        return started;
    }

    private void mountPlugins(String body) {
        server.createContext("/api/v1/plugins", exchange -> {
            queries.add(exchange.getRequestURI().getQuery());
            respond(exchange, 200, body.getBytes(StandardCharsets.UTF_8));
        });
    }

    private void mountArtifact(String assetId, String downloadUrl) {
        reply("/api/v1/artifacts/" + assetId, 200, "{\"code\":200,\"data\":{\"download_url\":\"" + downloadUrl
                + "\",\"name\":\"data-analysis\",\"version\":\"356ea33\",\"file_size\":\"9175\","
                + "\"checksum_sha256\":\"\"}}");
    }

    private void reply(String path, int status, String json) {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> respond(exchange, status, payload));
    }

    private static void respond(HttpExchange exchange, int status, byte[] payload) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }

    /**
     * 第一个连接一接受就断开（客户端收到 I/O 异常），之后的连接正常返回技能包。
     *
     * @param flaky 监听套接字（关闭后退出）
     * @param zip 正常返回的技能包内容
     * @param accepts 已接受的连接数
     */
    private static void serveDropFirst(ServerSocket flaky, byte[] zip, AtomicInteger accepts) {
        while (!flaky.isClosed()) {
            try (Socket socket = flaky.accept()) {
                if (accepts.incrementAndGet() == 1) {
                    continue;
                }
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                        OutputStream out = socket.getOutputStream()) {
                    String line = reader.readLine();
                    while (line != null && !line.isEmpty()) {
                        line = reader.readLine();
                    }
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: " + zip.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(zip);
                    out.flush();
                }
            } catch (IOException ex) {
                return;
            }
        }
    }

    private static ThreadFactory daemonFactory(String name) {
        return task -> {
            Thread thread = Executors.defaultThreadFactory().newThread(task);
            thread.setName(name);
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failed, error) -> LoggerFactory
                    .getLogger(OpenJiuwenSkillHubProviderMockHubTest.class)
                    .warn("test server thread {} stopped on an uncaught error", failed.getName(), error));
            return thread;
        };
    }

    private static int closedPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return probe.getLocalPort();
        }
    }

    // 参数依次为条目名与内容（UTF-8）
    private static byte[] zip(String... namesAndContents) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i + 1 < namesAndContents.length; i += 2) {
                zip.putNextEntry(new ZipEntry(namesAndContents[i]));
                zip.write(namesAndContents[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
