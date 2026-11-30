/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class EvolutionWorkflowServiceTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-04T08:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path temporaryDirectory;

    @Test
    void proposalIsIdempotentAcrossStoreRestartAndDoesNotExposeTokenHash() {
        Path root = temporaryDirectory.resolve("evolution");
        EvolutionWorkflowService first = service(new FileEvolutionWorkflowStore(root), successfulApplier());
        EvolutionWorkflow created = first.propose("session-1", "review", "evolve", "simplify",
                "private-retry-token", Map.of("source", "slash"));

        EvolutionWorkflowService restarted = service(new FileEvolutionWorkflowStore(root), successfulApplier());
        EvolutionWorkflow recovered = restarted.propose("session-1", "review", "evolve", "ignored",
                "private-retry-token", Map.of());

        assertThat(recovered.id()).isEqualTo(created.id());
        assertThat(recovered.revision()).isZero();
        assertThat(recovered.toPublicMap()).doesNotContainKey("request_token_hash");
        assertThat(Files.exists(root.resolve("session-1").resolve(created.id() + ".json"))).isTrue();
    }

    @Test
    void approvalApplyAndRepeatedApplyAreIdempotent() {
        AtomicInteger applies = new AtomicInteger();
        EvolutionApplier applier = new EvolutionApplier() {
            @Override
            public ApplyReceipt apply(EvolutionWorkflow workflow) {
                applies.incrementAndGet();
                return new ApplyReceipt(Map.of("version", "v2"), "rollback");
            }

            @Override
            public void rollback(EvolutionWorkflow workflow, ApplyReceipt receipt) {
            }
        };
        EvolutionWorkflowService service = service(
                new FileEvolutionWorkflowStore(temporaryDirectory.resolve("store")), applier);
        EvolutionWorkflow proposed = service.propose("session-1", "review", "evolve_rebuild", "",
                "token-1", Map.of());

        assertThat(service.approve("session-1", proposed.id()).state())
                .isEqualTo(EvolutionWorkflowState.APPROVED);
        EvolutionWorkflow applied = service.apply("session-1", proposed.id());
        EvolutionWorkflow repeated = service.apply("session-1", proposed.id());

        assertThat(applied.state()).isEqualTo(EvolutionWorkflowState.APPLIED);
        assertThat(applied.result()).containsEntry("version", "v2");
        assertThat(repeated.revision()).isEqualTo(applied.revision());
        assertThat(applies).hasValue(1);
    }

    @Test
    void failedApplyRollsBackPersistsFailureAndCanResume() {
        AtomicInteger applies = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        EvolutionApplier applier = new EvolutionApplier() {
            @Override
            public ApplyReceipt apply(EvolutionWorkflow workflow) {
                if (applies.getAndIncrement() == 0) {
                    throw new IllegalStateException("provider token=secret-value failed");
                }
                return new ApplyReceipt(Map.of("version", "v3"), null);
            }

            @Override
            public void rollback(EvolutionWorkflow workflow, ApplyReceipt receipt) {
                rollbacks.incrementAndGet();
            }
        };
        EvolutionWorkflowService service = service(
                new FileEvolutionWorkflowStore(temporaryDirectory.resolve("store")), applier);
        EvolutionWorkflow workflow = service.propose("session-1", "review", "evolve_simplify", "",
                "token-2", Map.of());
        service.approve("session-1", workflow.id());

        assertThatThrownBy(() -> service.apply("session-1", workflow.id()))
                .isInstanceOf(EvolutionWorkflowException.class)
                .extracting(error -> ((EvolutionWorkflowException) error).code())
                .isEqualTo("EVOLUTION_APPLY_FAILED");
        assertThat(service.list("session-1").getFirst().state()).isEqualTo(EvolutionWorkflowState.FAILED);

        assertThat(service.resume("session-1", workflow.id()).state()).isEqualTo(EvolutionWorkflowState.APPLIED);
        assertThat(applies).hasValue(2);
        assertThat(rollbacks).hasValue(1);
    }

    @Test
    void storeRejectsTraversalAndSymlinkSession() throws Exception {
        Path root = temporaryDirectory.resolve("store");
        FileEvolutionWorkflowStore store = new FileEvolutionWorkflowStore(root);
        assertThatThrownBy(() -> store.list("../escape")).isInstanceOf(IllegalArgumentException.class);

        Path outside = temporaryDirectory.resolve("outside");
        Files.createDirectories(outside);
        Files.createSymbolicLink(root.resolve("session-link"), outside);
        assertThatThrownBy(() -> store.list("session-link"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("symbolic");
    }

    private static EvolutionWorkflowService service(EvolutionWorkflowStore store, EvolutionApplier applier) {
        return new EvolutionWorkflowService(store, applier, CLOCK);
    }

    private static EvolutionApplier successfulApplier() {
        return new EvolutionApplier() {
            @Override
            public ApplyReceipt apply(EvolutionWorkflow workflow) {
                return new ApplyReceipt(Map.of(), null);
            }

            @Override
            public void rollback(EvolutionWorkflow workflow, ApplyReceipt receipt) {
            }
        };
    }
}
