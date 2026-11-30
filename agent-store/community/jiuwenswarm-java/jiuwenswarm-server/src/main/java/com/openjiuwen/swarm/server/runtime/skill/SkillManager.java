/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.server.runtime.agent.AgentManager;
import com.openjiuwen.swarm.common.ResourceInstaller;
import com.openjiuwen.swarm.server.runtime.skill.SkillCatalog.Entry;
import com.openjiuwen.swarm.server.runtime.skill.SkillCatalog.SkillCatalogException;
import com.openjiuwen.swarm.server.runtime.skill.SkillCatalog.Source;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Safe local skill catalog and RPC facade.
 *
 * <p>Optional remote marketplace, retrieval, graph, and evolution providers are
 * reported as unavailable until configured. The manager never reports queued or
 * successful work that did not actually happen.</p>
 */
public final class SkillManager implements AutoCloseable {
    public static final Duration HTTP_TIMEOUT = Duration.ofSeconds(60);

    private static final Logger LOG = LoggerFactory.getLogger(SkillManager.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private static final String VISIBILITY_DIR = ".visibility";
    private static final int WORKERS = 4;
    private static final int QUEUE_CAPACITY = 32;
    private static final ConcurrentMap<Path, ReentrantLock> VISIBILITY_LOCKS = new ConcurrentHashMap<>();

    private final Path workspaceDir;
    private final SkillCatalog catalog;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private volatile Supplier<CompletionStage<Void>> installCompleteHook;

    public SkillManager(String workspaceDir) {
        this(workspaceDir == null ? null : Path.of(workspaceDir));
    }

    public SkillManager(Path workspaceDir) {
        this(workspaceDir, null);
    }

    SkillManager(Path workspaceDir, HttpClient httpClient) {
        this.workspaceDir = workspaceDir == null ? defaultWorkspace() : workspaceDir.toAbsolutePath().normalize();
        this.catalog = new SkillCatalog(this.workspaceDir);
        this.executor = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), new SkillThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.httpClient = httpClient == null
                ? HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).executor(executor).build()
                : httpClient;
    }

    public SkillManager() {
        this((Path) null);
    }

    public Path getWorkspaceDir() {
        return workspaceDir;
    }

    /** Immutable revision identifier captured by team runs for deterministic recovery. */
    public String catalogRevision() {
        return catalog.catalogRevision();
    }

    /** Bind skill revision publication to the authoritative runtime pool. */
    public void bindAgentManager(AgentManager manager) {
        Objects.requireNonNull(manager, "manager");
        catalog.setRevisionListener(revision -> {
            AgentManager.Revisions current = manager.revisions();
            manager.updateRevisions(new AgentManager.Revisions(current.channelPolicy(), current.modelTools(),
                    revision, current.runtime()));
        });
    }

    public void setSkillnetInstallCompleteHook(Supplier<CompletionStage<Void>> hook) {
        installCompleteHook = hook;
    }

    public CompletionStage<Map<String, Object>> handleSkillsList(Map<String, Object> params) {
        return submit(() -> {
            SkillCatalog.Snapshot snapshot = catalog.snapshot();
            return Map.of("revision", snapshot.revision(), "skills",
                    snapshot.entries().stream().map(Entry::toMap).toList());
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsInstalled(Map<String, Object> params) {
        return submit(() -> {
            SkillCatalog.Snapshot snapshot = catalog.snapshot();
            return Map.of("revision", snapshot.revision(), "skills",
                    snapshot.entries().stream().map(Entry::name).toList());
        });
    }

    /** Search the installed catalog without contacting a registry. */
    public CompletionStage<Map<String, Object>> handleSkillsSearch(Map<String, Object> params) {
        return submit(() -> {
            String query = params == null ? "" : String.valueOf(params.getOrDefault("query", ""))
                    .trim().toLowerCase(Locale.ROOT);
            SkillCatalog.Snapshot snapshot = catalog.snapshot();
            List<Map<String, Object>> matches = snapshot.entries().stream()
                    .filter(entry -> query.isEmpty() || entry.name().toLowerCase(Locale.ROOT).contains(query)
                            || entry.description().toLowerCase(Locale.ROOT).contains(query))
                    .map(Entry::toMap).toList();
            return Map.of("revision", snapshot.revision(), "skills", matches);
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsGet(Map<String, Object> params) {
        return submit(() -> {
            Entry entry = catalog.get(requiredText(params, "name"));
            Map<String, Object> result = new LinkedHashMap<>(entry.toMap());
            try {
                result.put("content", Files.readString(catalog.skillsRoot().resolve(entry.name()).resolve("SKILL.md")));
                return Map.copyOf(result);
            } catch (IOException exception) {
                throw new SkillCatalogException("MANIFEST_READ_FAILED", "Unable to read SKILL.md", exception);
            }
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsToggle(Map<String, Object> params) {
        return submit(() -> {
            Object enabled = params == null ? null : params.get("enabled");
            if (!(enabled instanceof Boolean value)) {
                throw new IllegalArgumentException("enabled must be a boolean");
            }
            return catalog.setEnabled(requiredText(params, "name"), value).toMap();
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsImportLocal(Map<String, Object> params) {
        return submit(() -> {
            Path source = Path.of(requiredText(params, "path")).toAbsolutePath().normalize();
            boolean replace = Boolean.TRUE.equals(params.get("force"));
            Entry entry;
            if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
                entry = catalog.installDirectory(source, replace,
                        new Source("local", source.getFileName().toString(), "", "local"));
            } else {
                String checksum = sha256(source);
                entry = catalog.installArchive(source, replace,
                        new Source("local-archive", source.getFileName().toString(), checksum, "local"));
            }
            invokeInstallHook();
            return Map.of("success", true, "skill", entry.toMap(), "revision", catalog.catalogRevision());
        });
    }

    /** Install an explicitly approved HTTPS ZIP with mandatory SHA-256. */
    public CompletionStage<Map<String, Object>> handleSkillsInstall(Map<String, Object> params) {
        return submit(() -> installRemote(params));
    }

    public CompletionStage<Map<String, Object>> handleSkillsInstallBuiltin(Map<String, Object> params) {
        return submit(() -> installBuiltin(requiredText(params, "name"), Boolean.TRUE.equals(params.get("force"))));
    }

    public CompletionStage<Map<String, Object>> handleSkillsUninstall(Map<String, Object> params) {
        return submit(() -> {
            String name = requiredText(params, "name");
            return Map.of("success", catalog.uninstall(name), "name", name,
                    "revision", catalog.catalogRevision());
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsReload(Map<String, Object> params) {
        return handleSkillsList(params).thenApply(result -> {
            Map<String, Object> response = new LinkedHashMap<>(result);
            response.put("success", true);
            return Map.copyOf(response);
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsVisibilityGet(Map<String, Object> params) {
        return submit(() -> visibilityResponse(params, readVisibility(params)));
    }

    public CompletionStage<Map<String, Object>> handleSkillsVisibilitySet(Map<String, Object> params) {
        return submit(() -> {
            Visibility visibility = new Visibility(stringSet(params.get("allow")), stringSet(params.get("deny")));
            Visibility stored = updateVisibility(params, ignored -> visibility);
            return visibilityResponse(params, stored);
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsVisibilityUpdate(Map<String, Object> params) {
        return submit(() -> {
            Visibility next = updateVisibility(params, current -> {
                Set<String> allow = new LinkedHashSet<>(current.allow());
                Set<String> deny = new LinkedHashSet<>(current.deny());
                allow.addAll(stringSet(firstPresent(params, "add_allow", "allow_add")));
                allow.removeAll(stringSet(firstPresent(params, "remove_allow", "allow_remove")));
                deny.addAll(stringSet(firstPresent(params, "add_deny", "deny_add")));
                deny.removeAll(stringSet(firstPresent(params, "remove_deny", "deny_remove")));
                allow.removeAll(deny);
                return new Visibility(allow, deny);
            });
            return visibilityResponse(params, next);
        });
    }

    public CompletionStage<Map<String, Object>> handleSkillsMarketplaceList(Map<String, Object> params) {
        return unavailable("skills.marketplace.list", "No marketplace provider is configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsOnlineSearch(Map<String, Object> params) {
        return unavailable("skills.online_search", "No remote search provider is configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsSkillnetSearch(Map<String, Object> params) {
        return unavailable("skills.skillnet.search", "SkillNet trust policy is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsSkillnetInstall(Map<String, Object> params) {
        return handleSkillsInstall(params);
    }

    public CompletionStage<Map<String, Object>> handleSkillsRetrievalStatus(Map<String, Object> params) {
        return unavailable("skills.retrieval.status", "Skill retrieval provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsRetrievalIndexBuild(Map<String, Object> params) {
        return unavailable("skills.retrieval.index_build", "Skill retrieval provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsRetrievalIndexCancel(Map<String, Object> params) {
        return unavailable("skills.retrieval.index_cancel", "Skill retrieval provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsRetrievalSearch(Map<String, Object> params) {
        return unavailable("skills.retrieval.search", "Skill retrieval provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsRetrievalTree(Map<String, Object> params) {
        return unavailable("skills.retrieval.tree", "Skill retrieval provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsGraphBuild(Map<String, Object> params) {
        return unavailable("skills.graph.build", "Skill graph provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsGraphStatus(Map<String, Object> params) {
        return unavailable("skills.graph.status", "Skill graph provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsGraphGet(Map<String, Object> params) {
        return unavailable("skills.graph.get", "Skill graph provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsGraphCancel(Map<String, Object> params) {
        return unavailable("skills.graph.cancel", "Skill graph provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsEvolutionStatus(Map<String, Object> params) {
        return unavailable("skills.evolution.status", "Skill evolution provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsEvolutionGet(Map<String, Object> params) {
        return unavailable("skills.evolution.get", "Skill evolution provider is not configured");
    }

    public CompletionStage<Map<String, Object>> handleSkillsEvolutionSave(Map<String, Object> params) {
        return unavailable("skills.evolution.save", "Skill evolution provider is not configured");
    }

    public SkillCatalog.Snapshot snapshot() {
        return catalog.snapshot();
    }

    public Path resolveSkillsRoot() {
        return catalog.skillsRoot();
    }

    public Map<String, Map<String, Object>> readInstalledSkills() {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        catalog.snapshot().entries().forEach(entry -> result.put(entry.name(), entry.toMap()));
        return Map.copyOf(result);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private Map<String, Object> installRemote(Map<String, Object> params) {
        if (!Boolean.TRUE.equals(params.get("approved"))) {
            throw new SkillCatalogException("APPROVAL_REQUIRED", "Remote installation requires explicit approval");
        }
        String expected = requiredText(params, "checksum_sha256").toLowerCase(Locale.ROOT);
        if (!expected.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("checksum_sha256 must contain 64 hexadecimal characters");
        }
        URI uri = URI.create(requiredText(params, "url"));
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new SkillCatalogException("SOURCE_REJECTED", "Remote source must be an HTTPS URL");
        }
        try {
            Files.createDirectories(catalog.skillsRoot());
            Path archive = Files.createTempFile(catalog.skillsRoot(), ".download-", ".zip");
            try {
                downloadBounded(uri, archive);
                String actual = sha256(archive);
                if (!MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        actual.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                    throw new SkillCatalogException("CHECKSUM_MISMATCH", "Downloaded checksum does not match");
                }
                Entry entry = catalog.installArchive(archive, Boolean.TRUE.equals(params.get("force")),
                        new Source("remote", uri.getHost(), actual, "approved"));
                invokeInstallHook();
                return Map.of("success", true, "skill", entry.toMap(), "revision", catalog.catalogRevision());
            } finally {
                Files.deleteIfExists(archive);
            }
        } catch (IOException exception) {
            throw new SkillCatalogException("DOWNLOAD_FAILED", "Unable to download approved skill", exception);
        }
    }

    private Map<String, Object> installBuiltin(String name, boolean replace) {
        String safeName = SkillCatalog.requireName(name);
        Path staging = workspaceDir.resolve(".builtin-" + UUID.randomUUID()).normalize();
        if (!staging.startsWith(workspaceDir)) {
            throw new SkillCatalogException("PATH_UNSAFE", "Built-in staging path escapes the workspace");
        }
        try {
            ResourceInstaller.InstallReport report = new ResourceInstaller().installTree(
                    "agent/workspace/skills/" + safeName, staging, false);
            if (report.installed().isEmpty()) {
                throw new SkillCatalogException("BUILTIN_NOT_FOUND", "Built-in skill is not available: " + safeName);
            }
            Entry entry = catalog.installDirectory(staging, replace,
                    new Source("builtin", safeName, "", "bundled"));
            invokeInstallHook();
            return Map.of("success", true, "skill", entry.toMap(), "revision", catalog.catalogRevision());
        } catch (IOException exception) {
            throw new SkillCatalogException("BUILTIN_INSTALL_FAILED", "Unable to install built-in skill", exception);
        } finally {
            deleteStaging(staging);
        }
    }

    private void downloadBounded(URI uri, Path target) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(HTTP_TIMEOUT).GET().build();
        try {
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                response.body().close();
                throw new IOException("Remote server returned HTTP " + response.statusCode());
            }
            try (InputStream input = response.body(); var output = Files.newOutputStream(target,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buffer = new byte[8192];
                long copied = 0;
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    copied += read;
                    if (copied > SkillCatalog.MAX_ARCHIVE_BYTES) {
                        throw new SkillCatalogException("ARCHIVE_TOO_LARGE", "Remote archive exceeds size limit");
                    }
                    output.write(buffer, 0, read);
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Remote download was interrupted", exception);
        }
    }

    private Visibility readVisibility(Map<String, Object> params) {
        Path file = visibilityFile(params);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Visibility(Set.of(), Set.of());
        }
        if (Files.isSymbolicLink(file)) {
            throw new SkillCatalogException("PATH_UNSAFE", "Visibility file cannot be a symbolic link");
        }
        try {
            Map<String, Object> raw = MAPPER.readValue(file.toFile(), MAP_TYPE);
            return new Visibility(stringSet(raw.get("allow")), stringSet(raw.get("deny")));
        } catch (IOException exception) {
            throw new SkillCatalogException("VISIBILITY_READ_FAILED", "Unable to read visibility", exception);
        }
    }

    private Visibility updateVisibility(Map<String, Object> params, Function<Visibility, Visibility> update) {
        Path file = visibilityFile(params);
        Path lockPath = file.resolveSibling("." + file.getFileName() + ".lock");
        ReentrantLock jvmLock = VISIBILITY_LOCKS.computeIfAbsent(file.toAbsolutePath().normalize(),
                ignored -> new ReentrantLock());
        jvmLock.lock();
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                Visibility visibility = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                        ? readVisibilityFile(file) : new Visibility(Set.of(), Set.of());
                Visibility next = Objects.requireNonNull(update.apply(visibility), "visibility update");
                Path temporary = file.resolveSibling("." + file.getFileName() + ".tmp-" + UUID.randomUUID());
                try {
                    MAPPER.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), Map.of(
                            "schema_version", 1, "allow", next.allow().stream().sorted().toList(),
                            "deny", next.deny().stream().sorted().toList(), "updated_at", Instant.now().toString()));
                    try {
                        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AtomicMoveNotSupportedException ignoredMove) {
                        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }
                return next;
            }
        } catch (IOException exception) {
            throw new SkillCatalogException("VISIBILITY_WRITE_FAILED", "Unable to write visibility", exception);
        } finally {
            jvmLock.unlock();
        }
    }

    private Map<String, Object> visibilityResponse(Map<String, Object> params, Visibility visibility) {
        Set<String> installed = new LinkedHashSet<>(catalog.snapshot().entries().stream().map(Entry::name).toList());
        Visibility team = "member".equals(visibilityScope(params))
                ? readVisibility(Map.of("scope", "team", "team_name", requiredText(params, "team_name")))
                : new Visibility(Set.of(), Set.of());
        Set<String> effectiveAllow = new LinkedHashSet<>(visibility.allow());
        effectiveAllow.addAll(team.allow());
        Set<String> effectiveDeny = new LinkedHashSet<>(visibility.deny());
        effectiveDeny.addAll(team.deny());
        catalog.snapshot().entries().stream().filter(entry -> !entry.enabled()).map(Entry::name)
                .forEach(effectiveDeny::add);
        Set<String> enabled = effectiveAllow.isEmpty()
                ? new LinkedHashSet<>(installed) : new LinkedHashSet<>(effectiveAllow);
        enabled.retainAll(installed);
        enabled.removeAll(effectiveDeny);
        Set<String> disabled = new LinkedHashSet<>(installed);
        disabled.removeAll(enabled);
        return Map.of("success", true, "scope", visibilityScope(params),
                "allow", visibility.allow().stream().sorted().toList(),
                "deny", visibility.deny().stream().sorted().toList(),
                "enabled_skills", enabled.stream().sorted().toList(),
                "disabled_skills", disabled.stream().sorted().toList());
    }

    private Path visibilityFile(Map<String, Object> params) {
        String scope = visibilityScope(params);
        String team = SkillCatalog.requireName(requiredText(params, "team_name"));
        if ("team".equals(scope)) {
            return catalog.skillsRoot().resolve(VISIBILITY_DIR).resolve("team").resolve(team + ".json");
        }
        String member = SkillCatalog.requireName(requiredText(params, "member_name"));
        return catalog.skillsRoot().resolve(VISIBILITY_DIR).resolve("member").resolve(team).resolve(member + ".json");
    }

    private static Visibility readVisibilityFile(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new SkillCatalogException("PATH_UNSAFE", "Visibility file cannot be a symbolic link");
        }
        Map<String, Object> raw = MAPPER.readValue(file.toFile(), MAP_TYPE);
        return new Visibility(stringSet(raw.get("allow")), stringSet(raw.get("deny")));
    }

    private static Object firstPresent(Map<String, Object> params, String preferred, String compatibility) {
        return params.containsKey(preferred) ? params.get(preferred) : params.get(compatibility);
    }

    private static void deleteStaging(Path staging) {
        if (!Files.exists(staging, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(staging)) {
            return;
        }
        try (var paths = Files.walk(staging)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException exception) {
            LOG.warn("Unable to remove owned built-in staging directory: {}", exception.getMessage());
        }
    }

    private void invokeInstallHook() {
        Supplier<CompletionStage<Void>> hook = installCompleteHook;
        if (hook != null) {
            hook.get().toCompletableFuture().join();
        }
    }

    private <T> CompletionStage<T> submit(Supplier<T> operation) {
        try {
            return CompletableFuture.supplyAsync(operation, executor);
        } catch (RejectedExecutionException exception) {
            return CompletableFuture.failedFuture(
                    new SkillCatalogException("SKILL_MANAGER_BUSY", "Skill manager queue is full", exception));
        }
    }

    private static CompletionStage<Map<String, Object>> unavailable(String capability, String detail) {
        return CompletableFuture.failedFuture(new SkillCapabilityUnavailableException(capability, detail));
    }

    private static String visibilityScope(Map<String, Object> params) {
        String scope = params == null ? "" : String.valueOf(params.getOrDefault("scope", "member"));
        if (!scope.equals("member") && !scope.equals("team")) {
            throw new IllegalArgumentException("scope must be member or team");
        }
        return scope;
    }

    private static String requiredText(Map<String, Object> params, String key) {
        Object value = params == null ? null : params.get(key);
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(key + " is required");
        }
        return text;
    }

    private static Set<String> stringSet(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object item : values) {
            result.add(SkillCatalog.requireName(String.valueOf(item)));
        }
        return Set.copyOf(result);
    }

    private static String sha256(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                input.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException exception) {
            throw new SkillCatalogException("SOURCE_READ_FAILED", "Unable to read skill source", exception);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    private static Path defaultWorkspace() {
        String configured = System.getenv("JIUWENSWARM_DATA_DIR");
        Path root = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".jiuwenswarm-java") : Path.of(configured);
        return root.resolve("agent").resolve("workspace");
    }

    private record Visibility(Set<String> allow, Set<String> deny) {
        private Visibility {
            allow = Set.copyOf(allow);
            deny = Set.copyOf(deny);
        }
    }

    /** Typed error for an optional provider that has not been configured. */
    public static final class SkillCapabilityUnavailableException extends RuntimeException {
        private final String capability;

        public SkillCapabilityUnavailableException(String capability, String message) {
            super(message);
            this.capability = capability;
        }

        public String capability() {
            return capability;
        }
    }

    private static final class SkillThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "jiuwenswarm-skill-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
