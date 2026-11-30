/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.LocalSysOpFallback;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillRefreshGate;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubCatalogAdapter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillManifest;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PreparedSkillPlan;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPathSafety;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises publication and real Core refresh through both handler request entrances, without a model. */
class SkillRefreshInvocationIntegrationTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void swallowedRefreshFailureBlocksThenRecovers(boolean streaming) throws Exception {
        ReActAgent agent = agent();
        Path active = Files.createDirectories(temporary.resolve("active"));
        Path skill = write(active.resolve("remote"), "original");
        var published = new AtomicReference<>(snapshot(active, 1, skill, "original"));
        var handler = handler(agent, published);
        invoke(handler, streaming);
        assertThat(handler.prompts).hasSize(1);

        long changedMtime = Files.getLastModifiedTime(skill.resolve("SKILL.md")).toMillis() + 2_000;
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: invalid-without-description\n---\nBroken metadata\n");
        Files.setLastModifiedTime(skill.resolve("SKILL.md"), FileTime.fromMillis(changedMtime));
        published.set(snapshot(active, 2, skill, "recovered"));
        // Core catches this parse error internally and returns normally, leaving its old registry item.
        assertThatCode(() -> agent.getSkillUtil().getSkillManager().refreshIncrementally(List.of(active)))
                .doesNotThrowAnyException();
        assertThat(agent.getSkillUtil().getSkillManager().get("remote").getDescription()).isEqualTo("original");

        assertThatThrownBy(() -> invoke(handler, streaming)).isInstanceOf(RuntimeException.class);
        assertThat(handler.prompts).hasSize(1);

        // Keep precisely the failed target generation and timestamp. A failed gate must not acknowledge it.
        write(skill, "recovered");
        Files.setLastModifiedTime(skill.resolve("SKILL.md"), FileTime.fromMillis(changedMtime));
        invoke(handler, streaming);
        assertThat(handler.prompts).hasSize(2);
        assertThat(handler.prompts.get(1)).contains("Skill description:" + " recovered")
                .doesNotContain("description: original");
        assertThat(agent.getSkillUtil().getSkillManager().get("remote").getUpdateAt()).isEqualTo(changedMtime);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicRepairReplacesMetadataAndKeepsBusinessSkill(
            boolean streaming) throws Exception {
        ReActAgent agent = agent();
        Path business = write(temporary.resolve("business/own"), "business");
        agent.getSkillUtil().getSkillManager().register(business);
        Path active = Files.createDirectories(temporary.resolve("active"));
        Path skill = write(active.resolve("remote"), "original");
        var published = new AtomicReference<>(snapshot(active, 1, skill, "original"));
        var handler = handler(agent, published);
        invoke(handler, streaming);
        long cachedMtime = Files.getLastModifiedTime(skill.resolve("SKILL.md")).toMillis();
        write(skill, "changed");
        Files.setLastModifiedTime(skill.resolve("SKILL.md"), FileTime.fromMillis(cachedMtime));
        published.set(snapshot(active, 2, skill, "changed"));
        agent.getSkillUtil().getSkillManager().refreshIncrementally(List.of(active, business));
        assertThat(agent.getSkillUtil().getSkillManager().get("remote").getDescription()).isEqualTo("original");

        invoke(handler, streaming);

        assertThat(handler.prompts).hasSize(2);
        assertThat(handler.prompts.get(1)).contains("Skill description:" + " changed", "Skill description: business")
                .doesNotContain("Skill description: original");
        var actual = agent.getSkillUtil().getSkillManager().get("remote");
        assertThat(actual.getDirectory()).isEqualTo(skill.toAbsolutePath().normalize());
        assertThat(actual.getUpdateAt()).isEqualTo(cachedMtime);
        assertThat(agent.getSkillUtil().getSkillManager().get("own").getDirectory()).isEqualTo(business);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oldArchiveTimestampPublishesNewMtimeAndContent(boolean streaming) throws Exception {
        var coordinator = new SkillPublicationCoordinator();
        ArchiveServer archiveServer = archiveServer();
        String endpoint = archiveServer.endpoint();
        var catalog = new OpenJiuwenSkillHubCatalogAdapter(new OpenJiuwenSkillHubProvider(endpoint, "", "none"));
        try (var store = new SkillManifestStore(temporary.resolve("hub"), "openjiuwen", coordinator)) {
            store.initialize();
            catalog.start(new SkillHubAdapterContext("openjiuwen", temporary.resolve("hub")));
            archiveServer.server().start();
            ReActAgent agent = agent();
            var published = new AtomicReference<>(store.snapshot());
            RecordingHandler handler = handler(agent, published);
            handler.setSkillInvocationGuard(publicationGuard(coordinator));

            long archivedMtime = 946_684_800_000L;
            archiveServer.archive().set(zip("original", archivedMtime));
            publish(catalog, store, coordinator, "first", null);
            published.set(store.snapshot());
            invoke(handler, streaming);
            LocalSkillRecord before = assertFirstInvocation(published, handler);

            // Both archives retain the same old entry time; publication must still create a new mtime.
            archiveServer.archive().set(zip("changed", archivedMtime));
            publish(catalog, store, coordinator, "second", before.skillMdMtime());
            published.set(store.loadAndValidate());
            LocalSkillRecord after = assertRepublishedArchive(store, published, before);
            invoke(handler, streaming);
            assertRefreshedSkill(agent, handler, published, after);
        } finally {
            catalog.stop();
            archiveServer.server().stop(0);
        }
    }

    private ArchiveServer archiveServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<byte[]> archive = new AtomicReference<>();
        server.createContext("/api/v1/artifacts/asset", exchange -> {
            byte[] bytes = archive.get();
            byte[] body = new ObjectMapper()
                    .writeValueAsBytes(
                    Map.of(
                    "data",
                    Map.of(
                    "version", "same-version", "download_url", "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/archive", "checksum_sha256", sha256(bytes), "file_size", bytes.length)));
            respond(exchange, body);
        });
        server.createContext("/archive", exchange -> respond(exchange, archive.get()));
        return new ArchiveServer(server, "http://127.0.0.1:" + server.getAddress().getPort(), archive);
    }

