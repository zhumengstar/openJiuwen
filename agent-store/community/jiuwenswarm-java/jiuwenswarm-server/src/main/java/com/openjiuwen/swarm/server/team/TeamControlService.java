/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.swarm.agents.harness.team.TeamConfigLoader;
import com.openjiuwen.swarm.agents.harness.team.TeamNameGenerator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.server.team.TeamBindingStore.TeamBinding;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Transaction boundary for Python-compatible team binding control RPCs. */
public final class TeamControlService {
    private static final Logger log = LoggerFactory.getLogger(TeamControlService.class);
    private static final int TEAM_NAME_ATTEMPTS = 100;
    private static final int SESSION_LOCK_STRIPES = 64;

    private final TeamBindingStore bindings;
    private final TeamEntityStore entities;
    private final SessionStore sessions;
    private final TeamRunCoordinator runs;
    private final Supplier<Map<String, Object>> configSupplier;
    private final Object[] sessionLocks = new Object[SESSION_LOCK_STRIPES];

    public TeamControlService(TeamBindingStore bindings, TeamEntityStore entities,
            SessionStore sessions, TeamRunCoordinator runs) {
        this(bindings, entities, sessions, runs, Config::getConfig);
    }

    /** Constructor for embedded runtimes that own their effective configuration. */
    public TeamControlService(TeamBindingStore bindings, TeamEntityStore entities,
            SessionStore sessions, TeamRunCoordinator runs, Supplier<Map<String, Object>> configSupplier) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.runs = Objects.requireNonNull(runs, "runs");
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        for (int index = 0; index < sessionLocks.length; index++) {
            sessionLocks[index] = new Object();
        }
    }

    public Map<String, Object> templates() {
        return Map.of("templates", TeamConfigLoader.listTeamTemplateSummaries(config()));
    }

    public Map<String, Object> listBindings() {
        List<Map<String, Object>> teams = new ArrayList<>();
        for (TeamBinding binding : bindings.list()) {
            Map<String, Object> value = new LinkedHashMap<>(binding.toDict());
            TeamEntityStore.TeamEntity entity = entities.get(binding.teamName());
            value.put("team_config_available", entity != null);
            value.put("team_config_path", entity == null ? ""
                    : ".agent_teams/" + binding.teamName() + "/team-workspace/.team-meta/team.yaml");
            value.put("session_count", binding.sessionIds().size());
            value.put("selectable", entity != null && binding.sessionIds().stream()
                    .map(sessions::get).flatMap(java.util.Optional::stream).noneMatch(SessionMetadata::processing));
            value.put("disabled_reason", entity == null ? "team_config_missing" : "");
            teams.add(value);
        }
        return Map.of("teams", teams);
    }

    public Map<String, Object> createBinding(String teamName, String templateId) {
        TeamBinding binding = createBinding(teamName, templateId, config());
        return Map.of("team", binding.toDict());
    }

    /** Generate a unique binding from the first configured template without binding a session. */
    public Map<String, Object> generateBinding(String description) {
        GeneratedBinding generated = generateBinding(description, config());
        return Map.of("team", generated.binding().toDict(), "template", generated.template());
    }

    /**
     * Create and durably bind the default team for the first team-mode chat.
     *
     * <p>The operation is idempotent within this server process. It re-reads metadata while holding a bounded
     * session lock so concurrent first messages cannot create duplicate teams.
     */
    public SessionMetadata ensureAutoTeamBinding(String sessionId, String description) {
        String normalizedSessionId = required(sessionId, "session_id");
        String normalizedDescription = required(description, "description");
        synchronized (sessionLock(normalizedSessionId)) {
            SessionMetadata metadata = sessions.get(normalizedSessionId)
                    .orElseThrow(() -> new TeamControlException("SESSION_NOT_FOUND", "session not found"));
            if (!metadata.teamName().isBlank()) {
                return metadata;
            }
            if (metadata.processing()) {
                throw new TeamControlException("SESSION_BUSY", "session has an active lifecycle");
            }

            GeneratedBinding generated = generateBinding(normalizedDescription, config());
            TeamBinding binding = generated.binding();
            try {
                bindings.bindSession(binding.teamName(), normalizedSessionId);
                SessionMetadata bound = sessions.bindTeam(
                                normalizedSessionId, binding.teamName(), binding.templateId())
                        .orElseThrow(() -> new TeamControlException("SESSION_NOT_FOUND", "session not found"));
                log.info("Auto-created team binding for session: sessionId={}, teamName={}, templateId={}",
                        normalizedSessionId, binding.teamName(), binding.templateId());
                return bound;
            } catch (RuntimeException error) {
                rollbackGeneratedBinding(normalizedSessionId, binding.teamName());
                throw error;
            }
        }
    }

    public Map<String, Object> bindSession(String teamName, String sessionId) {
        SessionMetadata metadata = sessions.get(sessionId)
                .orElseThrow(() -> new TeamControlException("SESSION_NOT_FOUND", "session not found"));
        if (metadata.processing()) {
            throw new TeamControlException("SESSION_BUSY", "session has an active lifecycle");
        }
        if (!entities.exists(teamName)) {
            throw new TeamControlException("NOT_FOUND", "team entity config is missing");
        }
        TeamBinding oldBinding = bindings.list().stream()
                .filter(binding -> binding.sessionIds().contains(sessionId)).findFirst().orElse(null);
        TeamBinding binding = bindings.bindSession(teamName, sessionId);
        try {
            sessions.bindTeam(sessionId, teamName, binding.templateId())
                    .orElseThrow(() -> new TeamControlException("SESSION_NOT_FOUND", "session not found"));
        } catch (RuntimeException error) {
            bindings.unbindSession(sessionId, teamName);
            if (oldBinding != null && !oldBinding.teamName().equals(teamName)) {
                bindings.bindSession(oldBinding.teamName(), sessionId);
            }
            throw error;
        }
        return Map.of("session_id", sessionId, "team_name", binding.teamName(), "mode", "team",
                "team_template_id", binding.templateId(), "team_config_path",
                ".agent_teams/" + binding.teamName() + "/team-workspace/.team-meta/team.yaml",
                "team", binding.toDict());
    }

    public Map<String, Object> delete(String teamName, String requesterId) {
        TeamBinding binding = bindings.get(teamName);
        if (binding == null && !entities.exists(teamName)) {
            throw new TeamControlException("NOT_FOUND", "team not found");
        }
        List<String> sessionIds = binding == null ? List.of() : binding.sessionIds();
        for (String sessionId : sessionIds) {
            SessionMetadata metadata = sessions.get(sessionId).orElse(null);
            if (metadata != null && requesterId != null && !requesterId.isBlank()
                    && !metadata.userId().isBlank() && !requesterId.equals(metadata.userId())) {
                throw new TeamControlException("FORBIDDEN", "team contains a session owned by another user");
            }
            if (metadata != null && metadata.processing()) {
                throw new TeamControlException("SESSION_BUSY", "team has an active session");
            }
        }
        for (String sessionId : sessionIds) {
            runs.closeRun(sessionId, teamName);
            sessions.delete(sessionId);
        }
        entities.deleteTeamDirectory(teamName);
        bindings.delete(teamName);
        return Map.of("team_name", teamName, "session_ids", sessionIds, "deleted", true);
    }

    private TeamBinding createBinding(String teamName, String templateId, Map<String, Object> configBase) {
        String normalizedName = TeamBindingStore.validateName(teamName);
        String normalizedTemplateId = required(templateId, "template_id");
        if (TeamConfigLoader.listTeamTemplateSummaries(configBase).stream()
                .map(template -> String.valueOf(template.getOrDefault("template_id", "")).strip())
                .noneMatch(normalizedTemplateId::equals)) {
            throw new TeamControlException("NOT_FOUND", "template_id not found");
        }
        if (entities.exists(normalizedName)) {
            throw new TeamControlException("CONFLICT", "team_name already exists");
        }
        Map<String, Object> snapshot = TeamConfigLoader.getTeamTemplateSnapshot(configBase, normalizedTemplateId);
        TeamBinding binding = bindings.create(normalizedName, normalizedTemplateId, snapshot);
        try {
            entities.write(binding.teamName(), binding.templateId(), snapshot,
                    memberMetadata(snapshot), Map.of("state", "idle"));
        } catch (RuntimeException error) {
            bindings.delete(binding.teamName());
            throw error;
        }
        return binding;
    }

    private GeneratedBinding generateBinding(String description, Map<String, Object> configBase) {
        String normalizedDescription = required(description, "description");
        List<Map<String, Object>> templates = TeamConfigLoader.listTeamTemplateSummaries(configBase);
        if (templates.isEmpty()) {
            throw new TeamControlException("NOT_FOUND", "no team template configured");
        }
        Map<String, Object> template = templates.getFirst();
        String templateId = required(template.get("template_id"), "template_id");
        String generatedName;
        try {
            generatedName = TeamNameGenerator.generateTeamName(normalizedDescription, configBase, templateId);
        } catch (TeamNameGenerator.TeamNameGenerationError error) {
            throw new TeamControlException("GENERATION_FAILED", error.getMessage());
        }

        for (int index = 0; index < TEAM_NAME_ATTEMPTS; index++) {
            String suffix = index == 0 ? "" : "_" + (index + 1);
            String candidate = generatedName.substring(0, Math.min(generatedName.length(), 64 - suffix.length()))
                    + suffix;
            try {
                return new GeneratedBinding(createBinding(candidate, templateId, configBase), template);
            } catch (TeamControlException error) {
                if (!"CONFLICT".equals(error.code())) {
                    throw error;
                }
            } catch (TeamBindingStore.TeamBindingStoreError error) {
                if (!"CONFLICT".equals(error.getCode())) {
                    throw error;
                }
            }
        }
        throw new TeamControlException("CONFLICT", "unable to allocate a unique team_name");
    }

    private void rollbackGeneratedBinding(String sessionId, String teamName) {
        List<String> failures = new ArrayList<>();
        rollback(() -> bindings.unbindSession(sessionId, teamName), failures);
        rollback(() -> bindings.delete(teamName), failures);
        rollback(() -> entities.deleteTeamDirectory(teamName), failures);
        if (!failures.isEmpty()) {
            log.warn("Auto team binding rollback was incomplete: sessionId={}, teamName={}, errors={}",
                    sessionId, teamName, failures);
        }
    }

    private static void rollback(Runnable action, List<String> failures) {
        try {
            action.run();
        } catch (RuntimeException error) {
            failures.add(error.getMessage());
        }
    }

    private Object sessionLock(String sessionId) {
        return sessionLocks[Math.floorMod(sessionId.hashCode(), sessionLocks.length)];
    }

    private Map<String, Object> config() {
        Map<String, Object> config = configSupplier.get();
        return config == null ? Map.of() : config;
    }

    private static String required(Object value, String field) {
        String normalized = value == null ? "" : String.valueOf(value).strip();
        if (normalized.isEmpty()) {
            throw new TeamControlException("BAD_REQUEST", field + " is required");
        }
        return normalized;
    }

    private record GeneratedBinding(TeamBinding binding, Map<String, Object> template) {
    }

    private static Map<String, Map<String, Object>> memberMetadata(Map<String, Object> snapshot) {
        Object raw = snapshot.get("predefined_members");
        if (!(raw instanceof Iterable<?> predefinedMembers)) {
            return Map.of();
        }
        Map<String, Map<String, Object>> members = new LinkedHashMap<>();
        for (Object value : predefinedMembers) {
            if (value instanceof Map<?, ?> source) {
                Map<String, Object> member = new LinkedHashMap<>();
                source.forEach((key, item) -> member.put(String.valueOf(key), item));
                String memberName = required(member.get("member_name"), "predefined_members.member_name");
                String role = String.valueOf(member.getOrDefault("role_type", "teammate")).strip();
                member.put("role", role.isEmpty() ? "teammate" : role);
                members.put(memberName, Map.copyOf(member));
            }
        }
        return Map.copyOf(members);
    }

    /** Stable control-plane failure. */
    public static final class TeamControlException extends RuntimeException {
        private final String code;

        public TeamControlException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
