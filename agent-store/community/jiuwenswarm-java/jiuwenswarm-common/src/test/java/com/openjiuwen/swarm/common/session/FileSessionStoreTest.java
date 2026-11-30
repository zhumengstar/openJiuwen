/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileSessionStoreTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void creationIsIdempotentAcrossStoreInstancesWithoutPersistingRawToken() throws Exception {
        SessionCreateRequest request = request("secret-create-token");
        FileSessionStore firstStore = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        SessionCreateResult first = firstStore.create(request);
        FileSessionStore restartedStore = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        SessionCreateResult retried = restartedStore.create(request);

        assertThat(first.created()).isTrue();
        assertThat(retried.created()).isFalse();
        assertThat(retried.metadata().sessionId()).isEqualTo(first.metadata().sessionId());
        assertThat(Files.readString(temporaryDirectory.resolve("sessions/.create-tokens")
                .resolve(sha256("secret-create-token") + ".json"))).doesNotContain("secret-create-token");
    }

    @Test
    void appendsHistoryConcurrentlyAndPagesNewestFirst() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(request("token-2")).metadata().sessionId();

        CompletableFuture<?>[] writers = IntStream.range(0, 20)
                .mapToObj(i -> CompletableFuture.runAsync(() -> store.appendHistory(sessionId,
                        HistoryRecord.user("r" + i, "web", "message-" + i, i + 1))))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(writers).join();

        HistoryPage firstPage = store.historyPage(sessionId, 1, 5);
        assertThat(firstPage.totalPages()).isEqualTo(4);
        assertThat(firstPage.records()).hasSize(5);
        assertThat(store.recentHistory(sessionId, 50)).hasSize(20);
        assertThat(store.get(sessionId)).get().extracting(SessionMetadata::messageCount).isEqualTo(20);
        assertThat(store.list(5, 0)).satisfies(page -> {
            assertThat(page.total()).isEqualTo(1);
            assertThat(page.sessions()).extracting(SessionMetadata::sessionId).containsExactly(sessionId);
        });
    }

    @Test
    void rejectsUnsupportedModesTraversalAndSymlinkSessions() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        assertThatThrownBy(() -> store.create(new SessionCreateRequest("t", "web", "u", "", "workflow",
                "work", "m", "default", ""))).isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("MODE_NOT_IMPLEMENTED");
        assertThatThrownBy(() -> store.get("../escape")).isInstanceOf(IllegalArgumentException.class);

        Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
        try {
            Files.createSymbolicLink(temporaryDirectory.resolve("sessions/linked"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }
        assertThatThrownBy(() -> store.get("linked")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("symbolic");

        Path linkedRoot = temporaryDirectory.resolve("linked-root");
        Files.createSymbolicLink(linkedRoot, outside);
        // Constructor now tolerates a symlink root (resolves it via
        // toRealPath) so that OS-level symlinks like /var -> /private/var
        // on macOS are usable for sandbox roots. The symlink check is
        // still enforced for sub-paths (the previous "linked" assertion
        // above).
        new FileSessionStore(linkedRoot.resolve("sessions"));
    }

    @Test
    void updatesProcessingMetadataAndRestoresPythonCompatibleHistory() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(request("token-3")).metadata().sessionId();
        store.markProcessing(sessionId, true);
        store.appendHistory(sessionId, HistoryRecord.user("request", "web", "hello", 10));
        store.appendHistory(sessionId, HistoryRecord.assistant("request", "web", "world", 11, "success",
                "reasoning", 10.5D));
        store.markProcessing(sessionId, false);

        assertThat(store.get(sessionId)).get().satisfies(metadata -> {
            assertThat(metadata.processing()).isFalse();
            assertThat(metadata.messageCount()).isEqualTo(2);
            assertThat(metadata.title()).isEqualTo("hello");
        });
        assertThat(store.historyPage(sessionId, 1, 50).records())
                .extracting(HistoryRecord::content).containsExactly("world", "hello");
        assertThat(store.historyPage(sessionId, 1, 50).records().get(0)).satisfies(record -> {
            assertThat(record.reasoningContent()).isEqualTo("reasoning");
            assertThat(record.reasoningUpdatedAt()).isEqualTo(10.5D);
            assertThat(record.toMap()).containsEntry("reasoning_content", "reasoning")
                    .containsEntry("reasoning_updated_at", 10.5D);
        });
    }

    @Test
    void persistsSelectedModelAcrossStoreInstances() {
        Path root = temporaryDirectory.resolve("sessions");
        FileSessionStore store = new FileSessionStore(root);
        String sessionId = store.create(request("model-token")).metadata().sessionId();

        SessionMetadata updated = store.bindModel(sessionId, "model-b").orElseThrow();
        SessionMetadata restored = new FileSessionStore(root).get(sessionId).orElseThrow();

        assertThat(updated.model()).isEqualTo("model-b");
        assertThat(restored.model()).isEqualTo("model-b");
    }

    @Test
    void persistsStructuredToolEventsInJavaAndPythonCompatibleShapes() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(request("tool-token")).metadata().sessionId();
        Map<String, Object> call = Map.of(
                "event_type", "chat.tool_call",
                "tool_call", Map.of("id", "call-1", "name", "read_file", "arguments", "{\"path\":\"a.txt\"}"),
                "tool_call_id", "call-1",
                "timestamp", 20.0D);
        store.appendHistory(sessionId, HistoryRecord.toolEvent("request", "web", call, 0));

        HistoryRecord restored = new FileSessionStore(temporaryDirectory.resolve("sessions"))
                .recentHistory(sessionId, 50).get(0);
        assertThat(restored.eventType()).isEqualTo("chat.tool_call");
        assertThat(restored.eventPayload()).containsEntry("tool_call_id", "call-1");
        assertThat(restored.toMap()).containsEntry("event_type", "chat.tool_call")
                .containsEntry("tool_call_id", "call-1").containsKey("event_payload");
    }

    @Test
    void persistsLatestContextUsageAcrossRestartAndClearsItOnRewind() {
        Path sessions = temporaryDirectory.resolve("usage-sessions");
        FileSessionStore store = new FileSessionStore(sessions);
        String sessionId = store.create(request("usage-token")).metadata().sessionId();
        store.appendHistory(sessionId, HistoryRecord.user("request", "web", "hello", 10));
        store.saveContextUsage(sessionId, SessionContextUsage.of(8192, 1024, false, "model-a"));

        FileSessionStore restarted = new FileSessionStore(sessions);
        assertThat(restarted.getContextUsage(sessionId)).get().satisfies(usage -> {
            assertThat(usage.contextMax()).isEqualTo(8192);
            assertThat(usage.tokensUsed()).isEqualTo(1024);
            assertThat(usage.rate()).isEqualTo(12.5D);
            assertThat(usage.estimated()).isFalse();
        });

        restarted.rewind(sessionId, 1);
        assertThat(restarted.getContextUsage(sessionId)).isEmpty();
    }

    @Test
    void renamesPinsAndCompactsPinOrderAcrossRestart() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String first = store.create(request("pin-one")).metadata().sessionId();
        String second = store.create(request("pin-two")).metadata().sessionId();

        assertThat(store.rename(first, "  renamed  ")).get()
                .extracting(SessionMetadata::title).isEqualTo("renamed");
        store.pin(first, true);
        store.pin(second, true);
        assertThat(store.get(second)).get().satisfies(metadata -> {
            assertThat(metadata.pinned()).isTrue();
            assertThat(metadata.pinOrder()).isEqualTo(1);
        });
        assertThat(store.get(first)).get().extracting(SessionMetadata::pinOrder).isEqualTo(2);

        FileSessionStore restarted = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        restarted.pin(second, false);
        assertThat(restarted.get(second)).get().extracting(SessionMetadata::pinned).isEqualTo(false);
        assertThat(restarted.get(first)).get().extracting(SessionMetadata::pinOrder).isEqualTo(1);
    }

    @Test
    void bindsProjectOnlyBeforeHistoryAndDeletesWithoutBreakingTokenRetry() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(request("binding-token")).metadata().sessionId();
        String projectDir = temporaryDirectory.resolve("project").toAbsolutePath().toString();

        assertThat(store.bindProject(sessionId, "proj_12345678", projectDir, "code")).get()
                .satisfies(metadata -> {
                    assertThat(metadata.projectId()).isEqualTo("proj_12345678");
                    assertThat(metadata.projectDir()).isEqualTo(projectDir);
                    assertThat(metadata.workMode()).isEqualTo("code");
                });
        store.appendHistory(sessionId, HistoryRecord.user("turn", "web", "hello", 1.0D));
        assertThatThrownBy(() -> store.bindProject(sessionId, "default", "", "work"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("immutable");

        assertThat(store.delete(sessionId)).isTrue();
        assertThat(store.get(sessionId)).isEmpty();
        SessionCreateResult recreated = store.create(request("binding-token"));
        assertThat(recreated.created()).isTrue();
        assertThat(recreated.metadata().sessionId()).isEqualTo(sessionId);
    }

    @Test
    void forksThroughBoundaryAndRewindsWholeUserTurns() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String source = store.create(request("source-token")).metadata().sessionId();
        store.appendHistory(source, HistoryRecord.user("one", "web", "question one", 1.0D));
        store.appendHistory(source, HistoryRecord.assistant("one", "web", "answer one", 2.0D, "complete"));
        store.appendHistory(source, HistoryRecord.user("two", "web", "question two", 3.0D));
        store.appendHistory(source, HistoryRecord.assistant("two", "web", "answer two", 4.0D, "complete"));

        SessionCreateResult fork = store.fork(source, "one:assistant", request("fork-token"));
        assertThat(store.recentHistory(fork.metadata().sessionId(), 50))
                .extracting(HistoryRecord::content).containsExactly("question one", "answer one");

        assertThat(store.rewind(source, 1)).isEqualTo(2);
        assertThat(store.recentHistory(source, 50)).extracting(HistoryRecord::content)
                .containsExactly("question one", "answer one");
        assertThat(store.get(source)).get().satisfies(metadata -> {
            assertThat(metadata.messageCount()).isEqualTo(2);
            assertThat(metadata.processing()).isFalse();
        });
    }

    @Test
    void reportsCorruptMetadataInsteadOfSilentlyDroppingTheSession() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(request("corrupt-token")).metadata().sessionId();
        Files.writeString(temporaryDirectory.resolve("sessions").resolve(sessionId).resolve("metadata.json"),
                "{not-json");

        assertThatThrownBy(store::listAll).isInstanceOf(RuntimeException.class);
    }

    private static SessionCreateRequest request(String token) {
        return new SessionCreateRequest(token, "web", "alice", "", "agent", "work",
                "test-model", "default", "");
    }

    private static String sha256(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
