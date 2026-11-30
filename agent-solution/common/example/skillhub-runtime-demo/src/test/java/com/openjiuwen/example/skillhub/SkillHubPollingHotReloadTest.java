/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.skillhub;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncReport;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Scheduled refresh and hot reload against the real hub: after the startup round the service must
 * keep refreshing on its own timer, pick up a changed version rule without any manual trigger,
 * publish it, and hand the new content to the running agent on the next request. Polling uses a
 * short interval and zero jitter so the test observes several real cycles.
 */
@Tag("integration")
@SpringBootTest(
        classes = SkillHubRuntimeDemoApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"openjiuwen.service.middleware.skillhub.sync.poll-enabled=true",
        "openjiuwen.service.middleware.skillhub.sync.poll-interval=4s",
        "openjiuwen.service.middleware.skillhub.sync.poll-initial-delay=3s",
        "openjiuwen.service.middleware.skillhub.sync.poll-jitter=0",
        "openjiuwen.service.middleware.skillhub.sync.publication-drain-timeout=10s",
        "openjiuwen.service.middleware.skillhub.sync.metadata-concurrency=2"})
@AutoConfigureTestRestTemplate
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfSystemProperty(named = "llm.api.key", matches = ".+")
class SkillHubPollingHotReloadTest {
    private static final Logger LOG = LoggerFactory.getLogger(SkillHubPollingHotReloadTest.class);

    /** technical-blog-generator has real hub versions 1.0.0 / 2.0.0 / 3.0.0. */
    private static final String BLOG = "0c2f857372b54c988e897911a6b3cdc7";
    private static final List<String> VISIBLE = List.of(BLOG, "8fd546a8a97149a08029b24e9d3cd028");
    private static final Path HOME = Path
            .of(System.getProperty("java.io.tmpdir"), "feat072-demo-poll-" + System.nanoTime());
    private static final Path VISIBLE_FILE = HOME.resolve("visible-skills.yaml");
    private static final Path RULES_FILE = HOME.resolve("version-rules.yaml");

    static {
        try {
            Files.createDirectories(HOME);
            writeVisible(VISIBLE);
            Files.writeString(RULES_FILE, "[]\n", StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("cannot prepare the polling rule files", failure);
        }
    }

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private SkillSyncService sync;
    @Autowired
    private SkillManifestStore store;
    @Autowired
    private ReActAgent agent;
    private final Set<String> observedPollRounds = new LinkedHashSet<>();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("openjiuwen.service.llm.provider", () -> System.getProperty("llm.provider", "OpenAI"));
        registry.add("openjiuwen.service.llm.api-key", () -> System.getProperty("llm.api.key"));
        registry.add(
                "openjiuwen.service.llm.api-base",
                () -> System.getProperty("llm.api.base", "https://api.deepseek.com"));
        registry.add(
                "openjiuwen.service.llm.model-name", () -> System.getProperty("llm.model.name", "deepseek-v4-flash"));
        registry.add("openjiuwen.service.llm.auto-discover", () -> "false");
        registry.add("openjiuwen.service.middleware.skillhub.enabled", () -> "true");
        registry.add(
                "openjiuwen.service.middleware.skillhub.endpoint",
                () -> System.getProperty("skillhub.endpoint", "https://agentichub.openjiuwen.com"));
        registry.add("openjiuwen.service.middleware.skillhub.auth-type", () -> "bearer");
        registry.add(
                "openjiuwen.service.middleware.skillhub.encrypted-token",
                () -> System.getProperty("skillhub.token", ""));
        registry.add(
                "openjiuwen.service.middleware.skillhub.identity-check-url",
                () -> System.getProperty("skillhub.identity.check.url", ""));
        registry.add("openjiuwen.service.middleware.skillhub.local-dir", () -> HOME.resolve("skills").toString());
        registry.add("openjiuwen.service.middleware.skillhub.visible-skills-file", () -> VISIBLE_FILE.toString());
        registry.add("openjiuwen.service.middleware.skillhub.sync.version-rules-file", () -> RULES_FILE.toString());
        registry.add(
                "openjiuwen.service.middleware.skillhub.sync.encrypted-admin-token", () -> "poll-admin-"
                + UUID.randomUUID());
    }

