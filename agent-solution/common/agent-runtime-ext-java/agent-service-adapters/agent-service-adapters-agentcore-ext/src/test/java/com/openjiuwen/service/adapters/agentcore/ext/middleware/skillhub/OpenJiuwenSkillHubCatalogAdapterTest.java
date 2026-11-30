/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubCatalogAdapter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Catalog adapter contract against a stubbed hub: paging and validation, package metadata,
 * exclusive download, deletion recheck, rate-limit handling and zip extraction permissions.
 *
 * @since 2026-10-23
 */
class OpenJiuwenSkillHubCatalogAdapterTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SKILL = "---\nname: example\ndescription: Example skill\n---\nUse example.\n";

    @TempDir
    Path temporary;
    private HttpServer server;
    private String endpoint;
    private OpenJiuwenSkillHubCatalogAdapter catalog;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        catalog = new OpenJiuwenSkillHubCatalogAdapter(
                new OpenJiuwenSkillHubProvider(endpoint, "private-token", "bearer"));
        catalog.start(new SkillHubAdapterContext("openjiuwen", temporary));
    }

    @AfterEach
    void stop() {
        catalog.stop();
        server.stop(0);
    }

    @Test
    void paginatedCatalogIsCompleteObservedAndVersionListCanBeUnknown() {
        server.createContext("/api/v1/plugins", exchange -> {
            assertThat(exchange.getRequestURI().getQuery())
                    .contains("order_by=create_time", "desc=false", "plugin_type=skill");
            boolean second = exchange.getRequestURI().getQuery().contains("page=2&");
            List<Map<String, Object>> entries = new ArrayList<>();
            for (int index = second ? 200 : 0; index < (second ? 201 : 200); index++) {
                entries.add(
                        Map.of(
                        "asset_id", "skill-" + index, "display_name", "Skill " + index, "short_desc", "Description "
                        + index, "latest_version", "hint", "plugin_type", "skill"));
            }
            json(exchange, Map.of("items", entries, "total", 201, "page", second ? 2 : 1, "page_size", 200));
        });
        CatalogSnapshot snapshot = catalog.fetchCatalog();
        assertThat(snapshot.consistency()).isEqualTo(CatalogSnapshot.Consistency.OBSERVED);
        assertThat(snapshot.sourceRevision()).isNull();
        assertThat(snapshot.validation()).isEqualTo(new CatalogSnapshot.Validation(2, 201, 201, true));
        assertThat(snapshot.entries().get(0).description()).isEqualTo("Description 0");
        assertThat(snapshot.entries().get(0).availableVersions()).isNull();
        assertThatThrownBy(() -> snapshot.entries().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void identityCheckSuccessDoesNotFetchCatalog() throws Exception {
        AtomicBoolean catalogCalled = new AtomicBoolean();
        AtomicInteger identityCalled = new AtomicInteger();
        mountIdentityAndCatalog(200, catalogCalled, identityCalled);
        var identityCatalog = identityCatalog("revoked-token");
        try {
            identityCatalog.verifyAccess();
        } finally {
            identityCatalog.stop();
        }
        assertThat(identityCalled).hasValue(1);
        assertThat(catalogCalled).isFalse();
    }

    @Test
    void revokedCredentialFailsBeforePublicCatalogIsUsed() throws Exception {
        AtomicBoolean catalogCalled = new AtomicBoolean();
        AtomicInteger identityCalled = new AtomicInteger();
        mountIdentityAndCatalog(401, catalogCalled, identityCalled);
        var identityCatalog = identityCatalog("revoked-token");
        try {
            assertThatThrownBy(identityCatalog::verifyAccess)
                    .isInstanceOfSatisfying(
                    SkillHubException.class,
                    failure -> assertThat(failure.category()).isEqualTo(SkillHubErrorCategory.AUTH_FAILED));
        } finally {
            identityCatalog.stop();
        }
        assertThat(identityCalled).hasValue(1);
        assertThat(catalogCalled).isFalse();
    }

    @Test
    void missingCredentialFailsWithoutIdentityOrCatalogRequest() throws Exception {
        AtomicBoolean catalogCalled = new AtomicBoolean();
        AtomicInteger identityCalled = new AtomicInteger();
        mountIdentityAndCatalog(200, catalogCalled, identityCalled);
        var identityCatalog = identityCatalog("");
        try {
            assertThatThrownBy(identityCatalog::verifyAccess)
                    .isInstanceOfSatisfying(
                    SkillHubException.class,
                    failure -> assertThat(failure.category()).isEqualTo(SkillHubErrorCategory.AUTH_FAILED));
        } finally {
            identityCatalog.stop();
        }
        assertThat(identityCalled).hasValue(0);
        assertThat(catalogCalled).isFalse();
    }

    @Test
    void shortPageCannotBecomeAnEmptyOrCompleteCatalog() {
        server.createContext(
                "/api/v1/plugins",
                exchange -> json(exchange, Map.of("total", 2, "items", List.of(Map.of("asset_id", "one")))));
        assertCatalogFailure();
    }

    @Test
    void duplicateIdsAreRejected() {
        server.createContext(
                "/api/v1/plugins",
                exchange -> json(
                exchange, Map.of("total", 2, "items", List.of(Map.of("asset_id", "one"), Map.of("asset_id", "one")))));
        assertCatalogFailure();
    }

    @Test
    void changingTotalAcrossPagesIsRejected() {
        server.createContext("/api/v1/plugins", exchange -> {
            boolean second = exchange.getRequestURI().getQuery().contains("page=2&");
            List<Map<String, String>> entries = new ArrayList<>();
            for (int index = 0; index < 200; index++) {
                entries.add(Map.of("asset_id", "skill-" + index));
            }
            json(
                    exchange,
                    Map.of("total", second ? 202 : 201, "items", second ? List.of(Map.of("asset_id", "last"))
                            : entries));
        });
        assertCatalogFailure();
    }

    @Test
    void batchDeletionRecheckUsesOneCatalogView() {
        server.createContext("/api/v1/plugins", exchange -> json(exchange, Map.of(
                "total", 2, "items", List.of(Map.of("asset_id", "one"), Map.of("asset_id", "two")))));

        assertThat(catalog.containsSkills(List.of("one", "missing"))).containsExactly("one");
    }

    @Test
    void deletionRecheckReusesFullCatalogViewAndKeepsAuthErrors() {
        AtomicReference<String> query = new AtomicReference<>();
        server.createContext("/api/v1/plugins", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            json(exchange, Map.of("total", 0, "items", List.of()));
        });
        assertThat(catalog.containsSkill("id with spaces")).isFalse();
        assertThat(query.get()).doesNotContain("asset_id=");
        server.removeContext("/api/v1/plugins");
        server.createContext(
                "/api/v1/plugins",
                exchange -> respond(exchange, 401, "secret-detail".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> catalog.containsSkill("id"))
                .isInstanceOfSatisfying(
                SkillHubException.class,
                failure -> assertThat(failure.category()).isEqualTo(SkillHubErrorCategory.AUTH_FAILED));
    }

    @Test
    void metadataIsResolvedOnceAndDownloadReturnsActualArchiveDigest() throws Exception {
        byte[] bytes = zip(Map.of("SKILL.md", SKILL, "script.sh", "echo hello"));
        AtomicInteger metadataRequests = new AtomicInteger();
        AtomicInteger downloads = new AtomicInteger();
        mountArtifact(bytes, "actual-commit", true, metadataRequests, downloads);
        SkillPackageCandidate candidate = catalog.fetchPackageMetadata("asset", null);
        try {
            assertThat(candidate.resolvedVersion()).isEqualTo("actual-commit");
            var result = catalog.download(candidate, temporary.resolve("staging"));
            assertThat(result.resolvedVersion()).isEqualTo(candidate.resolvedVersion());
            assertThat(result.checksumSha256()).isEqualTo(sha256(bytes));
            assertThat(result.downloadedBytes()).isEqualTo(bytes.length);
            assertThat(result.skillPath()).startsWith(temporary.resolve("staging"));
            assertThat(Files.readString(result.skillPath().resolve("script.sh"))).isEqualTo("echo hello");
            assertThat(metadataRequests).hasValue(1);
            assertThat(downloads).hasValue(1);
        } finally {
            catalog.releaseCandidate(candidate);
        }
        catalog.releaseCandidate(candidate);
        assertThatThrownBy(() -> catalog.download(candidate, temporary.resolve("later")))
                .isInstanceOf(SkillHubException.class).hasMessageContaining("expired or released");
    }

    @Test
    void skippedCandidateCanBeReleasedWithoutDownloading() throws Exception {
        AtomicInteger downloads = new AtomicInteger();
        mountArtifact(zip(Map.of("SKILL.md", SKILL)), "v1", true, new AtomicInteger(), downloads);
        var candidate = catalog.fetchPackageMetadata("asset", null);
        catalog.releaseCandidate(candidate);
        assertThat(downloads).hasValue(0);
        assertThatThrownBy(() -> catalog.download(candidate, temporary.resolve("later")))
                .isInstanceOf(SkillHubException.class);
    }

    @Test
    void explicitPinIsEncodedAndMismatchNeverFallsBackToLatest() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> query = new AtomicReference<>();
        server.createContext("/api/v1/artifacts/asset", exchange -> {
            requests.incrementAndGet();
            query.set(exchange.getRequestURI().getRawQuery());
            json(exchange, Map.of("version", "different", "download_url", endpoint + "/archive"));
        });
        assertThatThrownBy(() -> catalog.fetchPackageMetadata("asset", "old/tag +value"))
                .isInstanceOf(SkillHubException.class).hasMessageContaining("exact requested version");
        assertThat(query.get()).isEqualTo("version=old%2Ftag%20%2Bvalue");
        assertThat(requests).hasValue(1);
    }

    @Test
    void blankPinAndMissingResolvedVersionAreRejected() {
        assertThatThrownBy(() -> catalog.fetchPackageMetadata("asset", " ")).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("null represents latest");
        server.createContext(
                "/api/v1/artifacts/asset", exchange -> json(exchange, Map.of("download_url", endpoint + "/archive")));
        assertThatThrownBy(() -> catalog.fetchPackageMetadata("asset", null)).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("actual version");
    }

    @Test
    void artifactCannotResolveToAnotherSkillOrPluginType() {
        server.createContext(
                "/api/v1/artifacts/asset",
                exchange -> json(
                exchange, Map.of("version", "v1", "download_url", endpoint + "/archive", "asset_id", "other")));
        assertThatThrownBy(() -> catalog.fetchPackageMetadata("asset", null)).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("identity or type mismatch");
        server.removeContext("/api/v1/artifacts/asset");
        server.createContext(
                "/api/v1/artifacts/asset",
                exchange -> json(
                exchange, Map.of("version", "v1", "download_url", endpoint + "/archive", "plugin_type", "swarmskill")));
        assertThatThrownBy(() -> catalog.fetchPackageMetadata("asset", null)).isInstanceOf(SkillHubException.class)
                .hasMessageContaining("identity or type mismatch");
    }

    @Test
    void absentChecksumCapturesStableBytesAtMetadataResolution() throws Exception {
        byte[] original = zip(Map.of("SKILL.md", SKILL));
        AtomicInteger downloads = new AtomicInteger();
        mountArtifact(original, "v1", false, new AtomicInteger(), downloads);
        var candidate = catalog.fetchPackageMetadata("asset", null);
        assertThat(candidate.checksumSha256()).isNull();
        assertThat(downloads).hasValue(1);
        server.removeContext("/archive");
        server.createContext("/archive", exchange -> respond(exchange, 503, new byte[0]));
        try {
            var result = catalog.download(candidate, temporary.resolve("staging"));
            assertThat(result.checksumSha256()).isEqualTo(sha256(original));
            assertThat(downloads).hasValue(1);
        } finally {
            catalog.releaseCandidate(candidate);
        }
        try (var files = Files.walk(temporary.resolve(".skillhub/candidate-staging"))) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
    }

    @Test
    void rateLimitPreservesStatusAndRetryAfter() {
        server.createContext("/api/v1/plugins", exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "17");
            respond(
                    exchange, 429,
                    "private-token https://signed.example?secret=value".getBytes(StandardCharsets.UTF_8));
        });
        assertThatThrownBy(catalog::fetchCatalog).isInstanceOfSatisfying(SkillHubException.class, failure -> {
            assertThat(failure.httpStatus()).isEqualTo(429);
            assertThat(failure.retryAfter()).isEqualTo(Duration.ofSeconds(17));
            assertThat(failure.getCause()).isNull();
            assertThat(failure.getMessage()).doesNotContain("private-token", "signed.example", "secret=value");
        });
    }

    @Test
    void checksumMismatchDoesNotExtractPackage() throws Exception {
        byte[] original = zip(Map.of("SKILL.md", SKILL));
        mountArtifact(original, "v1", true, new AtomicInteger(), new AtomicInteger());
        var candidate = catalog.fetchPackageMetadata("asset", null);
        server.removeContext("/archive");
        server.createContext("/archive", exchange -> respond(exchange, 200, new byte[] {1, 2, 3}));
        try {
            assertThatThrownBy(() -> catalog.download(candidate, temporary.resolve("staging")))
                    .isInstanceOfSatisfying(
                    SkillHubException.class,
                    failure -> assertThat(failure.category()).isEqualTo(SkillHubErrorCategory.CHECKSUM_MISMATCH));
        } finally {
            catalog.releaseCandidate(candidate);
        }
        try (var files = Files.walk(temporary.resolve("staging"))) {
            assertThat(files.anyMatch(path -> "SKILL.md".equals(path.getFileName().toString()))).isFalse();
        }
    }

    @Test
    void unsafeTraversalAndSymlinkArchivesAreRejected() throws Exception {
        assertUnsafe(zip(Map.of("../escape", "bad", "SKILL.md", SKILL)));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            ZipArchiveEntry link = new ZipArchiveEntry("link");
            link.setUnixMode(0120777);
            zip.putArchiveEntry(link);
            zip.write("/etc/passwd".getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
            zip.putArchiveEntry(new ZipArchiveEntry("SKILL.md"));
            zip.write(SKILL.getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
        }
        assertUnsafe(bytes.toByteArray());
    }

    @Test
    void ambiguousSkillRootsAreRejected() throws Exception {
        assertUnsafe(zip(Map.of("one/SKILL.md", SKILL, "two/SKILL.md", SKILL)));
    }

    @Test
    void duplicateCaseFoldedArchiveNamesAreRejected() throws Exception {
        assertUnsafe(zip(Map.of("SKILL.md", SKILL, "skill.md", SKILL)));
    }

    @Test
    void archivePathDepthIsBoundedWithoutRejectingTheSupportedBoundary() throws Exception {
        String supportedResource = "dir/".repeat(31) + "resource.txt";
        mountArtifact(
                zip(Map.of("SKILL.md", SKILL, supportedResource, "resource")), "v1", true, new AtomicInteger(),
                new AtomicInteger());
        var candidate = catalog.fetchPackageMetadata("asset", null);
        try {
            var result = catalog.download(candidate, temporary.resolve("depth-boundary"));
            assertThat(Files.readString(result.skillPath().resolve(supportedResource))).isEqualTo("resource");
        } finally {
            catalog.releaseCandidate(candidate);
        }
        assertUnsafe(zip(Map.of("SKILL.md", SKILL, "dir/".repeat(32) + "resource.txt", "resource")));
    }

    @Test
    void impossibleArchiveCapacityFailsBeforeStartingDownload() throws Exception {
        byte[] archive = zip(Map.of("SKILL.md", SKILL));
        String checksum = sha256(archive);
        AtomicInteger downloads = new AtomicInteger();
        server.createContext(
                "/api/v1/artifacts/asset",
                exchange -> json(
                exchange,
                Map.of(
                "version", "v1", "download_url", endpoint
                + "/archive", "checksum_sha256", checksum, "file_size", Long.MAX_VALUE)));
        server.createContext("/archive", exchange -> {
            downloads.incrementAndGet();
            respond(exchange, 200, archive);
        });
        var candidate = catalog.fetchPackageMetadata("asset", null);
        try {
            assertThatThrownBy(() -> catalog.download(candidate, temporary.resolve("insufficient-capacity")))
                    .isInstanceOfSatisfying(
                    SkillHubException.class,
                    failure -> assertThat(failure.category()).isEqualTo(SkillHubErrorCategory.DOWNLOAD_FAILED));
            assertThat(downloads).hasValue(0);
        } finally {
            catalog.releaseCandidate(candidate);
        }
    }

    @Test
    void extractionRetainsScriptBitsOnly() throws Exception {
        Assumptions.assumeTrue(
                Files.getFileStore(temporary).supportsFileAttributeView("posix"),
                "Executable permission verification requires a POSIX filesystem");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            for (
                    var file
                    : Map.of(
                    "SKILL.md", SKILL, "script.sh", "#!/bin/sh\necho" + " hello\n", "resource.txt", "ordinary resource")
                    .entrySet()) {
                ZipArchiveEntry entry = new ZipArchiveEntry(file.getKey());
                entry.setUnixMode("script.sh".equals(file.getKey()) ? 0106750 : 0100644);
                zip.putArchiveEntry(entry);
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        mountArtifact(bytes.toByteArray(), "v1", true, new AtomicInteger(), new AtomicInteger());
        var candidate = catalog.fetchPackageMetadata("asset", null);
        try {
            var result = catalog.download(candidate, temporary.resolve("executable"));
            assertThat(Files.getPosixFilePermissions(result.skillPath().resolve("script.sh")))
                    .contains(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE)
                    .doesNotContain(PosixFilePermission.OTHERS_EXECUTE);
            assertThat(Files.getPosixFilePermissions(result.skillPath().resolve("resource.txt")))
                    .doesNotContain(
                    PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_EXECUTE);
            if (Files.getFileStore(temporary).supportsFileAttributeView("unix")) {
                Object rawMode = Files.getAttribute(result.skillPath().resolve("script.sh"), "unix:mode");
        if (!(rawMode instanceof Integer actualMode)) {
            throw new AssertionError("unix:mode must be an Integer, was " + rawMode);
        }
                assertThat(actualMode & 06000).isZero();
            }
        } finally {
            catalog.releaseCandidate(candidate);
        }
    }

    private void assertUnsafe(byte[] archive) throws Exception {
        if (server.getAddress() == null) {
            throw new IllegalStateException("test server is not running");
        }
        try {
            server.removeContext("/api/v1/artifacts/asset");
            server.removeContext("/archive");
        } catch (IllegalArgumentException ignored) {
            // The first archive has no existing context.
        }
        mountArtifact(archive, "v1", true, new AtomicInteger(), new AtomicInteger());
        var candidate = catalog.fetchPackageMetadata("asset", null);
        try {
            assertThatThrownBy(() -> catalog.download(candidate, temporary.resolve("unsafe")))
                    .isInstanceOf(SkillHubException.class);
        } finally {
            catalog.releaseCandidate(candidate);
        }
        assertThat(temporary.resolve("escape")).doesNotExist();
    }

    private OpenJiuwenSkillHubCatalogAdapter identityCatalog(String token) throws IOException {
        OpenJiuwenSkillHubCatalogAdapter adapter = new OpenJiuwenSkillHubCatalogAdapter(
                new OpenJiuwenSkillHubProvider(endpoint, token, "bearer", endpoint + "/identity"));
        adapter.start(new SkillHubAdapterContext("openjiuwen", temporary.resolve("identity-check")));
        return adapter;
    }

    private void mountIdentityAndCatalog(
            int identityStatus, AtomicBoolean catalogCalled, AtomicInteger identityCalled) {
        server.createContext("/identity", exchange -> {
            identityCalled.incrementAndGet();
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer revoked-token");
            respond(exchange, identityStatus, new byte[0]);
        });
        server.createContext("/api/v1/plugins", exchange -> {
            catalogCalled.set(true);
            json(exchange, Map.of("total", 0, "items", List.of()));
        });
    }

    private void assertCatalogFailure() {
        assertThatThrownBy(catalog::fetchCatalog)
                .isInstanceOfSatisfying(
                SkillHubException.class,
                failure -> assertThat(failure.category()).isEqualTo(SkillHubErrorCategory.CONNECT_FAILED));
    }

    private void mountArtifact(
            byte[] archive, String version, boolean checksum, AtomicInteger metadata,
            AtomicInteger downloads) throws Exception {
        String digest = sha256(archive);
        server.createContext("/api/v1/artifacts/asset", exchange -> {
            metadata.incrementAndGet();
            json(
                    exchange,
                    Map.of(
                    "version", version, "download_url", endpoint
                    + "/archive?signature=private", "checksum_sha256", checksum ? digest
                            : "", "file_size", archive.length));
        });
        server.createContext("/archive", exchange -> {
            downloads.incrementAndGet();
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
            respond(exchange, 200, archive);
        });
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                zip.putArchiveEntry(new ZipArchiveEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void json(HttpExchange exchange, Object data) throws IOException {
        respond(exchange, 200, MAPPER.writeValueAsBytes(Map.of("data", data)));
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (var response = exchange.getResponseBody()) {
            response.write(body);
        }
    }
}
