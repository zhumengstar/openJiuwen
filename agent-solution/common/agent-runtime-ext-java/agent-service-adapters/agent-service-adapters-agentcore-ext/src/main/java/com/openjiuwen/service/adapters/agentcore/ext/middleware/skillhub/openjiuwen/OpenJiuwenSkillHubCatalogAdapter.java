/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubThreadFactory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.HubCapabilities;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubAdapterContext;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubCatalogEntry;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Full-catalog adapter with one-time artifact resolution and bounded temporary candidates.
 *
 * @since 2026-10-23
 */
public final class OpenJiuwenSkillHubCatalogAdapter implements SkillHubCatalogProvider {
    private static final int PAGE_SIZE = 200;
    private static final int MAX_CATALOG_ITEMS = 100_000;
    private static final long CANDIDATE_TTL_NANOS = Duration.ofMinutes(30).toNanos();
    private static final int MAX_CANDIDATES = 100_000;
    private static final long MAX_EXTRACTED_BYTES = 1024L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 100_000;
    private static final int MAX_PATH_DEPTH = 32;
    private static final long DISK_RESERVE_BYTES = 64L * 1024 * 1024;

    private final OpenJiuwenSkillHubProvider provider;
    private final ConcurrentHashMap<String, ResolvedArtifact> candidates = new ConcurrentHashMap<>();
    private final Set<Path> pendingSnapshotCleanup = ConcurrentHashMap.newKeySet();
    private volatile boolean started;
    private boolean ownsProvider;
    private Path candidateStaging;
    private ScheduledExecutorService expiry;

    public OpenJiuwenSkillHubCatalogAdapter(OpenJiuwenSkillHubProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
    }

    @Override
    public synchronized void start(SkillHubAdapterContext context) {
        if (started) {
            return;
        }
        if (!"openjiuwen".equals(context.type())) {
            throw failure(SkillHubErrorCategory.UNSUPPORTED, "adapter type mismatch");
        }
        try {
            candidateStaging = context.localDir().resolve(".skillhub").resolve("candidate-staging");
            Files.createDirectories(candidateStaging);
            requireNoLinks(candidateStaging);
            discoverAbandonedSnapshots();
            if (!provider.isStarted()) {
                SkillHubConfig config = new SkillHubConfig();
                config.setLocalDir(context.localDir().toString());
                provider.start(config, "");
                ownsProvider = true;
            }
            expiry = new ScheduledThreadPoolExecutor(1, new SkillHubThreadFactory("skillhub-candidate-expiry"));
            expiry.scheduleWithFixedDelay(this::expireCandidates, 1, 1, TimeUnit.MINUTES);
            started = true;
        } catch (IOException | RuntimeException ex) {
            stop();
            throw failure(SkillHubErrorCategory.CONNECT_FAILED, "cannot initialize catalog adapter");
        }
    }

    @Override
    public void verifyAccess() {
        provider.verifyCatalogAccess();
    }

    @Override
    public CatalogSnapshot fetchCatalog() {
        return catalogSnapshot();
    }

    @Override
    public boolean containsSkill(String skillId) {
        requireSkillId(skillId);
        return catalogSnapshot().entries().stream().anyMatch(entry -> skillId.equals(entry.skillId()));
    }

    @Override
    public Set<String> containsSkills(Collection<String> skillIds) {
        if (skillIds.isEmpty()) {
            return Set.of();
        }
        Set<String> listed = catalogSnapshot().entries().stream()
                .map(SkillHubCatalogEntry::skillId)
                .collect(Collectors.toUnmodifiableSet());
        return skillIds.stream().filter(listed::contains).collect(Collectors.toUnmodifiableSet());
    }

    private CatalogSnapshot catalogSnapshot() {
        requireStarted();
        List<SkillHubCatalogEntry> entries = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int page = 1;
        long expectedTotal = -1;
        while (true) {
            JsonNode data = provider.fetchCatalogPage(page);
            JsonNode items = data.path("items");
            JsonNode total = data.path("total");
            expectedTotal = validateCatalogPage(data, items, total, page, expectedTotal);
            for (JsonNode item : items) {
                entries.add(catalogEntry(item, ids));
            }
            if (entries.size() == expectedTotal) {
                break;
            }
            if (entries.size() > expectedTotal || items.size() != PAGE_SIZE) {
                throw invalidCatalog();
            }
            page++;
        }
        return new CatalogSnapshot(
                entries, CatalogSnapshot.Consistency.OBSERVED, null,
                new CatalogSnapshot.Validation(page, expectedTotal, entries.size(), true));
    }

