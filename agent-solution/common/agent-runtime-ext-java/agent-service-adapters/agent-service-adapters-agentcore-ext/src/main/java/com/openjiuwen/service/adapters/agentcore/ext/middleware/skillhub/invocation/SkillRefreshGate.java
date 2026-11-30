/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.skills.Skill;
import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PreparedSkillPlan;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPathSafety;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Refreshes a complete Agent registry and verifies Core's otherwise silent failures.
 *
 * @since 2026-10-23
 */
public final class SkillRefreshGate {
    private static final WeakIdentityMap<BaseAgent, State> STATES = new WeakIdentityMap<>();

    // Keep discovery equivalent to Core 0.1.17: stop at a skill and skip only these grouping directories.
    private static final Set<String> SCAN_SKIP_DIRS = Set.of("output", "temp", "assets", "node_modules");

    private final LocalSysOpFallback fallback;

    public SkillRefreshGate() {
        this(LocalSysOpFallback.defaults());
    }

    public SkillRefreshGate(LocalSysOpFallback fallback) {
        this.fallback = Objects.requireNonNull(fallback, "fallback");
    }

    public AgentSkillRoots roots(BaseAgent agent) {
        return state(agent).roots;
    }

    /**
     * Marks the agent's business roots dirty so the next refresh re-reads them from disk.
     *
     * @param agent Core agent whose registered roots become stale
     */
    public void markBusinessRootsDirty(BaseAgent agent) {
        roots(agent).markDirty();
    }

    /**
     * Called under the directory publication permit; never traverses a live SkillManager.
     *
     * @param plan prepared plan about to be published
     * @param activeRoot directory the plan will become active
     */
    public void validatePublication(PreparedSkillPlan plan, Path activeRoot) {
        for (State state : STATES.valuesSnapshot()) {
            if (state.activeRoot != null && !normalizeIfPresent(activeRoot).map(state.activeRoot::equals)
                    .orElse(false)) {
                continue;
            }
            validateBusinessRoots(plan.candidateManifest().records(), activeRoot, state.roots);
        }
    }

    private static void validateBusinessRoots(List<LocalSkillRecord> records, Path activeRoot, AgentSkillRoots roots) {
        Path active = normalize(activeRoot);
        Map<String, String> managedNames = new HashMap<>();
        for (LocalSkillRecord record : records) {
            if (managedNames.putIfAbsent(record.localName().toLowerCase(Locale.ROOT), record.skillId()) != null) {
                throw new IllegalStateException("Managed skill name ownership conflict");
            }
        }
        Map<String, Path> businessNames = new HashMap<>();
        for (Path root : roots.paths()) {
            if (root.startsWith(active) || !Files.exists(root)) {
                continue;
            }
            try {
                scanBusinessRoot(root, active, managedNames, businessNames, new HashSet<>());
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot validate business skill ownership before publication", failure);
            }
        }
    }

