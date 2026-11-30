/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.skillhub;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncReport;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.ext.skill.SkillInvocationReadiness;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Cold start against an unreachable hub with no local snapshot: the service must still boot,
 * report NOT_READY, and refuse skill-dependent requests with the typed retryable failure instead
 * of running the agent with an empty skill set. No external network or model call is required.
 */
@Tag("integration")
@SpringBootTest(
        classes = SkillHubRuntimeDemoApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"openjiuwen.service.llm.api-key=sk-cold-start-placeholder",
        "openjiuwen.service.llm.api-base=http://127.0.0.1:1", "openjiuwen.service.llm.model-name=unused",
        "openjiuwen.service.middleware.skillhub.enabled=true",
        "openjiuwen.service.middleware.skillhub.endpoint=http://127.0.0.1:1",
        "openjiuwen.service.middleware.skillhub.auth-type=bearer",
        "openjiuwen.service.middleware.skillhub.encrypted-token=unused",
        "openjiuwen.service.middleware.skillhub.sync.poll-enabled=false",
        "openjiuwen.service.middleware.skillhub.local-dir=target/feat072-cold-start-skills"})
@AutoConfigureTestRestTemplate
class SkillHubColdStartReadinessTest {
    private static final Logger LOG = LoggerFactory.getLogger(SkillHubColdStartReadinessTest.class);
    private static final String ADMIN_TOKEN = "cold-admin-" + UUID.randomUUID();

    static {
        // A cold start requires an empty managed directory; clear any residue from a previous
        // run before the context, and therefore the manifest store, starts.
        try {
            Path residue = Path.of("target/feat072-cold-start-skills");
            if (Files.exists(residue)) {
                try (var paths = Files.walk(residue)) {
                    for (Path item : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(item);
                    }
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("cannot prepare the cold-start directory", failure);
        }
    }

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private SkillSyncService sync;
    @Autowired
    private AgentHandler handler;

    @Test
    void coldStartReportsNotReadyAndRefusesSkillRequests() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (sync.report().running() != null && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        SkillSyncReport report = sync.report().lastCompleted();
        LOG.info(
                "[COLD] result={} failureStage={} failureReason={} availability={} skillsAvailable={}"
                        + " records={} localDir={}",
                report == null ? "none" : report.result(), report == null ? "none" : report.failureStage(),
                report == null ? "none" : report.failureReason(), sync.availability(), sync.skillsAvailable(),
                sync.publishedSnapshot().records().size(), Path.of(System.getProperty("user.dir")).toAbsolutePath());
        assertThat(sync.publishedSnapshot().records()).isEmpty();
        assertThat(sync.skillsAvailable()).isFalse();
        assertThat(sync.availability()).isEqualTo("NOT_READY");
        assertThat(report).isNotNull();
        assertThat(report.committed()).isFalse();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        var response = rest.postForEntity(
                "/v1/query",
                new HttpEntity<>(
                Map.of("conversation_id", "cold-start", "user_id", "cold-start", "message", "列出你的技能", "stream", false),
                headers), String.class);
        LOG.info("[COLD] query status={} body={}", response.getStatusCode(), response.getBody());
        assertThat(response.getStatusCode().is2xxSuccessful())
                .as("a cold service must not answer with" + " an empty skill set: %s", response.getBody()).isFalse();
        assertThat(String.valueOf(response.getBody())).contains("AGENT_EXECUTION_FAILED");
        // The runtime's generic /v1/query MVC envelope collapses agent failures into one code.
        // Assert the typed retryable failure at the readiness boundary that the A2A, Custom REST
        // and Deepanalyze ingresses use to map skill cold start onto 503.
        if (!(handler instanceof SkillInvocationReadiness readiness)) {
            throw new AssertionError("the hosted handler must expose SkillInvocationReadiness");
        }
        try {
            readiness.requireSkillsReady();
            throw new AssertionError("a cold service must refuse skill invocations");
        } catch (AgentExecutionException expected) {
            LOG.info(
                    "[COLD] typed code={} retryable={} message={}", expected.getDescriptor().code(),
                            expected.getDescriptor().isRetryable(), expected.getMessage());
            assertThat(expected.getDescriptor().code()).isEqualTo("SKILLS_NOT_READY");
            assertThat(expected.getDescriptor().isRetryable()).isTrue();
        }
    }
}