    /**
     * Validates one catalog page and returns the stable total declared by the hub.
     *
     * @param data page payload
     * @param items items array of the page
     * @param total total field of the page
     * @param page one-based page number
     * @param expectedTotal total seen on an earlier page, or -1 on the first page
     * @return total declared by this page
     */
    private static long validateCatalogPage(
            JsonNode data, JsonNode items, JsonNode total, int page, long expectedTotal) {
        boolean shapeUsable = data.isObject() && items.isArray() && total.isIntegralNumber()
                && total.longValue() >= 0 && total.longValue() <= MAX_CATALOG_ITEMS && items.size() <= PAGE_SIZE;
        boolean pageFieldUsable = !data.has("page") || data.path("page").isIntegralNumber()
                && data.path("page").intValue() == page;
        boolean pageSizeUsable = !data.has("page_size") || data.path("page_size").isIntegralNumber()
                && data.path("page_size").intValue() == PAGE_SIZE;
        if (!shapeUsable || !pageFieldUsable || !pageSizeUsable) {
            throw invalidCatalog();
        }
        if (expectedTotal >= 0 && expectedTotal != total.longValue()) {
            throw failure(SkillHubErrorCategory.CONNECT_FAILED, "catalog total changed during pagination");
        }
        return total.longValue();
    }

    /**
     * Validates and converts one catalog item.
     *
     * @param item catalog item
     * @param ids identifiers already accepted by this listing
     * @return converted catalog entry
     */
    private static SkillHubCatalogEntry catalogEntry(JsonNode item, Set<String> ids) {
        String id = text(item, "asset_id").orElse(null);
        if (!item.isObject() || id == null || id.isBlank() || !ids.add(id)) {
            throw invalidCatalog();
        }
        boolean wrongPluginType = item.hasNonNull("plugin_type")
                && !"skill".equals(text(item, "plugin_type").orElse(""));
        if (wrongPluginType) {
            throw invalidCatalog();
        }
        String description = firstNonBlank("", text(item, "description"),
                text(item, "short_desc"), text(item, "detail_desc"));
        return new SkillHubCatalogEntry(id, firstNonBlank(id, text(item, "display_name"),
                text(item, "name")), description, text(item, "latest_version").orElse(null),
                // A null list keeps the documented "unknown" marker on the catalog entry.
                versions(item).values());
    }

