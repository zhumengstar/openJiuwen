/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.skillhub;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncReport;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * FEAT-072 end-to-end verification with the real jiuwenskillhub and a real LLM.
 *
 * <p>Boots the production auto-configuration (sync service, manifest store, publication
 * coordinator, guard, sysop fallback, management endpoints) inside this demo service and drives
 * it through real HTTP: startup publication of a selected subset, management trigger and report
 * with admin authentication, a real model query that must see the published skills, exact pin
 * rollback with hot reload, publication draining while a request is in flight, and removal once a
 * skill leaves the visible set. Secrets are passed as system properties only.
 *
 * <pre>
 * mvn -f common/example/skillhub-runtime-demo/pom.xml test -Dtest=SkillHubSyncE2ERealLlmTest \
 *   "-Dllm.api.key=sk-..." "-Dskillhub.token=..." -Pexample-acceptance
 * </pre>
 */
@Tag("integration")
@SpringBootTest(
        classes = SkillHubRuntimeDemoApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfSystemProperty(named = "llm.api.key", matches = ".+")
class SkillHubSyncE2ERealLlmTest {
    private static final Logger LOG = LoggerFactory.getLogger(SkillHubSyncE2ERealLlmTest.class);

    /** Ten small real skills; the subset keeps the download small while covering every path. */
    private static final List<String> VISIBLE = List
            .of(
            "8fd546a8a97149a08029b24e9d3cd028", "fad79f53915544d6a24cdbf5380a2199", "a1022d991e9443dfbbd4b3785de70ef1",
            "f9a9495c7af44bf6865cacf774ec85c3", "f507f221bb8f4beebf8a9fc7879b9898", "21acf82b61e14da08d87fe659575d27f",
            "35f9d6c8dfba4f6db195b84655aa93b9", "0ef147db11574a9cad53f36de5b44a09", "c9c309a881a24d339406fde265d77797",
            "0c2f857372b54c988e897911a6b3cdc7");

    /** technical-blog-generator: real hub versions 1.0.0 / 2.0.0 / 3.0.0. */
    private static final String BLOG = "0c2f857372b54c988e897911a6b3cdc7";

    /** bedtime-story: dropped from the visible set to verify guarded removal. */
    private static final String DROP = "35f9d6c8dfba4f6db195b84655aa93b9";
    private static final String USER_ID = "feat072-e2e";
    private static final String ADMIN_TOKEN = "demo-admin-" + UUID.randomUUID();
    private static final Path HOME = Path
            .of(System.getProperty("java.io.tmpdir"), "feat072-demo-e2e-" + System.nanoTime());
    private static final Path VISIBLE_FILE = HOME.resolve("visible-skills.yaml");
    private static final Path RULES_FILE = HOME.resolve("version-rules.yaml");

    static {
        // The startup round reads these files, so they must exist before the context refreshes.
        try {
            Files.createDirectories(HOME);
            writeVisible(VISIBLE);
            Files.writeString(RULES_FILE, "[]\n", StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("cannot prepare the demo rule files", failure);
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
    private final ObjectMapper mapper = new ObjectMapper();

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
        registry.add("openjiuwen.service.llm.temperature", () -> "0.2");
        registry.add("openjiuwen.service.llm.max-iterations", () -> "8");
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
        registry.add("openjiuwen.service.middleware.skillhub.sync.encrypted-admin-token", () -> ADMIN_TOKEN);
        registry.add("openjiuwen.service.middleware.skillhub.sync.version-rules-file", () -> RULES_FILE.toString());
        registry.add("openjiuwen.service.middleware.skillhub.sync.poll-enabled", () -> "false");
        registry.add("openjiuwen.service.middleware.skillhub.sync.publication-drain-timeout", () -> "15s");
    }

    @BeforeAll
    void describe() {
        LOG.info("[E2E] home={} visible={} adminTokenConfigured=true", HOME, VISIBLE.size());
    }

    @Test
    @Order(1)
    void startupRoundPublishesExactlyTheSelectedSkills() throws Exception {
        SkillSyncReport report = awaitRound(240);
        LOG.info(
                "[E2E] startup result={} committed={} generation={} desired={} installed={} failed={}"
                        + " durationMillis={} phases={}", report.result(), report.committed(),
                report.generation(), report.desiredCount(), report.installedCount(), report.failedCount(),
                report.durationMillis(), report.phaseDurationMillis());
        assertThat(report.result()).isEqualTo("SUCCESS");
        assertThat(report.committed()).isTrue();
        assertThat(report.desiredCount()).isEqualTo(VISIBLE.size());
        assertThat(report.installedCount()).isEqualTo(VISIBLE.size());
        assertThat(report.failedCount()).isZero();
        assertThat(report.generation()).isEqualTo(1);
        assertThat(report.configurationFingerprint()).hasSize(64);
        assertThat(report.phaseDurationMillis().keySet()).contains("CONFIG", "CATALOG", "PACKAGE", "DRAIN", "COMMIT");

        PublishedSkillSnapshot snapshot = store.loadAndValidate();
        assertThat(snapshot.records()).hasSize(VISIBLE.size());
        assertThat(snapshot.records()).extracting(LocalSkillRecord::skillId)
                .containsExactlyInAnyOrderElementsOf(VISIBLE);
        for (LocalSkillRecord record : snapshot.records()) {
            Path markdown = snapshot.activeRoot().resolve(record.relativePath()).resolve("SKILL.md");
            assertThat(Files.isRegularFile(markdown)).as("published %s", record.localName()).isTrue();
            assertThat(record.resolvedVersion()).isNotBlank();
            assertThat(record.contentDigest()).isNotBlank();
            assertThat(Files.getLastModifiedTime(markdown).toMillis()).isEqualTo(record.skillMdMtime());
            LOG.info(
                    "[E2E]   {} v{} digest={} bytes={}", record.localName(), record.resolvedVersion(),
                            record.contentDigest().substring(0, 12), Files.size(markdown));
        }
        assertThat(snapshot.activeRoot().toString().replace('\\', '/')).endsWith(".skillhub/active");
        assertThat(sync.availability()).isEqualTo("READY");
        assertThat(sync.skillsAvailable()).isTrue();
    }

    @Test
    @Order(2)
    @SuppressWarnings("unchecked")
    void managementEndpointsRequireTheAdminTokenAndNeverEchoSecrets() throws Exception {
        ResponseEntity<String> anonymous = rest
                .exchange(
                "/manage/skillhub/report", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()),
                String.class);
        ResponseEntity<String> wrong = rest
                .exchange(
                "/manage/skillhub/report", HttpMethod.GET, admin("not-the-token"),
                String.class);
        ResponseEntity<String> authorized = rest
                .exchange(
                "/manage/skillhub/report", HttpMethod.GET, admin(ADMIN_TOKEN), String.class);
        LOG.info(
                "[E2E] report status anonymous={} wrong={} authorized={}", anonymous.getStatusCode(),
                        wrong.getStatusCode(), authorized.getStatusCode());
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(authorized.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = mapper.readValue(authorized.getBody(), Map.class);
        LOG.info("[E2E] report keys={}", body.keySet());
        assertThat(String.valueOf(body)).doesNotContain(ADMIN_TOKEN)
                .doesNotContain(System.getProperty("skillhub.token", "@@absent@@"));
        Object completed = body.get("lastCompleted");
        assertThat(completed).as("report body: %s", authorized.getBody()).isNotNull();
        Map<String, Object> last = (Map<String, Object>) completed;
        assertThat(last.get("result")).isEqualTo("SUCCESS");
        assertThat(last.get("installedCount")).isEqualTo(VISIBLE.size());
    }

    @Test
    @Order(3)
    void modelQuerySeesPublishedSkillsAndRegistryMatchesManifest() throws Exception {
        ResponseEntity<String> response = postQuery("e2e-list-skills", "请列出你当前可用的全部 skill 名称，只列名称，每行一个，不要解释。");
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        String content = resultContent(response);
        LOG.info("[E2E] model answer: {}", content.replace('\n', '|'));
        assertThat(content).isNotBlank();

        List<String> registered = registeredNames();
        LOG.info("[E2E] core registry={}", registered);
        assertThat(registered).hasSize(VISIBLE.size());
        for (LocalSkillRecord record : store.snapshot().records()) {
            var item = agent.getSkillUtil().getSkillManager().get(record.localName());
            assertThat(item).as("core registered %s", record.localName()).isNotNull();
            assertThat(item.getDescription()).isEqualTo(record.description());
            assertThat(item.getDirectory()).isEqualTo(store.snapshot().activeRoot().resolve(record.relativePath()));
            assertThat(item.getUpdateAt()).isEqualTo(record.skillMdMtime());
        }
        String lower = content.toLowerCase(Locale.ROOT);
        List<String> referenced = new ArrayList<>();
        for (String name : registered) {
            if (lower.contains(name.toLowerCase(Locale.ROOT))) {
                referenced.add(name);
            }
        }
        LOG.info("[E2E] skills named by the model={}", referenced);
        assertThat(referenced).as("the model should name at least one published skill").isNotEmpty();
    }

    @Test
    @Order(4)
    void manualTriggerIsAcceptedOnceAndConcurrentTriggersAreRejected() throws Exception {
        ResponseEntity<String> first = rest
                .exchange(
                "/manage/skillhub/sync", HttpMethod.POST, admin(ADMIN_TOKEN), String.class);
        LOG.info("[E2E] trigger status={} body={}", first.getStatusCode(), first.getBody());
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(first.getBody()).contains("syncId");
        ResponseEntity<String> concurrent = rest
                .exchange(
                "/manage/skillhub/sync", HttpMethod.POST, admin(ADMIN_TOKEN), String.class);
        LOG.info("[E2E] concurrent trigger status={} body={}", concurrent.getStatusCode(), concurrent.getBody());
        assertThat(concurrent.getStatusCode()).isIn(HttpStatus.CONFLICT, HttpStatus.TOO_MANY_REQUESTS);
        SkillSyncReport report = awaitRound(240);
        LOG.info(
                "[E2E] idempotent round result={} generation={} unchanged={}", report.result(), report.generation(),
                        report.unchanged().size());
        assertThat(report.result()).isEqualTo("SUCCESS");
        assertThat(report.added()).isEmpty();
        assertThat(report.removed()).isEmpty();
        assertThat(report.replaced()).isEmpty();
        assertThat(report.unchanged()).hasSize(VISIBLE.size());
        assertThat(report.generation()).isEqualTo(1);
    }

    @Test
    @Order(5)
    void exactPinRollsBackContentAndTheRunningAgentHotReloadsIt() throws Exception {
        LocalSkillRecord before = record(BLOG);
        Path markdown = store.snapshot().activeRoot().resolve(before.relativePath()).resolve("SKILL.md");
        byte[] beforeBytes = Files.readAllBytes(markdown);
        long generationBefore = store.snapshot().manifest().generation();
        writeRules("- skill-id: \"" + BLOG + "\"\n  mode: PIN\n  version: \"1.0.0\"\n");
        triggerAndWait();
        SkillSyncReport report = sync.report().lastCompleted();
        LocalSkillRecord after = record(BLOG);
        LOG.info(
                "[E2E] pin result={} generation {}->{} replaced={} version {} -> {} digest {} -> {}", report.result(),
                        generationBefore, report.generation(), report.replaced(), before.resolvedVersion(),
                        after.resolvedVersion(), before.contentDigest().substring(0, 12),
                        after.contentDigest().substring(0, 12));
        assertThat(report.result()).isEqualTo("SUCCESS");
        assertThat(report.replaced()).contains(BLOG);
        assertThat(after.resolvedVersion()).isEqualTo("1.0.0");
        assertThat(after.contentDigest()).isNotEqualTo(before.contentDigest());
        assertThat(after.skillMdMtime()).isGreaterThan(before.skillMdMtime());
        assertThat(report.generation()).isGreaterThan(generationBefore);
        assertThat(Files.readAllBytes(markdown)).isNotEqualTo(beforeBytes);

        ResponseEntity<String> response = postQuery("e2e-pin-rollback", "请用一句话说明技能 " + after.localName() + " 的用途。");
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        var item = agent.getSkillUtil().getSkillManager().get(after.localName());
        assertThat(item.getDescription()).isEqualTo(after.description());
        assertThat(item.getUpdateAt()).isEqualTo(after.skillMdMtime());
        LOG.info("[E2E] model answer after rollback: {}", resultContent(response).replace('\n', '|'));
    }

    @Test
    @Order(6)
    void publicationWaitsForInFlightRequestOrTimesOutSafely() throws Exception {
        PublishedSkillSnapshot before = store.snapshot();
        LocalSkillRecord target = record(BLOG);
        Path markdown = before.activeRoot().resolve(target.relativePath()).resolve("SKILL.md");
        byte[] beforeBytes = Files.readAllBytes(markdown);
        writeRules("[]\n");

        CompletableFuture<ResponseEntity<String>> inFlight = CompletableFuture
                .supplyAsync(() -> postQuery("e2e-drain", "请逐个详细说明你当前可用的每一个 skill 的用途、适用场景和注意事项。"));
        Thread.sleep(2000);
        ResponseEntity<String> trigger = rest
                .exchange(
                "/manage/skillhub/sync", HttpMethod.POST, admin(ADMIN_TOKEN), String.class);
        LOG.info("[E2E] drain-window trigger status={}", trigger.getStatusCode());
        assertThat(trigger.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        SkillSyncReport report = awaitRound(240);
        ResponseEntity<String> response = inFlight.get(240, TimeUnit.SECONDS);
        LOG.info(
                "[E2E] drain round result={} committed={} failureStage={} failureReason={} generation={}"
                        + " requestStatus={}", report.result(), report.committed(), report.failureStage(),
                report.failureReason(), report.generation(), response.getStatusCode());
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(resultContent(response)).isNotBlank();
        if (report.committed()) {
            assertThat(report.replaced()).contains(BLOG);
            assertThat(record(BLOG).resolvedVersion()).isEqualTo("3.0.0");
        } else {
            assertThat(report.failureReason()).isEqualTo("DRAIN_TIMEOUT");
            assertThat(store.snapshot().manifest().revision()).isEqualTo(before.manifest().revision());
            assertThat(store.snapshot().manifest().generation()).isEqualTo(before.manifest().generation());
            assertThat(Files.readAllBytes(markdown)).isEqualTo(beforeBytes);
        }
        assertThat(store.loadAndValidate()).isEqualTo(store.snapshot());
    }

    @Test
    @Order(7)
    void leavingTheVisibleSetRemovesThePublishedSkillAndTheAgentDropsIt() throws Exception {
        List<String> remaining = VISIBLE.stream().filter(id -> !DROP.equals(id)).toList();
        LocalSkillRecord victim = record(DROP);
        Path victimDir = store.snapshot().activeRoot().resolve(victim.relativePath());
        writeVisible(remaining);
        triggerAndWait();
        SkillSyncReport report = sync.report().lastCompleted();
        LOG.info(
                "[E2E] removal result={} removed={} blocked={} replaced={} generation={} installed={}", report.result(),
                        report.removed(), report.removalBlocked(), report.replaced(), report.generation(),
                        report.installedCount());
        assertThat(report.result()).isEqualTo("SUCCESS");
        assertThat(report.removed()).contains(DROP);
        assertThat(report.removalBlocked()).isEmpty();
        assertThat(Files.exists(victimDir)).isFalse();
        assertThat(store.snapshot().records()).hasSize(remaining.size());
        assertThat(store.loadAndValidate()).isEqualTo(store.snapshot());

        ResponseEntity<String> response = postQuery("e2e-after-removal", "请列出你当前可用的全部 skill 名称，只列名称，每行一个。");
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        List<String> registered = registeredNames();
        LOG.info(
                "[E2E] registry after removal={} answer={}", registered.size(),
                        resultContent(response).replace('\n', '|'));
        assertThat(registered).hasSize(remaining.size());
        assertThat(registered).doesNotContain(victim.localName());
    }

    @AfterAll
    void summarize() {
        SkillSyncReport report = sync.report().lastCompleted();
        LOG.info(
                "[E2E] FINAL home={} generation={} revision={} records={} availability={} lastResult={}", HOME,
                        store.snapshot().manifest().generation(), store.snapshot().manifest().revision(),
                        store.snapshot().records().size(), sync.availability(),
                        (report == null ? "none" : report.result()));
    }

    private LocalSkillRecord record(String skillId) {
        return store.snapshot().records().stream().filter(item -> item.skillId().equals(skillId)).findFirst()
                .orElseThrow(() -> new AssertionError("missing published record " + skillId));
    }

    private List<String> registeredNames() {
        return agent.getSkillUtil().getSkillManager().getNames();
    }

    private void triggerAndWait() throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            ResponseEntity<String> trigger = rest
                    .exchange(
                    "/manage/skillhub/sync", HttpMethod.POST, admin(ADMIN_TOKEN),
                    String.class);
            if (trigger.getStatusCode() == HttpStatus.ACCEPTED) {
                awaitRound(240);
                return;
            }
            LOG.info("[E2E] trigger attempt {} status={} body={}", attempt, trigger.getStatusCode(), trigger.getBody());
            assertThat(trigger.getStatusCode()).as("unexpected" + " trigger" + " rejection")
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            Thread.sleep(2000);
        }
        throw new AssertionError("manual sync was never accepted");
    }

    private SkillSyncReport awaitRound(int deadlineSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(deadlineSeconds);
        while (sync.report().running() != null && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(sync.report().running()).as("a sync round is still running").isNull();
        SkillSyncReport report = sync.report().lastCompleted();
        assertThat(report).as("no completed sync round").isNotNull();
        return report;
    }

    private ResponseEntity<String> postQuery(String conversationId, String message) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity(
                "/v1/query",
                new HttpEntity<>(
                Map.of("conversation_id", conversationId, "user_id", USER_ID, "message", message, "stream", false),
                headers), String.class);
    }

    @SuppressWarnings("unchecked")
    private String resultContent(ResponseEntity<String> response) throws Exception {
        Map<String, Object> json = mapper.readValue(response.getBody(), Map.class);
        Object result = json.get("result");
        if (result instanceof Map<?, ?> map) {
            Object content = map.get("content");
            return content == null ? "" : String.valueOf(content);
        }
        return String.valueOf(result);
    }

    private static HttpEntity<Void> admin(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-SkillHub-Admin-Token", token);
        return new HttpEntity<>(headers);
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
