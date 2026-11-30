/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidateCard;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 验证 ExecutionResources 的行为及回归场景。
 *
 * @since 0.1.0
 */
class ExecutionResourcesTest {
    @TempDir
    Path cache;

    @Test
    void downloadsWholeArchiveAndRevalidatesContentAddressedCache() throws Exception {
        byte[] archive = zip(Map.of("skill/SKILL.md", "instructions".getBytes(StandardCharsets.UTF_8),
                "skill/scripts/run.py", "print('ok')".getBytes(StandardCharsets.UTF_8)));
        AtomicInteger downloads = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/skill.zip", exchange -> {
            downloads.incrementAndGet();
            exchange.sendResponseHeaders(200, archive.length);
            exchange.getResponseBody().write(archive);
            exchange.close();
        });
        server.start();
        try {
            String digest = ExecutionResources.sha256(archive);
            CandidateCard card = card("http://127.0.0.1:" + server.getAddress().getPort() + "/skill.zip", digest);
            ExecutionResources resources = new ExecutionResources(cache);
            Map<String, Object> prepared = resources.prepare(card);
            assertThat(Base64.getDecoder().decode(org.junit.jupiter.api.Assertions.assertInstanceOf(String.class,
                    prepared.get("archive_base64")))).isEqualTo(archive);
            assertThat(resources.prepare(card)).isEqualTo(prepared);
            assertThat(downloads).hasValue(1);
            Files.writeString(cache.resolve(digest + ".zip"), "tampered");
            assertThatThrownBy(() -> resources.prepare(card)).hasMessageContaining("SHA-256");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsMissingSkillTraversalAndExpansionBomb() throws Exception {
        assertThatThrownBy(() -> ExecutionResources.validateZip(zip(Map.of("README.md", new byte[1]))))
                .hasMessageContaining("SKILL.md");
        for (String name : List.of("../SKILL.md", "/SKILL.md", "dir/../../SKILL.md", "C:/SKILL.md", "dir\\SKILL.md")) {
            assertThatThrownBy(() -> ExecutionResources.validateZip(zip(Map.of(name, new byte[1]))))
                    .hasMessageContaining("非法 ZIP");
        }
        assertThatThrownBy(() -> ExecutionResources.validateZip(zip(Map.of("SKILL.md", new byte[17 * 1024 * 1024]))))
                .hasMessageContaining("16 MiB");
    }

    @Test
    void cachedArchiveIsRevalidatedWithoutDownloading() throws Exception {
        byte[] archive = zip(Map.of("SKILL.md", "instructions".getBytes(StandardCharsets.UTF_8)));
        String digest = ExecutionResources.sha256(archive);
        Path cached = cache.resolve(digest + ".zip");
        Files.write(cached, archive);
        CandidateCard candidate = card("https://example.invalid/unused.zip", digest);
        ExecutionResources resources = new ExecutionResources(cache);
        Map<String, Object> prepared = resources.prepare(candidate);
        assertThat(Base64.getDecoder().decode(org.junit.jupiter.api.Assertions.assertInstanceOf(String.class,
                prepared.get("archive_base64")))).isEqualTo(archive);
        Files.writeString(cached, "tampered");
        assertThatThrownBy(() -> resources.prepare(candidate)).hasMessageContaining("SHA-256");
    }

    @Test
    void missingClasspathArchiveDoesNotPopulateCache() {
        Path absent = cache.resolve("missing-classpath-cache");
        CandidateCard candidate = card("classpath:/codecheck-missing-skill.zip", "0".repeat(64));
        assertThatThrownBy(() -> new ExecutionResources(absent).prepare(candidate))
                .isInstanceOf(IOException.class).hasMessageContaining("classpath 资源不存在");
        assertThat(absent).doesNotExist();
    }

    @Test
    void rejectsUntrustedSchemesAndDigestlessResources() {
        ExecutionResources resources = new ExecutionResources(cache);
        for (String url : List.of("file:/etc/passwd", "http://example.com/skill.zip")) {
            assertThatThrownBy(() -> resources.prepare(card(url, "0".repeat(64))))
                    .hasMessageContaining("仅允许");
        }
        assertThatThrownBy(() -> card("https://example.com/skill.zip", ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
    }

    @Test
    void noResourceDoesNotCreateCache() throws Exception {
        Path absent = cache.resolve("absent");
        CandidateCard card = new CandidateCard("plain", "plain", "plain", List.of(), List.of(),
                "versatile-workspace", "query", CandidateCard.Risk.LOW, null);
        assertThat(new ExecutionResources(absent).prepare(card)).isEmpty();
        assertThat(absent).doesNotExist();
    }

    private static CandidateCard card(String url, String digest) {
        return new CandidateCard("skill", "skill", "skill", List.of(), List.of(), "versatile-workspace", "query",
                CandidateCard.Risk.LOW, new CandidateCard.Resource(url, digest));
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