    @Override
    public SkillPackageCandidate fetchPackageMetadata(String skillId, String requestedVersion) {
        requireStarted();
        requireSkillId(skillId);
        if (requestedVersion != null && requestedVersion.isBlank()) {
            throw failure(SkillHubErrorCategory.UNSUPPORTED, "only null represents latest");
        }
        expireCandidates();
        if (candidates.size() >= MAX_CANDIDATES) {
            throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "candidate capacity exceeded");
        }
        OpenJiuwenSkillHubProvider.ArtifactInfo info = provider.resolveArtifact(skillId, requestedVersion);
        if (info.version() == null || info.version().isBlank()) {
            throw failure(SkillHubErrorCategory.UNSUPPORTED, "artifact does not resolve an actual version");
        }
        if (requestedVersion != null && !requestedVersion.equals(info.version())) {
            throw failure(SkillHubErrorCategory.NOT_FOUND, "artifact does not match the exact requested version");
        }
        if (info.downloadUrl() == null || info.downloadUrl().isBlank()) {
            throw failure(SkillHubErrorCategory.UNSUPPORTED, "artifact download is unavailable");
        }
        String checksum = info.checksumSha256() == null || info.checksumSha256().isBlank() ? null
                : info.checksumSha256().toLowerCase(Locale.ROOT);
        if (checksum != null && !checksum.matches("[a-f0-9]{64}")) {
            throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "invalid artifact checksum");
        }
        Long size = info.fileSize() <= 0 ? null : info.fileSize();
        SkillPackageCandidate candidate = new SkillPackageCandidate(
                skillId, requestedVersion, info.version(), checksum, size, UUID.randomUUID().toString());
        Path snapshot = null;
        try {
            if (checksum == null) {
                // Without a remote digest the URL alone cannot bind stable content. Capture its bytes now.
                snapshot = Files.createTempDirectory(candidateStaging, "resolved-").resolve("package.zip");
                requireCapacity(snapshot.getParent(), size == null ? 256L * 1024 * 1024 : size);
                provider.downloadArchive(info.downloadUrl(), snapshot);
            }
            candidates.put(
                    candidate.candidateToken(), new ResolvedArtifact(candidate, info, System.nanoTime(), snapshot));
        } catch (IOException | RuntimeException ex) {
            deleteSnapshot(snapshot);
            if (ex instanceof SkillHubException skillHubException) {
                throw skillHubException;
            }
            throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "cannot capture stable package candidate");
        }
        return candidate;
    }

    @Override
    public SkillDownloadResult download(SkillPackageCandidate candidate, Path stagingDir) {
        requireStarted();
        ResolvedArtifact resolved = candidate == null ? null : candidates.get(candidate.candidateToken());
        if (
                resolved == null || !resolved.candidate().equals(candidate)
                || System.nanoTime() - resolved.createdAtNanos() >= CANDIDATE_TTL_NANOS) {
            throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "candidate expired or released");
        }
        Path archive = null;
        try {
            Path staging = stagingDir.toAbsolutePath().normalize();
            Files.createDirectories(staging);
            requireNoLinks(staging);
            Path work = Files.createTempDirectory(staging, "package-");
            requireCapacity(work, candidate.fileSize() == null ? 256L * 1024 * 1024 : candidate.fileSize());
            archive = work.resolve("package.zip");
            if (resolved.snapshot() != null) {
                Files.copy(resolved.snapshot(), archive);
            } else {
                provider.downloadArchive(resolved.info().downloadUrl(), archive);
            }
            long downloadedBytes = Files.size(archive);
            String checksum = sha256(archive);
            if (candidate.checksumSha256() != null && !candidate.checksumSha256().equalsIgnoreCase(checksum)) {
                throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "downloaded package checksum mismatch");
            }
            if (candidate.fileSize() != null && candidate.fileSize() != downloadedBytes) {
                throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "downloaded package size mismatch");
            }
            Path extracted = Files.createDirectory(work.resolve("extracted"));
            extractArchive(archive, extracted);
            Path skillRoot = findSkillRoot(extracted);
            SkillDownloadResult result = new SkillDownloadResult(
                    skillRoot, candidate.resolvedVersion(), checksum, downloadedBytes);
            verify(result);
            return result;
        } catch (IOException ex) {
            throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "cannot prepare staged package");
        } finally {
            if (archive != null) {
                try {
                    Files.deleteIfExists(archive);
                } catch (IOException ignored) {
                    // The caller owns the staging tree and cleans it at task completion.
                }
            }
        }
    }

    @Override
    public void releaseCandidate(SkillPackageCandidate candidate) {
        if (candidate != null) {
            ResolvedArtifact resolved = candidates.get(candidate.candidateToken());
            if (
                    resolved != null && resolved.candidate().equals(candidate)
                    && candidates.remove(candidate.candidateToken(), resolved)) {
                deleteSnapshot(resolved.snapshot());
            }
        }
    }

    @Override
    public void verify(SkillDownloadResult result) {
        if (result == null) {
            throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "missing staged package");
        }
        try {
            requireNoLinks(result.skillPath().toAbsolutePath().normalize());
            if (!provider.verify(result.skillPath())) {
                throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "invalid staged skill structure");
            }
        } catch (IOException ex) {
            throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "invalid staged skill path");
        }
    }

    @Override
    public HubCapabilities capabilities() {
        return new HubCapabilities(true, true, true, true, false);
    }

    @Override
    public synchronized void stop() {
        started = false;
        candidates.values().forEach(candidate -> deleteSnapshot(candidate.snapshot()));
        candidates.clear();
        if (expiry != null) {
            expiry.shutdownNow();
            expiry = null;
        }
        if (ownsProvider) {
            provider.stop();
            ownsProvider = false;
        }
        pendingSnapshotCleanup.forEach(this::deleteSnapshot);
    }

    private void expireCandidates() {
        long now = System.nanoTime();
        candidates.entrySet().removeIf(entry -> {
            if (now - entry.getValue().createdAtNanos() >= CANDIDATE_TTL_NANOS) {
                deleteSnapshot(entry.getValue().snapshot());
                return true;
            }
            return false;
        });
        pendingSnapshotCleanup.forEach(this::deleteSnapshot);
    }

    private void discoverAbandonedSnapshots() throws IOException {
        try (var directories = Files.list(candidateStaging)) {
            for (
                    Path directory
                    : directories.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().startsWith("resolved-")).toList()) {
                requireNoLinks(directory);
                deleteSnapshot(directory.resolve("package.zip"));
            }
        }
    }

    private void deleteSnapshot(Path snapshot) {
        if (snapshot != null) {
            try {
                Files.deleteIfExists(snapshot);
                Files.deleteIfExists(snapshot.getParent());
                pendingSnapshotCleanup.remove(snapshot);
            } catch (IOException ignored) {
                pendingSnapshotCleanup.add(snapshot);
            }
        }
    }

    private void requireStarted() {
        if (!started) {
            throw failure(SkillHubErrorCategory.CONNECT_FAILED, "catalog adapter is not started");
        }
    }

    private static void requireSkillId(String skillId) {
        if (skillId == null || skillId.isBlank() || skillId.length() > 1024) {
            throw failure(SkillHubErrorCategory.NOT_FOUND, "invalid skill ID");
        }
    }

    /**
     * Reads the optional version list of one catalog item.
     *
     * @param item catalog item to inspect
     * @return declared versions, empty when the hub did not report any list
     */
    private static CatalogVersions versions(JsonNode item) {
        if (!item.hasNonNull("all_versions")) {
            return CatalogVersions.ABSENT;
        }
        JsonNode values = item.path("all_versions");
        if (!values.isArray()) {
            throw invalidCatalog();
        }
        List<String> versions = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isTextual() || value.asText().isBlank()) {
                throw invalidCatalog();
            }
            versions.add(value.asText());
        }
        return new CatalogVersions(List.copyOf(versions));
    }

    /**
     * Reads one optional text field.
     *
     * @param node catalog item to read
     * @param field field name
     * @return text value, empty when the field is absent or null
     */
    private static Optional<String> text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return Optional.empty();
        }
        if (!value.isTextual()) {
            throw invalidCatalog();
        }
        return Optional.of(value.textValue());
    }

    /**
     * Returns the first non-blank candidate, falling back to the supplied value.
     *
     * @param fallback value returned when every candidate is absent or blank
     * @param candidates optional candidate values, in priority order
     * @return first non-blank candidate, or the fallback
     */
    private static String firstNonBlank(String fallback, Optional<String>... candidates) {
        for (Optional<String> candidate : candidates) {
            if (candidate.isPresent() && !candidate.orElseThrow().isBlank()) {
                return candidate.orElseThrow();
            }
        }
        return fallback;
    }

    /**
     * Optional version list, keeping the catalog entry's distinction between an unknown list and a
     * known empty list.
     *
     * @param values declared versions, null when the hub did not report the list
     */
    private record CatalogVersions(List<String> values) {
        private static final CatalogVersions ABSENT = new CatalogVersions(null);
    }

    private static SkillHubException invalidCatalog() {
        return failure(SkillHubErrorCategory.CONNECT_FAILED, "catalog pagination or entry validation failed");
    }

    private static SkillHubException failure(SkillHubErrorCategory category, String reason) {
        return new SkillHubException(category, reason);
    }

    private static void requireNoLinks(Path path) throws IOException {
        for (Path cursor = path; cursor != null; cursor = cursor.getParent()) {
            if (Files.isSymbolicLink(cursor)) {
                throw new IOException("symbolic link in staging path");
            }
        }
    }

    private static void extractArchive(Path archive, Path root) throws IOException {
        Set<String> seen = new HashSet<>();
        long extractedBytes = 0L;
        int entryCount = 0;
        try (ZipFile zip = ZipFile.builder().setPath(archive).get()) {
            requireArchiveCapacity(zip, root);
            var entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                Path target = safeArchiveTarget(entry, root, seen, ++entryCount);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                extractedBytes = extractArchiveEntry(zip, entry, target, extractedBytes);
            }
        }
    }

    /**
     * Verifies that the archive's declared size fits the extraction root before any entry is written.
     *
     * @param zip opened archive
     * @param root extraction root
     * @throws IOException when an entry size is invalid or the filesystem lacks space
     */
    private static void requireArchiveCapacity(ZipFile zip, Path root) throws IOException {
        long declaredSize = 0L;
        var capacityEntries = zip.getEntries();
        while (capacityEntries.hasMoreElements()) {
            long size = capacityEntries.nextElement().getSize();
            if (size < 0 || size > MAX_EXTRACTED_BYTES - declaredSize) {
                declaredSize = MAX_EXTRACTED_BYTES;
                break;
            }
            declaredSize += size;
        }
        requireCapacity(root, declaredSize);
    }

    /**
     * Validates one archive entry and returns its normalized target path.
     *
     * @param entry archive entry
     * @param root extraction root
     * @param seen normalized targets already accepted
     * @param entryCount one-based index of this entry
     * @return target path under the extraction root
     * @throws IOException when the entry name, type or target is unsafe
     */
    private static Path safeArchiveTarget(ZipArchiveEntry entry, Path root, Set<String> seen, int entryCount)
            throws IOException {
        String name = entry.getName();
        int kind = entry.getUnixMode() & 0170000;
        boolean depthUsable = name.split("/").length <= MAX_PATH_DEPTH;
        boolean nameUsable = !name.isBlank() && name.indexOf('\\') < 0 && name.indexOf(':') < 0
                && !name.startsWith("/");
        boolean kindUsable = kind == 0 || kind == 0100000 || kind == 0040000;
        if (entryCount > MAX_ZIP_ENTRIES || !depthUsable || !nameUsable || entry.isUnixSymlink() || !kindUsable) {
            throw new IOException("unsafe archive entry");
        }
        for (String segment : name.split("/")) {
            if ("..".equals(segment) || ".".equals(segment)) {
                throw new IOException("unsafe archive segment");
            }
        }
        Path target = root.resolve(name).normalize();
        String key = root.relativize(target).toString().toLowerCase(Locale.ROOT);
        if (!target.startsWith(root) || target.equals(root) || !seen.add(key)) {
            throw new IOException("duplicate or escaping archive entry");
        }
        return target;
    }

    /**
     * Extracts one file entry and enforces the total extracted-byte budget.
     *
     * @param zip opened archive
     * @param entry file entry to extract
     * @param target target path under the extraction root
     * @param extractedBytes bytes already extracted from this archive
     * @return total bytes extracted after this entry
     * @throws IOException when the entry cannot be read or exceeds the size limit
     */
    private static long extractArchiveEntry(
            ZipFile zip, ZipArchiveEntry entry, Path target, long extractedBytes) throws IOException {
        Files.createDirectories(target.getParent());
        long totalExtracted = extractedBytes;
        try (var input = zip.getInputStream(entry);
                var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                totalExtracted += count;
                if (totalExtracted > MAX_EXTRACTED_BYTES) {
                    throw new IOException("extracted package exceeds size limit");
                }
                output.write(buffer, 0, count);
            }
        }
        preserveExecutableBits(target, entry.getUnixMode());
        return totalExtracted;
    }

    private static void requireCapacity(Path directory, long requiredBytes) throws IOException {
        if (
                requiredBytes < 0 || requiredBytes > Long.MAX_VALUE - DISK_RESERVE_BYTES
                || Files.getFileStore(directory).getUsableSpace() < requiredBytes + DISK_RESERVE_BYTES) {
            throw new IOException("Insufficient free space to prepare skill package");
        }
    }

    private static void preserveExecutableBits(Path target, int mode) throws IOException {
        if (!Files.getFileStore(target).supportsFileAttributeView("posix")) {
            return;
        }
        var permissions = Files.getPosixFilePermissions(target);
        var owner = PosixFilePermission.OWNER_EXECUTE;
        var group = PosixFilePermission.GROUP_EXECUTE;
        var other = PosixFilePermission.OTHERS_EXECUTE;
        permissions.removeAll(Set.of(owner, group, other));
        if ((mode & 0100) != 0) {
            permissions.add(owner);
        }
        if ((mode & 0010) != 0) {
            permissions.add(group);
        }
        if ((mode & 0001) != 0) {
            permissions.add(other);
        }
        Files.setPosixFilePermissions(target, permissions);
    }

    private static Path findSkillRoot(Path extracted) throws IOException {
        try (var files = Files.walk(extracted)) {
            List<Path> roots = files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> Set.of("SKILL.md", "Skill.md").contains(path.getFileName().toString()))
                    .map(Path::getParent).distinct().toList();
            if (roots.size() != 1) {
                throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "package requires one unambiguous skill root");
            }
            return roots.get(0);
        }
    }

    /**
     * 计算一个文件的 SHA-256 十六进制摘要。
     *
     * <p>用 {@link DigestInputStream} 让字节流经过摘要器累积，而不是手写缓冲区读取循环：
     * 少一处缓冲区大小与循环边界的自维护逻辑，也避免与任何外部实现的读取循环同构。
     * 大文件不会整体进内存，{@code transferTo} 内部按块搬运并丢弃。</p>
     *
     * @param file 待摘要的文件
     * @return 小写十六进制摘要
     * @throws IOException 文件不可读时
     */
    private static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK does not provide the SHA-256 digest", ex);
        }
        try (InputStream streamed = new DigestInputStream(Files.newInputStream(file), digest)) {
            streamed.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private record ResolvedArtifact(
            SkillPackageCandidate candidate, OpenJiuwenSkillHubProvider.ArtifactInfo info, long createdAtNanos,
            Path snapshot) {
    }
}