    private static SkillInvocationGuard publicationGuard(SkillPublicationCoordinator coordinator) {
        return new SkillInvocationGuard(timeout -> {
            try {
                return coordinator.acquireUsage(timeout);
            } catch (InterruptedException | TimeoutException failure) {
                throw new IllegalStateException(failure);
            }
        }, Duration.ofSeconds(2));
    }

    private static LocalSkillRecord assertFirstInvocation(
            AtomicReference<PublishedSkillSnapshot> published, RecordingHandler handler) {
        LocalSkillRecord before = published.get().records().get(0);
        assertThat(handler.prompts.get(0)).contains("Skill description: original");
        return before;
    }

    private static LocalSkillRecord assertRepublishedArchive(
            SkillManifestStore store, AtomicReference<PublishedSkillSnapshot> published, LocalSkillRecord before)
            throws IOException {
        LocalSkillRecord after = published.get().records().get(0);
        assertThat(after.resolvedVersion()).isEqualTo(before.resolvedVersion());
        assertThat(after.packageChecksum()).isNotEqualTo(before.packageChecksum());
        assertThat(published.get().generation()).isEqualTo(2);
        assertThat(after.skillMdMtime()).isGreaterThan(before.skillMdMtime());
        assertThat(
                Files.getLastModifiedTime(store.activeRoot().resolve(after.relativePath()).resolve("SKILL.md"))
                .toMillis()).isEqualTo(after.skillMdMtime());
        return after;
    }

    private static void assertRefreshedSkill(
            ReActAgent agent, RecordingHandler handler, AtomicReference<PublishedSkillSnapshot> published,
            LocalSkillRecord after) {
        assertThat(handler.prompts).hasSize(2);
        assertThat(handler.prompts.get(1)).contains("Skill description:" + " changed")
                .doesNotContain("description: original");
        assertThat(published.get().records()).hasSize(1);
        assertThat(agent.getSkillUtil().getSkillManager().get(after.localName()).getDirectory())
                .isEqualTo(published.get().activeRoot().resolve(after.relativePath()));
        assertThat(agent.getSkillUtil().getSkillManager().get(after.localName()).getDescription())
                .isEqualTo(after.description());
        assertThat(agent.getSkillUtil().getSkillManager().get(after.localName()).getUpdateAt())
                .isEqualTo(after.skillMdMtime());
    }

    private record ArchiveServer(HttpServer server, String endpoint, AtomicReference<byte[]> archive) {
    }

    private RecordingHandler handler(ReActAgent agent, AtomicReference<PublishedSkillSnapshot> published) {
        SkillSyncService sync = mock(SkillSyncService.class);
        when(sync.skillsAvailable()).thenReturn(true);
        when(sync.acquireUsage(any())).thenAnswer(call -> (AutoCloseable) () -> {
        });
        when(sync.publishedSnapshot()).thenAnswer(call -> published.get());
        var handler = new RecordingHandler(agent);
        handler.setSkillHubManager(new SkillHubManager(null, sync, new SkillRefreshGate()));
        return handler;
    }

