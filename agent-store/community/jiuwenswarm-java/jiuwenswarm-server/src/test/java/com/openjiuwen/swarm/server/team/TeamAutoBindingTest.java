/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class TeamAutoBindingTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void firstTeamChatCreatesBindsAndPersistsDefaultTemplate() {
        Path root = temporaryDirectory.resolve("single");
        FileSessionStore sessions = new FileSessionStore(root.resolve("sessions"));
        String sessionId = createTeamSession(sessions, "single-token");
        TeamBindingStore bindings = new TeamBindingStore(root.resolve("teams"));
        TeamEntityStore entities = new TeamEntityStore(root.resolve("teams"));
        try (TeamRunCoordinator runs = new TeamRunCoordinator(new FileTeamRunRepository(root.resolve("teams")))) {
            TeamControlService service = new TeamControlService(
                    bindings, entities, sessions, runs, TeamAutoBindingTest::teamConfig);

            SessionMetadata first = service.ensureAutoTeamBinding(sessionId, "Research release blockers");
            SessionMetadata repeated = service.ensureAutoTeamBinding(sessionId, "A different request");

            assertThat(first.teamName()).startsWith("task-");
            assertThat(first.teamTemplateId()).isEqualTo("default-team");
            assertThat(repeated.teamName()).isEqualTo(first.teamName());
            assertThat(bindings.list()).singleElement().satisfies(binding -> {
                assertThat(binding.teamName()).isEqualTo(first.teamName());
                assertThat(binding.templateId()).isEqualTo("default-team");
                assertThat(binding.sessionIds()).containsExactly(sessionId);
            });
            assertThat(entities.exists(first.teamName())).isTrue();
            assertThat(entities.get(first.teamName()).members())
                    .as("agent blueprints are not active members")
                    .isEmpty();
            assertThat(new FileSessionStore(root.resolve("sessions")).get(sessionId).orElseThrow())
                    .satisfies(reloaded -> {
                        assertThat(reloaded.mode()).isEqualTo("team");
                        assertThat(reloaded.teamName()).isEqualTo(first.teamName());
                        assertThat(reloaded.teamTemplateId()).isEqualTo("default-team");
                    });
        }
    }

    @Test
    void concurrentFirstChatsReuseOneGeneratedBinding() throws Exception {
        Path root = temporaryDirectory.resolve("concurrent");
        FileSessionStore sessions = new FileSessionStore(root.resolve("sessions"));
        String sessionId = createTeamSession(sessions, "concurrent-token");
        TeamBindingStore bindings = new TeamBindingStore(root.resolve("teams"));
        TeamEntityStore entities = new TeamEntityStore(root.resolve("teams"));
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (TeamRunCoordinator runs = new TeamRunCoordinator(new FileTeamRunRepository(root.resolve("teams")))) {
            TeamControlService service = new TeamControlService(
                    bindings, entities, sessions, runs, TeamAutoBindingTest::teamConfig);
            CountDownLatch ready = new CountDownLatch(4);
            CountDownLatch start = new CountDownLatch(1);
            List<CompletableFuture<SessionMetadata>> calls = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                calls.add(CompletableFuture.supplyAsync(() -> {
                    ready.countDown();
                    await(start);
                    return service.ensureAutoTeamBinding(sessionId, "Coordinate this task");
                }, executor));
            }
            assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(2, TimeUnit.SECONDS);

            assertThat(calls).extracting(CompletableFuture::join)
                    .extracting(SessionMetadata::teamName).containsOnly(calls.getFirst().join().teamName());
            assertThat(bindings.list()).singleElement().satisfies(binding ->
                    assertThat(binding.sessionIds()).containsExactly(sessionId));
        } finally {
            executor.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(1, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test start latch timed out");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test interrupted", error);
        }
    }

    private static String createTeamSession(FileSessionStore sessions, String token) {
        return sessions.create(new SessionCreateRequest(token, "web", "alice", "", "team",
                "work", "model", "default", "")).metadata().sessionId();
    }

    private static Map<String, Object> teamConfig() {
        return Map.of("modes", Map.of("team", Map.of("default-team", Map.of(
                "display_name", "Default team",
                "leader", Map.of("member_name", "leader"),
                "agents", Map.of("leader", Map.of("role", "leader"))))));
    }
}