    @Test
    @Order(1)
    void startupRoundRunsAndTheTimerKeepsPollingOnItsOwn() throws Exception {
        // The hub catalog endpoint is a real network dependency whose latency has been measured
        // anywhere from about 1s to 16s per call, and one sync round needs two catalog pages plus
        // per-skill artifact lookups. Windows are therefore bounded generously; every loop exits as
        // soon as its condition is met, so a fast hub does not make the test slower.
        SkillSyncReport startup = awaitCompleted(300);
        LOG.info(
                "[POLL] startup trigger={} result={} generation={} installed={} syncId={}", startup.triggerSource(),
                        startup.result(), startup.generation(), startup.installedCount(), startup.syncId());
        assertThat(startup.triggerSource()).isEqualTo("STARTUP");
        assertThat(startup.result()).isEqualTo("SUCCESS");
        assertThat(startup.installedCount()).isEqualTo(VISIBLE.size());
        assertThat(startup.generation()).isEqualTo(1);
        assertThat(sync.initialTargetSatisfied()).isTrue();

        // No manual trigger from here on: the scheduler alone must keep producing POLL rounds.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300);
        while (observedPollRounds.size() < 2 && System.nanoTime() < deadline) {
            SkillSyncReport last = sync.report().lastCompleted();
            if (last != null && "POLL".equals(last.triggerSource()) && observedPollRounds.add(last.syncId())) {
                LOG.info(
                        "[POLL] observed poll round {} result={} unchanged={} generation={} durationMillis={}",
                                observedPollRounds.size(), last.result(), last.unchanged().size(), last.generation(),
                                last.durationMillis());
                assertThat(last.result()).isEqualTo("SUCCESS");
                assertThat(last.unchanged()).hasSize(VISIBLE.size());
                assertThat(last.generation()).isEqualTo(1);
            }
            Thread.sleep(200);
        }
        LOG.info("[POLL] distinct poll rounds observed={}", observedPollRounds.size());
        assertThat(observedPollRounds).as("the timer should keep polling" + " after" + " completion")
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(store.snapshot().manifest().generation()).isEqualTo(1);
    }

    @Test
    @Order(2)
    void scheduledRoundPicksUpTheChangedRuleAndTheRunningAgentHotReloads() throws Exception {
        LocalSkillRecord before = record(BLOG);
        long generationBefore = store.snapshot().manifest().generation();
        writeRules("- skill-id: \"" + BLOG + "\"\n  mode: PIN\n  version: \"1.0.0\"\n");
        LOG.info("[POLL] version rule changed to pin 1.0.0; waiting for the timer, no manual trigger");

        SkillSyncReport applied = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300);
        while (System.nanoTime() < deadline) {
            SkillSyncReport last = sync.report().lastCompleted();
            if (last != null && last.generation() > generationBefore) {
                applied = last;
                break;
            }
            Thread.sleep(200);
        }
        assertThat(applied).as("a scheduled round should publish the changed rule").isNotNull();
        LocalSkillRecord after = record(BLOG);
        LOG.info(
                "[POLL] scheduled round trigger={} result={} generation {}->{} replaced={} version {}->{}",
                        applied.triggerSource(), applied.result(), generationBefore, applied.generation(),
                        applied.replaced(), before.resolvedVersion(), after.resolvedVersion());
        assertThat(applied.triggerSource()).isEqualTo("POLL");
        assertThat(applied.result()).isEqualTo("SUCCESS");
        assertThat(applied.committed()).isTrue();
        assertThat(applied.replaced()).contains(BLOG);
        assertThat(after.resolvedVersion()).isEqualTo("1.0.0");
        assertThat(after.contentDigest()).isNotEqualTo(before.contentDigest());
        assertThat(store.loadAndValidate()).isEqualTo(store.snapshot());
        observedPollRounds.add(applied.syncId());

