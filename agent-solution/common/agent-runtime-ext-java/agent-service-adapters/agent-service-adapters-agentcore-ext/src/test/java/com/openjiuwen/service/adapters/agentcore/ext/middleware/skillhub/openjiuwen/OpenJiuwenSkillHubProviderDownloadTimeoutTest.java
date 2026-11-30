/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A stalled package download is aborted at its deadline and reported as a structured hub failure
 * that carries neither the token nor the presigned query.
 *
 * @since 2026-10-23
 */
class OpenJiuwenSkillHubProviderDownloadTimeoutTest {
    @TempDir
    Path temporary;

    @Test
    void deadlineIncludesTheResponseBodyAfterHeadersAndInitialBytesArrive() throws Exception {
        CountDownLatch bodyStarted = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/archive", exchange -> {
            exchange.sendResponseHeaders(200, 2);
            try (var output = exchange.getResponseBody()) {
                output.write(1);
                output.flush();
                bodyStarted.countDown();
                releaseBody.await(10, TimeUnit.SECONDS);
                output.write(2);
            } catch (IOException ignored) {
                // The client closes this connection when the whole-download deadline expires.
            } catch (InterruptedException interrupted) {
                // This handler has no downstream interrupt-sensitive work after the response body.
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        OpenJiuwenSkillHubProvider provider = new OpenJiuwenSkillHubProvider(endpoint, "private-token", "bearer");
        SkillHubConfig config = new SkillHubConfig();
        config.setLocalDir(temporary.toString());
        provider.start(config, "");
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        Path target = temporary.resolve("stalled-package.zip");
        try {
            var result = executor.submit(() -> provider.downloadArchive(endpoint + "/archive?signature=private",
                    target, Duration.ofSeconds(1)));
            assertThat(bodyStarted.await(2, TimeUnit.SECONDS)).isTrue();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(SkillHubException.class, hubFailure -> {
                assertThat(hubFailure.category()).isEqualTo(SkillHubErrorCategory.CONNECT_FAILED);
                assertThat(hubFailure.getCause()).isNull();
                assertThat(hubFailure.getMessage()).doesNotContain("private-token", "signature=private", endpoint);
            });
            // Prove this exercised a stalled body, rather than timing out before response headers.
            assertThat(Files.readAllBytes(target)).containsExactly((byte) 1);
            assertThat(releaseBody.getCount()).isEqualTo(1);
        } finally {
            releaseBody.countDown();
            server.stop(0);
            executor.shutdownNow();
            executor.awaitTermination(3, TimeUnit.SECONDS);
            provider.stop();
        }
    }
}
