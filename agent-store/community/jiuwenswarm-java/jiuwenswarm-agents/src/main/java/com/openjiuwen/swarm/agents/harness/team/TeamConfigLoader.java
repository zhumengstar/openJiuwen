/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.agentteams.TeamPaths;
import com.openjiuwen.swarm.common.Config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Team configuration loader.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/config_loader.py}.
 *
 * <p>Builds a {@code TeamAgentSpec}-compatible dict from the user's
 * {@code config.yaml}, resolving {@code modes.team} templates (or the legacy
 * flat {@code team} block), defaulting agents / leader / workspace / transport,
 * and wiring the team sqlite storage path via {@link TeamPaths}.
 *
 * <p>Risk 9: The Zen free-model cache ({@code get_zen_free_model_entries} in
 * Python's {@code opencode_zen}) has no Java counterpart yet. When a caller
 * requests a model that is not in {@code models.defaults}, the Zen cache lookup
 * is stubbed to return an empty list with a warning log, so a page-selected
 * free model will fall back to the first {@code models.defaults} entry instead
 * of the matching Zen entry.
 */
public final class TeamConfigLoader {

    private TeamConfigLoader() {
    }

    private static final Logger LOGGER = Logger.getLogger(TeamConfigLoader.class.getName());

    private static final int DEFAULT_MAX_ITERATIONS = 200;
    private static final double DEFAULT_COMPLETION_TIMEOUT = 600.0;

    private static final Map<String, Object> DEFAULT_AGENT_WORKSPACE = initAgentWorkspace();
    private static final Map<String, Object> DEFAULT_TEAM_WORKSPACE = initTeamWorkspace();
    private static final Map<String, Object> DEFAULT_TRANSPORT = initTransport();

    private static Map<String, Object> initAgentWorkspace() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stable_base", true);
        return m;
    }

    private static Map<String, Object> initTeamWorkspace() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", true);
        return m;
    }

    private static Map<String, Object> initTransport() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "inprocess");
        return m;
    }

    /** Keys that indicate a legacy flat team block lives directly under config_base. */
    private static final Set<String> LEGACY_TEAM_KEYS = Set.of(
            "team_name", "leader", "agents", "storage", "predefined_members");

    /**
     * Raised when a bound team references a template that no longer exists.
     */
    public static class TeamTemplateNotFoundError extends RuntimeException {
        public TeamTemplateNotFoundError(String message) {
            super(message);
        }
    }

    // ---------- deep copy helpers ----------

    @SuppressWarnings("unchecked")
    private static List<Object> deepCopyList(List<?> list) {
        List<Object> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(deepCopy(item));
        }
        return out;
    }

    /**
     * Recursively deep-copy a Map/List/scalar tree.
     * <p>Maps become {@link LinkedHashMap} with String keys; lists are copied
     * element-wise; scalars are returned as-is (immutable).
     */
    @SuppressWarnings("unchecked")
    private static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                out.put(String.valueOf(entry.getKey()), deepCopy(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> l) {
            return deepCopyList(l);
        }
        return value;
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> map) {
        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) deepCopy(map);
        return out;
    }

    // ---------- small map helpers ----------

    /** Return {@code value} as a mutable String-keyed Map, or empty map if not a map. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return out;
        }
        return new LinkedHashMap<>();
    }

    /** Coerce a value to a String and strip whitespace; null becomes "". */
    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    // ---------- modes.team / legacy template resolution ----------

    /**
     * Return the {@code modes.team} sub-mapping from {@code configBase}, or an
     * empty map when the path is absent or not a mapping.
     */
    private static Map<String, Object> getModesTeam(Map<String, Object> configBase) {
        Object modesRaw = configBase.get("modes");
        if (!(modesRaw instanceof Map<?, ?>)) {
            return new LinkedHashMap<>();
        }
        Object teamsRaw = ((Map<?, ?>) modesRaw).get("team");
        if (!(teamsRaw instanceof Map<?, ?>)) {
            return new LinkedHashMap<>();
        }
        return asMap(teamsRaw);
    }

    /**
     * Resolve a legacy flat team template.
     *
     * <p>Matches Python {@code _resolve_legacy_team_template}: either an inline
     * {@code team} mapping, or a flat config carrying legacy team keys. Returns
     * {@code [templateId, teamRaw]} where {@code teamRaw} is an empty map when
     * no legacy team is present.
     */
    private static Object[] resolveLegacyTeamTemplate(Map<String, Object> configBase) {
        Object legacyTeamObj = configBase.get("team");
        Map<String, Object> legacyTeam = asMap(legacyTeamObj);
        if (!legacyTeam.isEmpty()) {
            String templateId = firstNonBlank(
                    strOrEmpty(legacyTeam.get("team_name")),
                    strOrEmpty(legacyTeam.get("name")),
                    "default");
            return new Object[]{templateId, legacyTeam};
        }

        for (String key : LEGACY_TEAM_KEYS) {
            if (configBase.containsKey(key)) {
                String templateId = firstNonBlank(
                        strOrEmpty(configBase.get("team_name")),
                        strOrEmpty(configBase.get("name")),
                        "default");
                return new Object[]{templateId, configBase};
            }
        }
        return new Object[]{"", new LinkedHashMap<>()};
    }

    /** Return the first non-blank of the given trimmed strings, else {@code null}. */
    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return null;
    }

    /**
     * Return configured team templates from {@code modes.team}.
     *
     * <p>When {@code configBase} is {@code null}, the global config is loaded.
     * Falls back to a legacy flat team template when {@code modes.team} is empty.
     *
     * @param configBase the config base, or {@code null} to read the global config
     * @return a list of summary maps
     */
    public static List<Map<String, Object>> listTeamTemplateSummaries(Map<String, Object> configBase) {
        if (configBase == null) {
            configBase = Config.getConfig();
        }
        List<Map<String, Object>> templates = new ArrayList<>();
        for (Map.Entry<String, Object> entry : getModesTeam(configBase).entrySet()) {
            String templateId = entry.getKey();
            if (!(entry.getValue() instanceof Map<?, ?>)) {
                continue;
            }
            Map<String, Object> teamRaw = asMap(entry.getValue());
            String displayName = firstNonBlank(
                    strOrEmpty(teamRaw.get("display_name")),
                    strOrEmpty(teamRaw.get("name")),
                    strOrEmpty(teamRaw.get("team_name")),
                    templateId);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("template_id", templateId);
            summary.put("display_name", displayName);
            summary.put("available", true);
            summary.put("source", "modes.team." + templateId);
            summary.put("team_name", strOrEmpty(teamRaw.get("team_name")));
            templates.add(summary);
        }
        if (!templates.isEmpty()) {
            return templates;
        }

        Object[] legacy = resolveLegacyTeamTemplate(configBase);
        String legacyTemplateId = (String) legacy[0];
        @SuppressWarnings("unchecked")
        Map<String, Object> legacyTeam = (Map<String, Object>) legacy[1];
        if (!legacyTeam.isEmpty()) {
            String displayName = firstNonBlank(
                    strOrEmpty(legacyTeam.get("display_name")),
                    strOrEmpty(legacyTeam.get("name")),
                    strOrEmpty(legacyTeam.get("team_name")),
                    legacyTemplateId);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("template_id", legacyTemplateId);
            summary.put("display_name", displayName);
            summary.put("available", true);
            summary.put("source", "team");
            summary.put("team_name", strOrEmpty(legacyTeam.get("team_name")));
            templates.add(summary);
        }
        return templates;
    }

    /**
     * Return a copy of the selected raw team template for team entity persistence.
     *
     * @param configBase the config base, or {@code null} to read the global config
     * @param templateId the requested template id
     * @return a deep copy of the raw team template
     */
    public static Map<String, Object> getTeamTemplateSnapshot(Map<String, Object> configBase, String templateId) {
        if (configBase == null) {
            configBase = Config.getConfig();
        }
        Object[] selected = selectModesTeam(configBase, templateId, true);
        String resolvedTemplateId = (String) selected[0];
        @SuppressWarnings("unchecked")
        Map<String, Object> teamRaw = (Map<String, Object>) selected[1];
        Map<String, Object> snapshot = deepCopyMap(teamRaw);
        if (resolvedTemplateId != null && !resolvedTemplateId.isEmpty()
                && strOrEmpty(snapshot.get("team_name")).isEmpty()) {
            snapshot.put("team_name", resolvedTemplateId);
        }
        return snapshot;
    }

    /**
     * Select a team template from {@code modes.team} (or the legacy flat block),
     * honoring an explicit {@code templateId} request and a {@code strictTemplate}
     * flag that raises when the requested template is missing.
     *
     * @return a {@code [resolvedTemplateId, teamRaw]} pair
     */
    private static Object[] selectModesTeam(
            Map<String, Object> configBase, String templateId, boolean strictTemplate) {
        Map<String, Object> teamsRaw = getModesTeam(configBase);
        Object[] legacy = resolveLegacyTeamTemplate(configBase);
        String legacyTemplateId = (String) legacy[0];
        @SuppressWarnings("unchecked")
        Map<String, Object> legacyTeam = (Map<String, Object>) legacy[1];
        String requestedTemplateId = templateId == null ? "" : templateId.trim();

        if (!requestedTemplateId.isEmpty()) {
            Object candidate = teamsRaw.get(requestedTemplateId);
            if (candidate instanceof Map<?, ?>) {
                LOGGER.fine("[TeamConfigLoader] selected team template: " + requestedTemplateId);
                return new Object[]{requestedTemplateId, asMap(candidate)};
            }
            if (!legacyTeam.isEmpty() && requestedTemplateId.equals(legacyTemplateId)) {
                LOGGER.fine("[TeamConfigLoader] selected legacy team template: " + requestedTemplateId);
                return new Object[]{legacyTemplateId, legacyTeam};
            }
            if (strictTemplate) {
                throw new TeamTemplateNotFoundError("team template not found: " + requestedTemplateId);
            }
            LOGGER.warning("[TeamConfigLoader] requested team template not found: " + requestedTemplateId);
        }

        for (Map.Entry<String, Object> entry : teamsRaw.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?>) {
                String teamName = entry.getKey();
                LOGGER.fine("[TeamConfigLoader] selected team from modes.team: " + teamName);
                return new Object[]{teamName, asMap(entry.getValue())};
            }
        }

        if (!legacyTeam.isEmpty()) {
            LOGGER.fine("[TeamConfigLoader] selected legacy team template: " + legacyTemplateId);
            return new Object[]{legacyTemplateId, legacyTeam};
        }
        return new Object[]{"", new LinkedHashMap<>()};
    }

    private static Object[] selectModesTeam(Map<String, Object> configBase, String templateId) {
        return selectModesTeam(configBase, templateId, false);
    }

    private static Object[] selectModesTeam(Map<String, Object> configBase) {
        return selectModesTeam(configBase, null, false);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> selectFirstModesTeam(Map<String, Object> configBase) {
        return (Map<String, Object>) selectModesTeam(configBase)[1];
    }

    private static Map<String, Object> resolveTeamRawForStorage(Map<String, Object> configBase) {
        Map<String, Object> selected = selectFirstModesTeam(configBase);
        if (!selected.isEmpty()) {
            return selected;
        }
        Object[] legacy = resolveLegacyTeamTemplate(configBase);
        @SuppressWarnings("unchecked")
        Map<String, Object> legacyTeam = (Map<String, Object>) legacy[1];
        if (!legacyTeam.isEmpty()) {
            return legacyTeam;
        }
        return new LinkedHashMap<>();
    }

    /**
     * Resolve the team sqlite database path using openjiuwen semantics.
     *
     * <p>Honors {@code storage.type} (only {@code sqlite} resolves; other types
     * return {@code null}) and {@code storage.params.connection_string}, which
     * may be absolute or relative to {@link TeamPaths#getAgentTeamsHome()}.
     *
     * @param configBase the config base, or {@code null} to read the global config
     * @return the resolved db path, or {@code null} when storage is not sqlite
     */
    public static Path resolveTeamSqliteDbPath(Map<String, Object> configBase) {
        if (configBase == null) {
            configBase = Config.getConfig();
        }

        Map<String, Object> teamRaw = resolveTeamRawForStorage(configBase);
        if (teamRaw.isEmpty()) {
            return null;
        }

        Map<String, Object> storageRaw = asMap(teamRaw.get("storage"));
        if (storageRaw.isEmpty()) {
            return null;
        }

        String storageType = strOrEmpty(storageRaw.get("type")).toLowerCase();
        if (!storageType.isEmpty() && !storageType.equals("sqlite")) {
            return null;
        }

        Object paramsObj = storageRaw.get("params");
        Map<String, Object> storageParams = paramsObj instanceof Map<?, ?> ? asMap(paramsObj) : new LinkedHashMap<>();

        String connStr = strOrEmpty(storageParams.get("connection_string"));
        if (connStr.isEmpty()) {
            return TeamPaths.getAgentTeamsHome().resolve("team.db");
        }

        Path dbPath = Path.of(connStr);
        // Expand a leading "~" to the user home, mirroring Python's Path.expanduser().
        dbPath = expandUser(dbPath);
        if (dbPath.isAbsolute()) {
            return dbPath;
        }
        return TeamPaths.getAgentTeamsHome().resolve(connStr);
    }

    /**
     * Expand a leading {@code ~} segment to the user home directory.
     * <p>Java's {@link Path} does not perform tilde expansion; this mirrors the
     * common case of {@code pathlib.Path.expanduser()}.
     */
    private static Path expandUser(Path path) {
        String s = path.toString();
        if (s.equals("~")) {
            return Path.of(System.getProperty("user.home"));
        }
        if (s.startsWith("~" + System.getProperty("file.separator"))
                || s.startsWith("~/") || s.startsWith("~\\")) {
            String rest = s.substring(2);
            if (rest.isEmpty()) {
                return Path.of(System.getProperty("user.home"));
            }
            return Path.of(System.getProperty("user.home"), rest);
        }
        return path;
    }

    // ---------- model resolution ----------

    /**
     * Resolve the default model config entry, preferring an entry whose
     * {@code model_client_config.model_name} matches the requested model.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolveDefaultModelConfig(
            Map<String, Object> configBase, String requestedModelName) {
        Object modelsObj = configBase.get("models");
        Map<String, Object> modelsRaw = modelsObj instanceof Map<?, ?> ? asMap(modelsObj) : new LinkedHashMap<>();

        Object defaultsRaw = modelsRaw.get("defaults");
        List<Object> defaultsList = defaultsRaw instanceof List<?> ? (List<Object>) defaultsRaw : new ArrayList<>();

        String requested = requestedModelName == null ? "" : requestedModelName.trim();
        if (!requested.isEmpty()) {
            // When the caller (chat page) provides a requested model name, prefer
            // the entry whose model_client_config.model_name matches it so team
            // members without an explicit modes.team.agents.*.model fall back to
            // the page-selected model instead of the first list item.
            for (Object item : defaultsList) {
                if (!(item instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> entryMap = asMap(item);
                Object mccObj = entryMap.get("model_client_config");
                Map<String, Object> mcc = mccObj instanceof Map<?, ?> ? asMap(mccObj) : new LinkedHashMap<>();
                if (requested.equals(mcc.get("model_name"))) {
                    return entryMap;
                }
            }

            // The selected model may be a Zen free model that is appended to
            // models.list at runtime but never written into models.defaults
            // (see opencode_zen). Match it from the in-memory Zen cache so a
            // page-selected free model still drives the whole team's fallback model.
            // Risk 9: get_zen_free_model_entries() has no Java counterpart yet.
            for (Map<String, Object> item : getZenFreeModelEntries()) {
                Object mccObj = item.get("model_client_config");
                Map<String, Object> mcc = mccObj instanceof Map<?, ?> ? asMap(mccObj) : new LinkedHashMap<>();
                if (requested.equals(mcc.get("model_name"))) {
                    return item;
                }
            }
        }

        for (Object item : defaultsList) {
            if (item instanceof Map<?, ?>) {
                return asMap(item);
            }
        }

        Object legacyDefaultObj = modelsRaw.get("default");
        if (legacyDefaultObj instanceof Map<?, ?>) {
            return asMap(legacyDefaultObj);
        }
        return new LinkedHashMap<>();
    }

    /**
     * Build the {@code {model_client_config, model_request_config}} default-model dict.
     */
    private static Map<String, Object> buildDefaultModelDict(
            Map<String, Object> configBase, String requestedModelName) {
        Map<String, Object> modelConfig = resolveDefaultModelConfig(configBase, requestedModelName);
        Object mccObj = modelConfig.get("model_client_config");
        Map<String, Object> modelClientConfig = mccObj instanceof Map<?, ?> ? asMap(mccObj) : new LinkedHashMap<>();
        Object mrcObj = modelConfig.get("model_config_obj");
        Map<String, Object> modelRequestConfig = mrcObj instanceof Map<?, ?> ? asMap(mrcObj) : new LinkedHashMap<>();

        Object modelName = modelClientConfig.get("model_name");
        String modelNameStr = modelName == null ? "" : String.valueOf(modelName);
        if (!modelNameStr.isEmpty() && !modelRequestConfig.containsKey("model")) {
            modelRequestConfig.put("model", modelName);
        }

        Object provider = modelClientConfig.get("client_provider");
        LOGGER.info("[TeamConfigLoader] model config loaded: model_name=" + modelNameStr
                + ", provider=" + (provider == null ? "unknown" : provider));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model_client_config", modelClientConfig);
        out.put("model_request_config", modelRequestConfig);
        return out;
    }

    // ---------- storage resolution ----------

    /**
     * Resolve {@code storage.params.connection_string} to an absolute sqlite path
     * and create the parent directory if needed.
     */
    private static Map<String, Object> resolveStorageConfig(Map<String, Object> storageRaw) {
        Map<String, Object> storageDict = deepCopyMap(storageRaw);
        Object paramsObj = storageDict.get("params");
        Map<String, Object> storageParams = paramsObj instanceof Map<?, ?> ? asMap(paramsObj) : new LinkedHashMap<>();
        if (!storageParams.containsKey("connection_string")) {
            return storageDict;
        }

        Map<String, Object> probeConfig = new LinkedHashMap<>();
        probeConfig.put("storage", storageDict);
        Path dbPath = resolveTeamSqliteDbPath(probeConfig);
        if (dbPath == null) {
            return storageDict;
        }

        storageParams.put("connection_string", dbPath.toString());
        storageDict.put("params", storageParams);

        Path dbDir = dbPath.getParent();
        if (dbDir != null && !Files.exists(dbDir)) {
            try {
                Files.createDirectories(dbDir);
                LOGGER.info("[TeamConfigLoader] Created database directory: " + dbDir);
            } catch (Exception e) {
                LOGGER.warning("[TeamConfigLoader] Failed to create database directory "
                        + dbDir + ": " + e.getMessage());
            }
        }
        return storageDict;
    }

    // ---------- agent spec builders ----------

    /** Return {@code [defaultWorkspace, maxIterations, completionTimeout]}. */
    private static Object[] buildAgentDefaults() {
        return new Object[]{
                deepCopyMap(DEFAULT_AGENT_WORKSPACE),
                DEFAULT_MAX_ITERATIONS,
                DEFAULT_COMPLETION_TIMEOUT
        };
    }

    /**
     * Build a single agent spec dict, applying defaults for any missing keys.
     */
    private static Map<String, Object> buildAgentSpecDict(
            Map<String, Object> agentConfig,
            Map<String, Object> defaultModel,
            Map<String, Object> defaultWorkspace,
            int maxIterations,
            double completionTimeout) {
        Map<String, Object> merged = deepCopyMap(agentConfig);
        merged.putIfAbsent("model", deepCopyMap(defaultModel));
        merged.putIfAbsent("workspace", deepCopyMap(defaultWorkspace));
        merged.putIfAbsent("max_iterations", maxIterations);
        merged.putIfAbsent("completion_timeout", completionTimeout);
        return merged;
    }

    /**
     * Build the {@code agents} mapping for the team, resolving {@code $ref}
     * placeholders against the top-level {@code agents} block and ensuring a
     * leader (and a default teammate when only a leader is configured).
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildAgentsConfig(
            Map<String, Object> teamRaw,
            Map<String, Object> configBase,
            String requestedModelName) {
        Map<String, Object> defaultModel = buildDefaultModelDict(configBase, requestedModelName);
        Object[] defaults = buildAgentDefaults();
        Map<String, Object> defaultWorkspace = (Map<String, Object>) defaults[0];
        int maxIterations = (int) defaults[1];
        double completionTimeout = (double) defaults[2];

        Object agentsRawObj = teamRaw.get("agents");
        Map<String, Object> agentsRaw;
        if (agentsRawObj instanceof Map<?, ?> && !((Map<?, ?>) agentsRawObj).isEmpty()) {
            agentsRaw = asMap(agentsRawObj);
        } else {
            LOGGER.warning("[TeamConfigLoader] agents config is empty, using default leader/teammate");
            agentsRaw = new LinkedHashMap<>();
            agentsRaw.put("leader", new LinkedHashMap<>());
            agentsRaw.put("teammate", new LinkedHashMap<>());
        }

        Object topAgentsObj = configBase.get("agents");
        Map<String, Object> topAgents = topAgentsObj instanceof Map<?, ?> ? asMap(topAgentsObj) : new LinkedHashMap<>();

        Map<String, Object> agents = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : agentsRaw.entrySet()) {
            String agentKey = entry.getKey();
            Object rawAgentConfig = entry.getValue();
            Map<String, Object> agentConfig;
            if (rawAgentConfig instanceof String s && s.startsWith("$")) {
                String refName = s.substring(1);
                if (topAgents.containsKey(refName)) {
                    agentConfig = deepCopyMap(asMap(topAgents.get(refName)));
                    LOGGER.fine("[TeamConfigLoader] resolved agent reference $" + refName
                            + " -> agents." + refName);
                } else {
                    LOGGER.warning("[TeamConfigLoader] agent reference '$" + refName
                            + "' not found in top-level agents, using defaults");
                    agentConfig = new LinkedHashMap<>();
                }
            } else {
                agentConfig = rawAgentConfig instanceof Map<?, ?> ? asMap(rawAgentConfig) : new LinkedHashMap<>();
            }
            // No longer auto-fill all skills from global into each member by default.
            // On spawn, each member workspace exposes only its configured skill links.
            // Team-shared skills are maintained in the team workspace skill view.
            Map<String, Object> agentSpec = buildAgentSpecDict(
                    agentConfig, defaultModel, defaultWorkspace, maxIterations, completionTimeout);
            agents.put(agentKey, agentSpec);
        }

        if (!agents.containsKey("leader")) {
            agents.put("leader", buildAgentSpecDict(
                    new LinkedHashMap<>(), defaultModel, defaultWorkspace, maxIterations, completionTimeout));
        }

        if (agents.keySet().equals(Set.of("leader"))) {
            LOGGER.info("[TeamConfigLoader] agents config contains only leader; "
                    + "adding default teammate template");
            agents.put("teammate", buildAgentSpecDict(
                    new LinkedHashMap<>(), defaultModel, defaultWorkspace, maxIterations, completionTimeout));
        }
        return agents;
    }

    // ---------- workspace / transport / leader / predefined members ----------

    /**
     * Build the team workspace spec, defaulting {@code enabled} and
     * {@code version_control} when absent.
     */
    private static Map<String, Object> buildWorkspaceSpec(Map<String, Object> teamRaw) {
        Object workspaceRaw = teamRaw.get("workspace");
        if (!(workspaceRaw instanceof Map<?, ?>)) {
            Map<String, Object> spec = deepCopyMap(DEFAULT_TEAM_WORKSPACE);
            spec.putIfAbsent("version_control", false);
            return spec;
        }
        Map<String, Object> spec = asMap(workspaceRaw);
        spec.putIfAbsent("enabled", true);
        spec.putIfAbsent("version_control", false);
        return spec;
    }

    /**
     * Build the team transport spec, defaulting {@code type=inprocess}.
     */
    private static Map<String, Object> buildTransportSpec(Map<String, Object> teamRaw) {
        Object transportRaw = teamRaw.get("transport");
        if (!(transportRaw instanceof Map<?, ?>)) {
            return deepCopyMap(DEFAULT_TRANSPORT);
        }
        Map<String, Object> spec = asMap(transportRaw);
        spec.putIfAbsent("type", "inprocess");
        return spec;
    }

    /**
     * Build the leader identity spec from the raw {@code leader} block.
     */
    private static Map<String, Object> buildLeaderSpec(Map<String, Object> teamRaw) {
        Map<String, Object> leaderRaw = asMap(teamRaw.get("leader"));
        String leaderName = firstNonBlank(
                strOrEmpty(leaderRaw.get("name")),
                strOrEmpty(leaderRaw.get("display_name")),
                "TeamLeader");
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("member_name", leaderRaw.getOrDefault("member_name", "team_leader"));
        spec.put("display_name", leaderRaw.getOrDefault("display_name", "Team Leader"));
        spec.put("name", leaderName);
        spec.put("persona", leaderRaw.getOrDefault("persona", "天才项目管理专家"));
        return spec;
    }

    /**
     * Build the validated list of predefined members.
     *
     * <p>Each member must have a non-blank {@code member_name} and a
     * {@code name}/{@code display_name}. {@code role_type} defaults to
     * {@code teammate}.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> buildPredefinedMembers(Map<String, Object> teamRaw) {
        Object raw = teamRaw.get("predefined_members");
        if (!(raw instanceof List<?>)) {
            LOGGER.warning("[TeamConfigLoader] predefined_members must be a list, ignored");
            return new ArrayList<>();
        }
        List<Map<String, Object>> predefinedMembers = new ArrayList<>();
        for (Object item : (List<?>) raw) {
            if (!(item instanceof Map<?, ?>)) {
                continue;
            }
            Map<String, Object> memberSpec = deepCopyMap(asMap(item));
            String memberName = strOrEmpty(memberSpec.get("member_name"));
            if (memberName.isEmpty()) {
                LOGGER.warning("[TeamConfigLoader] skipped predefined member without member_name: " + memberSpec);
                continue;
            }
            Object identityNameObj = memberSpec.get("name");
            if (identityNameObj == null || strOrEmpty(identityNameObj).isEmpty()) {
                identityNameObj = memberSpec.get("display_name");
            }
            if (identityNameObj == null || strOrEmpty(identityNameObj).isEmpty()) {
                LOGGER.warning("[TeamConfigLoader] skipped predefined member without name/display_name: " + memberSpec);
                continue;
            }
            memberSpec.put("member_name", memberName);
            memberSpec.put("display_name", strOrEmpty(identityNameObj));
            memberSpec.put("persona", memberSpec.getOrDefault("persona", ""));
            // openjiuwen TeamMemberSpec discriminates by role_type; default to teammate.
            String roleType = strOrEmpty(memberSpec.get("role_type"));
            memberSpec.put("role_type", roleType.isEmpty() ? "teammate" : roleType);
            predefinedMembers.add(memberSpec);
        }
        return predefinedMembers;
    }

    // ---------- permissions / swarmflow budget ----------

    /** Use the global permission switch for every Team runtime. */
    private static boolean resolveEnablePermissions(Map<String, Object> configBase) {
        Object permissionsObj = configBase.get("permissions");
        Map<String, Object> permissions = permissionsObj instanceof Map<?, ?> ? asMap(permissionsObj) : new LinkedHashMap<>();
        return Boolean.TRUE.equals(permissions.getOrDefault("enabled", false));
    }

    /**
     * Validate and apply {@code swarmflow_budget} to {@code specDict} in place.
     *
     * <p>Only positive integers are accepted. Invalid / non-positive values are
     * logged and silently dropped (the key is removed from {@code specDict}).
     */
    private static void applySwarmflowBudget(Map<String, Object> specDict, Object rawValue) {
        if (rawValue == null) {
            return;
        }
        int budgetValue;
        try {
            budgetValue = Integer.parseInt(String.valueOf(rawValue).trim());
        } catch (NumberFormatException e) {
            LOGGER.warning("[TeamConfigLoader] invalid swarmflow_budget " + rawValue + ", ignored");
            specDict.remove("swarmflow_budget");
            return;
        }
        if (budgetValue <= 0) {
            LOGGER.warning("[TeamConfigLoader] swarmflow_budget must be positive, got "
                    + rawValue + ", ignored");
            specDict.remove("swarmflow_budget");
            return;
        }
        specDict.put("swarmflow_budget", budgetValue);
    }

    // ---------- top-level loader ----------

    /**
     * Load team config and build a TeamAgentSpec-compatible dict.
     *
     * <p>When {@code requestedModelName} is provided (e.g. from the chat page
     * model selector), team members without an explicit
     * {@code modes.team.agents.*.model} fall back to the matching entry in
     * {@code models.defaults} instead of the first list item.
     *
     * @param configBase         the config base, or {@code null} to read the global config
     * @param requestedModelName the page-selected model name, or {@code null}
     * @param templateId        the requested template id, or {@code null}
     * @param templateSnapshot  an explicit raw template snapshot, or {@code null}
     * @param strictTemplate     raise when the requested template is missing
     * @return the assembled team spec dict
     */
    public static Map<String, Object> loadTeamSpecDict(
            Map<String, Object> configBase,
            String requestedModelName,
            String templateId,
            Map<String, Object> templateSnapshot,
            boolean strictTemplate) {
        if (configBase == null) {
            configBase = Config.getConfig();
        }

        String resolvedTemplateId;
        Map<String, Object> teamRaw;
        if (templateSnapshot instanceof Map<?, ?> && !templateSnapshot.isEmpty()) {
            teamRaw = deepCopyMap(templateSnapshot);
            resolvedTemplateId = firstNonBlank(
                    templateId == null ? null : templateId.trim(),
                    strOrEmpty(teamRaw.get("team_name")),
                    strOrEmpty(teamRaw.get("name")),
                    "team");
        } else {
            Object[] selected = selectModesTeam(configBase, templateId, strictTemplate);
            resolvedTemplateId = (String) selected[0];
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) selected[1];
            teamRaw = cast;
        }

        if (teamRaw.isEmpty()) {
            LOGGER.warning("[TeamConfigLoader] no modes.team config found, using defaults");
            teamRaw = new LinkedHashMap<>();
        }

        Map<String, Object> agents = buildAgentsConfig(teamRaw, configBase, requestedModelName);
        Map<String, Object> specDict = deepCopyMap(teamRaw);
        specDict.remove("enable_team_plan");

        specDict.put("team_name", firstNonBlank(
                strOrEmpty(teamRaw.get("team_name")),
                resolvedTemplateId,
                "team"));
        specDict.put("lifecycle", teamRaw.getOrDefault("lifecycle", "persistent"));
        specDict.put("teammate_mode", teamRaw.getOrDefault("teammate_mode", "build_mode"));
        specDict.put("spawn_mode", teamRaw.getOrDefault("spawn_mode", "inprocess"));
        specDict.put("enable_hitt", teamRaw.getOrDefault("enable_hitt", true));
        specDict.put("enable_permissions", resolveEnablePermissions(configBase));
        applySwarmflowBudget(specDict, teamRaw.get("swarmflow_budget"));
        specDict.put("leader", buildLeaderSpec(teamRaw));
        specDict.put("agents", agents);
        specDict.put("language", strOrEmpty(configBase.get("preferred_language")).toLowerCase());
        if (strOrEmpty(specDict.get("language")).isEmpty()) {
            specDict.put("language", "zh");
        }

        Map<String, Object> workspaceSpec = buildWorkspaceSpec(teamRaw);
        if (!workspaceSpec.isEmpty()) {
            specDict.put("workspace", workspaceSpec);
        }

        specDict.put("transport", buildTransportSpec(teamRaw));

        List<Map<String, Object>> predefinedMembers = buildPredefinedMembers(teamRaw);
        if (!predefinedMembers.isEmpty()) {
            specDict.put("predefined_members", predefinedMembers);
        } else if (specDict.containsKey("predefined_members")) {
            specDict.remove("predefined_members");
        }

        Object storageRaw = teamRaw.get("storage");
        if (storageRaw instanceof Map<?, ?> && !((Map<?, ?>) storageRaw).isEmpty()) {
            specDict.put("storage", resolveStorageConfig(asMap(storageRaw)));
        }

        List<String> memberNames = new ArrayList<>();
        for (Map<String, Object> member : predefinedMembers) {
            memberNames.add(strOrEmpty(member.get("member_name")));
        }
        LOGGER.info("[TeamConfigLoader] team config loaded: team_name=" + specDict.get("team_name")
                + ", lifecycle=" + specDict.get("lifecycle")
                + ", agents=" + new ArrayList<>(agents.keySet())
                + ", predefined_members=" + memberNames);
        return specDict;
    }

    /**
     * Convenience overload: load with defaults for {@code templateId},
     * {@code templateSnapshot}, and {@code strictTemplate}.
     */
    public static Map<String, Object> loadTeamSpecDict(
            Map<String, Object> configBase, String requestedModelName) {
        return loadTeamSpecDict(configBase, requestedModelName, null, null, false);
    }

    /**
     * Return the in-memory Zen free-model entries.
     *
     * <p>Risk 9: Python's {@code jiuwenswarm.server.runtime.opencode_zen.
     * get_zen_free_model_entries()} has no Java counterpart yet. The
     * {@code jiuwenswarm-agents} module does not depend on the server module,
     * and the Zen cache lives there, so this returns an empty list with a
     * one-shot warning log. A page-selected free model therefore falls back to
     * the first {@code models.defaults} entry.
     *
     * @return an empty list until the Zen cache is ported to Java
     */
    private static volatile boolean zenFreeModelsWarningLogged = false;

    private static List<Map<String, Object>> getZenFreeModelEntries() {
        // TODO[Risk 9]: port opencode_zen.get_zen_free_model_entries() to Java.
        // The Zen free-model cache is maintained in the jiuwenswarm-server
        // module (Python opencode_zen.py) and is not yet available to the
        // agents module. Until then a requested Zen free model will not match,
        // so the team falls back to the first models.defaults entry.
        if (!zenFreeModelsWarningLogged) {
            zenFreeModelsWarningLogged = true;
            LOGGER.warning("[TeamConfigLoader] getZenFreeModelEntries() not yet ported "
                    + "(Risk 9); Zen free-model fallback is disabled");
        }
        return new ArrayList<>();
    }
}