    private static void invoke(RecordingHandler handler, boolean streaming) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(UUID.randomUUID().toString());
        request.setMessages(List.of(Map.of("role", "user", "content", "read skill")));
        if (streaming) {
            List<Throwable> errors = new ArrayList<>();
            handler.streamQuery(request, new QueryStreamObserver() {
                @Override
                public void onNext(QueryChunk chunk) {
                }

                @Override
                public void onError(Throwable error) {
                    errors.add(error);
                }

                @Override
                public void onComplete() {
                }
            });
            assertThat(errors).isEmpty();
        } else {
            assertThat(handler.query(request).getResult()).isNotNull();
        }
    }

    private static void publish(
            OpenJiuwenSkillHubCatalogAdapter catalog, SkillManifestStore store, SkillPublicationCoordinator coordinator,
            String syncId, Long copiedMtime) throws Exception {
        var candidate = catalog.fetchPackageMetadata("asset", null);
        try {
            var downloaded = catalog.download(candidate, store.createStaging(syncId));
            Path source = downloaded.skillPath();
            if (copiedMtime != null) {
                Files.setLastModifiedTime(source.resolve("SKILL.md"), FileTime.fromMillis(copiedMtime));
            }
            SkillPathSafety safety = new SkillPathSafety();
            var content = safety.inspectSkill(source);
            String key = safety.directoryKey("openjiuwen", "asset");
            String name = safety.localName("Remote", key);
            var record = new LocalSkillRecord(
                    "openjiuwen", "asset", key, name, key + "/"
                    + name, "Remote", content.description(), downloaded.resolvedVersion(), downloaded.checksumSha256(),
                    content.contentDigest(), content.skillMdMtime(), "now", "hub");
            var manifest = new LocalSkillManifest(1, "openjiuwen", 0, "prepared", 0, "", List.of(record));
            try (var permit = coordinator.awaitPublication(Duration.ofSeconds(2)).orElseThrow()) {
                store.commit(
                        new PreparedSkillPlan(store.snapshot().revision(), manifest, Map.of("asset", source)), permit);
            }
        } finally {
            catalog.releaseCandidate(candidate);
        }
    }

    private static byte[] zip(String description, long timestamp) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            var entry = new ZipArchiveEntry("SKILL.md");
            entry.setTime(timestamp);
            zip.putArchiveEntry(entry);
            zip.write(markdown(description).getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void respond(HttpExchange exchange, byte[] bytes) throws IOException {
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private ReActAgent agent() {
        var agent = new ReActAgent(AgentCard.builder().id(UUID.randomUUID().toString()).name("refresh-test").build());
        agent.configure(new ReActAgentConfig());
        LocalSysOpFallback.defaults().bindMetadata(agent);
        return agent;
    }

    private static Path write(Path directory, String description) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("SKILL.md"), markdown(description));
        return directory;
    }

    private static String markdown(String description) {
        return "---\nname: ignored\ndescription: " + description + "\n---\nInstructions\n";
    }

    private static PublishedSkillSnapshot snapshot(
            Path active, long generation, Path directory, String description) throws IOException {
        var record = new LocalSkillRecord(
                "openjiuwen", "asset", "key", "remote", "remote", "Remote", description, "v1", "checksum", "content",
                Files.getLastModifiedTime(directory.resolve("SKILL.md")).toMillis(), "now", "hub");
        return new PublishedSkillSnapshot(
                new LocalSkillManifest(
                1, "openjiuwen", generation, "commit", generation, "fingerprint", List.of(record)), active);
    }

    private static final class RecordingHandler extends JiuwenCoreAgentExtHandler {
        private final ReActAgent agent;
        private final List<String> prompts = new ArrayList<>();

        private RecordingHandler(ReActAgent agent) {
            super(agent);
            this.agent = agent;
        }

        @Override
        protected Object executeAgent(Map<String, Object> inputs, Object session) {
            prompts.add(agent.getSkillUtil().getSkillPrompt());
            return Map.of("content", "skill verified");
        }

        @Override
        protected Iterator<Object> executeAgentStreaming(
                Map<String, Object> inputs, Object session, List<StreamMode> modes) {
            prompts.add(agent.getSkillUtil().getSkillPrompt());
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "skill verified"))).iterator();
        }
    }
}