    private static void scanBusinessRoot(
            Path directory, Path active, Map<String, String> managedNames, Map<String, Path> businessNames,
            Set<Path> visited) throws IOException {
        Path normalized = normalize(directory);
        if (normalized.startsWith(active) || !visited.add(normalized)) {
            return;
        }
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("Symbolic business skill roots are unsupported");
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> entries;
        try (var children = Files.list(directory)) {
            entries = children.sorted().toList();
        }
        if (
                entries.stream()
                .anyMatch(
                path -> path.getFileName().toString().equalsIgnoreCase("SKILL.md")
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            String name = directory.getFileName().toString().toLowerCase(Locale.ROOT);
            Path previous = businessNames.putIfAbsent(name, normalized);
            if (managedNames.containsKey(name) || (previous != null && !previous.equals(normalized))) {
                throw new IllegalStateException("Skill name conflicts with a registered business root");
            }
            return;
        }
        for (Path child : entries) {
            String name = child.getFileName().toString();
            if (!name.startsWith(".") && !SCAN_SKIP_DIRS.contains(name)) {
                scanBusinessRoot(child, active, managedNames, businessNames, visited);
            }
        }
    }

    /**
     * Refreshes the agent's skill registry to the published snapshot and verifies the resulting
     * metadata.
     *
     * @param agent Core agent to refresh
     * @param target published snapshot the registry must match
     * @param completeRoots managed plus business roots that take part in the refresh
     */
    public void refreshAndVerify(BaseAgent agent, PublishedSkillSnapshot target, AgentSkillRoots completeRoots) {
        Objects.requireNonNull(target, "target");
        State state = state(agent);
        synchronized (state) {
            fallback.bindMetadata(agent);
            SkillManager manager = agent.getSkillUtil().getSkillManager();
            Path active = normalize(target.activeRoot());
            state.activeRoot = active;
            completeRoots.register(active, "skillhub");
            Map<String, Skill> independent = collectIndependent(manager, active, completeRoots);
            validateBusinessRoots(target.records(), active, completeRoots);
            long rootsRevision = completeRoots.revision();
            if (state.generation == target.generation() && state.rootsRevision == rootsRevision) {
                return;
            }
            verifyNames(target.records(), independent);
            manager.refreshIncrementally(completeRoots.paths());
            repairPublishedRecords(manager, active, target);
            verifyDeletedManagedSkills(manager, active, target);
            verifyIndependentSkills(manager, independent);
            state.generation = target.generation();
            state.rootsRevision = rootsRevision;
        }
    }

    /**
     * Collects registrations that live outside the managed root so Core's complete-root refresh keeps
     * them.
     *
     * @param manager Core skill manager of the agent
     * @param active managed active root
     * @param completeRoots complete scan roots supplied to Core
     * @return independent skills keyed by their registry name
     */
    private static Map<String, Skill> collectIndependent(
            SkillManager manager, Path active, AgentSkillRoots completeRoots) {
        Map<String, Skill> independent = new HashMap<>();
        for (Skill skill : manager.getAll()) {
            if (skill.getDirectory() != null && !normalize(skill.getDirectory()).startsWith(active)) {
                independent.put(skill.getName(), skill);
                completeRoots.register(skill.getDirectory(), "business");
            }
        }
        return independent;
    }

    /**
     * Repairs every published record that Core did not register or updated with stale metadata.
     *
     * @param manager Core skill manager of the agent
     * @param active managed active root
     * @param target snapshot the registry must match
     */
    private static void repairPublishedRecords(SkillManager manager, Path active, PublishedSkillSnapshot target) {
        for (LocalSkillRecord record : target.records()) {
            Path directory = active.resolve(record.relativePath()).normalize();
            if (!directory.startsWith(active)) {
                throw new IllegalStateException("Published skill path escapes active root");
            }
            if (isMatchingRecord(manager.get(record.localName()), record, directory)) {
                continue;
            }
            try {
                List<Skill> repaired = manager.register(directory, true, false);
                for (Skill skill : repaired) {
                    skill.setUpdateAt(skillMtime(directory));
                }
            } catch (IOException failure) {
                throw new IllegalStateException("Skill registry repair failed: " + record.localName(), failure);
            }
            if (!isMatchingRecord(manager.get(record.localName()), record, directory)) {
                throw new IllegalStateException("Skill registry verification failed: " + record.localName());
            }
        }
    }

    /**
     * Rejects a managed skill that remains registered after the snapshot deleted it.
     *
     * @param manager Core skill manager of the agent
     * @param active managed active root
     * @param target snapshot the registry must match
     */
    private static void verifyDeletedManagedSkills(
            SkillManager manager, Path active, PublishedSkillSnapshot target) {
        Map<String, LocalSkillRecord> expected = new HashMap<>();
        target.records().forEach(record -> expected.put(record.localName(), record));
        for (Skill skill : manager.getAll()) {
            boolean managed = skill.getDirectory() != null && normalize(skill.getDirectory()).startsWith(active);
            if (managed && !expected.containsKey(skill.getName())) {
                throw new IllegalStateException("Deleted managed skill remains registered: " + skill.getName());
            }
        }
    }

    /**
     * Rejects a business registration that Core changed while the managed set was refreshed.
     *
     * @param manager Core skill manager of the agent
     * @param independent business registrations collected before the refresh
     */
    private static void verifyIndependentSkills(SkillManager manager, Map<String, Skill> independent) {
        for (Skill old : independent.values()) {
            Skill actual = manager.get(old.getName());
            boolean unchanged = actual != null
                    && normalizeIfPresent(actual.getDirectory()).equals(normalizeIfPresent(old.getDirectory()))
                    && Objects.equals(actual.getDescription(), old.getDescription());
            if (!unchanged) {
                throw new IllegalStateException("Independent skill changed during refresh: " + old.getName());
            }
        }
    }

    private static void verifyNames(List<LocalSkillRecord> records, Map<String, Skill> independent) {
        Map<String, String> names = new HashMap<>();
        independent.keySet().forEach(name -> names.put(name.toLowerCase(Locale.ROOT), "business"));
        for (LocalSkillRecord record : records) {
            if (names.putIfAbsent(record.localName().toLowerCase(Locale.ROOT), record.skillId()) != null) {
                throw new IllegalStateException("Skill name ownership conflict: " + record.localName());
            }
        }
    }

    private static boolean isMatchingRecord(Skill skill, LocalSkillRecord record, Path directory) {
        return skill != null && Objects.equals(skill.getName(), record.localName())
                && normalizeIfPresent(skill.getDirectory()).equals(Optional.of(directory))
                        && Objects.equals(skill.getDescription(), record.description())
                                && skill.getUpdateAt() == record.skillMdMtime()
                                        && skillMtime(directory) == record.skillMdMtime();
    }

    private static long skillMtime(Path directory) {
        try {
            Path file = new SkillPathSafety()
                    .skillMarkdown(directory);
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot verify skill metadata mtime", failure);
        }
    }

    /**
     * Normalizes a path that must be present.
     *
     * @param path path to normalize, never null
     * @return absolute normalized path
     */
    private static Path normalize(Path path) {
        return Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    }

    /**
     * Normalizes a directory that a Skill may legitimately leave unset.
     *
     * @param path path to normalize, may be null
     * @return absolute normalized path, empty when the input is absent
     */
    private static Optional<Path> normalizeIfPresent(Path path) {
        return Optional.ofNullable(path).map(SkillRefreshGate::normalize);
    }

    private State state(BaseAgent agent) {
        return STATES.computeIfAbsent(Objects.requireNonNull(agent, "agent"), State::new);
    }

    private static final class State {
        private final AgentSkillRoots roots = new AgentSkillRoots();
        private volatile Path activeRoot;
        private long generation = -1;
        private long rootsRevision = -1;
    }
}