        ResponseEntity<String> response = postQuery("poll-hot-reload", "请用一句话说明技能 " + after.localName() + " 的用途。");
        assertThat(response.getStatusCode()).as("body=%s", response.getBody())
                .isEqualTo(HttpStatus.OK);
        var item = agent.getSkillUtil().getSkillManager().get(after.localName());
        LOG.info(
                "[POLL] agent registry after scheduled reload: updateAt={} manifestMtime={}", item.getUpdateAt(),
                        after.skillMdMtime());
        assertThat(item.getDescription()).isEqualTo(after.description());
        assertThat(item.getUpdateAt()).isEqualTo(after.skillMdMtime());
        assertThat(item.getDirectory()).isEqualTo(store.snapshot().activeRoot().resolve(after.relativePath()));
    }

    @Test
    @Order(3)
    void laterScheduledRoundsAreStableAndDoNotRepublish() throws Exception {
        long generation = store.snapshot().manifest().generation();
        String lastSyncId = sync.report().lastCompleted().syncId();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300);
        int stableRounds = 0;
        // Stop as soon as the property under test is proven, instead of burning the whole window.
        while (stableRounds < 2 && System.nanoTime() < deadline) {
            SkillSyncReport last = sync.report().lastCompleted();
            if (last != null && !"POLL".equals(last.triggerSource())) {
                Thread.sleep(200);
                continue;
            }
            if (last != null && !last.syncId().equals(lastSyncId)) {
                lastSyncId = last.syncId();
                stableRounds++;
                LOG.info(
                        "[POLL] stable round {} result={} unchanged={} generation={}", stableRounds, last.result(),
                                last.unchanged().size(), last.generation());
                assertThat(last.result()).isEqualTo("SUCCESS");
                assertThat(last.generation()).isEqualTo(generation);
                assertThat(last.replaced()).isEmpty();
                assertThat(last.added()).isEmpty();
                assertThat(last.removed()).isEmpty();
            }
            Thread.sleep(200);
        }
        assertThat(stableRounds).as("polling should continue without republishing").isGreaterThanOrEqualTo(2);
        assertThat(store.snapshot().manifest().generation()).isEqualTo(generation);
        assertThat(sync.availability()).isEqualTo("READY");
    }

    @AfterAll
    void summarize() {
        LOG.info(
                "[POLL] FINAL home={} generation={} records={} distinctPollRounds={} availability={}", HOME,
                        store.snapshot().manifest().generation(), store.snapshot().records().size(),
                        observedPollRounds.size(), sync.availability());
    }

    private LocalSkillRecord record(String skillId) {
        return store.snapshot().records().stream().filter(item -> item.skillId().equals(skillId)).findFirst()
                .orElseThrow(() -> new AssertionError("missing published record " + skillId));
    }

    private SkillSyncReport awaitCompleted(int deadlineSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(deadlineSeconds);
        while (System.nanoTime() < deadline) {
            if (sync.report().running() == null && sync.report().lastCompleted() != null) {
                return sync.report().lastCompleted();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no completed sync round within " + deadlineSeconds + "s");
    }

    private ResponseEntity<String> postQuery(String conversationId, String message) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity(
                "/v1/query",
                new HttpEntity<>(
                Map.of("conversation_id", conversationId, "user_id", "feat072-poll", "message", message, "stream",
                        false),
                headers), String.class);
    }

    private static void writeVisible(List<String> ids) throws IOException {
        StringBuilder yaml = new StringBuilder();
        for (String id : ids) {
            yaml.append("- \"").append(id).append("\"\n");
        }
        Files.writeString(VISIBLE_FILE, yaml.toString(), StandardCharsets.UTF_8);
    }

    private static void writeRules(String yaml) throws IOException {
        Files.writeString(RULES_FILE, yaml, StandardCharsets.UTF_8);
    }
}
