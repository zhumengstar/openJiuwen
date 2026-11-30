/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm;

import com.openjiuwen.swarm.agents.harness.ObservabilityRuntime;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Swarm team-spec enrichment entry point.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/assembly.py}.
 *
 * <p>{@code enrichTeamSpecForSwarm} is the single seam between the platform and
 * the provider-based assembly. Given a {@code TeamAgentSpec} it:
 * <ul>
 *   <li>registers all swarm providers / rail types (idempotent),</li>
 *   <li>points openjiuwen's single Skill library at the platform-owned directory,</li>
 *   <li>builds the per-team base {@link SwarmBuildContext},</li>
 *   <li>rewrites each present member spec ("leader" / "teammate") with its
 *       config-sourced rails and tools, and</li>
 *   <li>attaches the base context to {@code spec.buildContext}.</li>
 * </ul>
 *
 * <p>Risk 9: many APIs referenced here (TeamAgentSpec, TransportSpec,
 * configure_global_skills_dir, build_member_deep_agent_spec,
 * build_enabled_mcp_server_configs) are not yet available in agent-core-java.
 * The enrichment logic is translated but key steps are stubbed with TODO
 * comments and SLF4J warnings.
 */
public final class SwarmAssembly {

    private static final Logger log = LoggerFactory.getLogger(SwarmAssembly.class);

    /** Member roles enriched in place, in deterministic order. */
    private static final String[] MEMBER_ROLES = {"leader", "teammate"};

    private SwarmAssembly() {
    }

    /**
     * Resolve the Gateway relay used by external CLI team members.
     *
     * @param channelId raw channel id (may be null)
     * @return WebSocket URL for team event relay
     */
    public static String externalTeamPublishUrl(String channelId) {
        String configuredUrl = System.getenv("TEAM_EVENT_GATEWAY_WS_URL");
        if (configuredUrl != null && !configuredUrl.trim().isEmpty()) {
            return configuredUrl.trim();
        }

        String channel = channelId != null ? channelId.trim().toLowerCase() : "web";
        if ("tui".equals(channel)) {
            String port = System.getenv("GATEWAY_PORT");
            if (port == null || port.trim().isEmpty()) {
                port = "19002";
            }
            return "ws://127.0.0.1:" + port + "/tui";
        }

        String port = System.getenv("WEB_PORT");
        if (port == null || port.trim().isEmpty()) {
            port = "18999";
        }
        String path = System.getenv("WEB_PATH");
        if (path == null || path.trim().isEmpty()) {
            path = "/ws";
        } else {
            path = path.trim();
            if (path.isEmpty()) {
                path = "/ws";
            }
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        return "ws://127.0.0.1:" + port + path;
    }

    /**
     * Give cross-process CLI members a live event path back to Gateway.
     *
     * <p>Risk 9: TeamAgentSpec.external_transport / TransportSpec not yet available
     * in agent-core-java. Uses reflection to set the field if present.
     *
     * @param spec      the team agent spec
     * @param channelId raw channel id
     */
    public static void ensureExternalTeamTransport(Object spec, String channelId) {
        // Risk 9: spec.external_transport / TransportSpec not available
        // Try reflection to check/set external_transport
        Object existing = getField(spec, "external_transport");
        if (existing == null) {
            existing = getField(spec, "externalTransport");
        }
        if (existing != null) {
            return;
        }

        String publishUrl = externalTeamPublishUrl(channelId);

        // TODO Risk 9: TransportSpec not available in agent-core-java
        // spec.external_transport = TransportSpec(type="hybrid", params={...})
        log.warn("[swarm.assembly] ensureExternalTeamTransport stubbed (risk 9) — " +
                "TransportSpec not available, publishUrl={}", publishUrl);

        // Try to set via reflection if the spec has a setter
        Map<String, Object> transportParams = new LinkedHashMap<>();
        // teamName would come from spec.team_name
        Object teamName = getField(spec, "team_name");
        if (teamName == null) {
            teamName = getField(spec, "teamName");
        }
        transportParams.put("team_name", teamName != null ? teamName : "");
        transportParams.put("external_publish_url", publishUrl);

        Map<String, Object> transportSpec = new LinkedHashMap<>();
        transportSpec.put("type", "hybrid");
        transportSpec.put("params", transportParams);

        setField(spec, "external_transport", transportSpec);
        setField(spec, "externalTransport", transportSpec);

        log.info("[swarm.assembly] configured external team relay " +
                        "(team={}, channel={}, url={})",
                teamName, channelId != null ? channelId : "web", publishUrl);
    }

    /**
     * Point a member's cwd / project root at the request project directory.
     *
     * <p>Only the working directory moves: the member keeps its own workspace
     * for artifacts. When worktree isolation is on, AgentConfigurator overrides
     * cwd again with the member worktree.
     *
     * @param memberSpec the member spec to update
     * @param projectDir the project directory
     * @return the updated member spec
     */
    public static Object withProjectCwd(Object memberSpec, String projectDir) {
        String projectRoot = projectDir != null ? projectDir.trim() : "";
        if (projectRoot.isEmpty()) {
            return memberSpec;
        }
        // Risk 9: member_spec.model_copy(update={"cwd": ..., "project_root": ...})
        // In Java, use reflection to set fields
        setField(memberSpec, "cwd", projectRoot);
        setField(memberSpec, "project_root", projectRoot);
        setField(memberSpec, "cwd", projectRoot);
        setField(memberSpec, "projectRoot", projectRoot);
        return memberSpec;
    }

    /**
     * Enrich the spec in place for provider-based swarm assembly.
     *
     * <p>Registers swarm providers, builds the per-team base context, rewrites
     * the present member specs with their config-sourced capabilities, and
     * attaches the base context to the spec. Modifies spec in place.
     *
     * @param spec             the TeamAgentSpec to enrich (mutated in place)
     * @param sessionId        active session id
     * @param mode             request mode (e.g. "team")
     * @param projectDir       resolved project directory, if any
     * @param trustedDirs      directories the client declared as trusted
     * @param requestId        originating request id, if any
     * @param channelId        raw channel id from the request, if any
     * @param requestMetadata  request metadata mapping
     */
    @SuppressWarnings("unchecked")
    public static void enrichTeamSpecForSwarm(
            Object spec,
            String sessionId,
            String mode,
            String projectDir,
            List<String> trustedDirs,
            String requestId,
            String channelId,
            Map<String, Object> requestMetadata) {

        SwarmRegistry.registerSwarmProviders();
        ensureExternalTeamTransport(spec, channelId);

        // Point openjiuwen's single Skill library at the platform-owned directory
        java.nio.file.Path skillsLibrary = Paths.getAgentSkillsDir();
        // TODO Risk 9: configure_global_skills_dir not available in agent-core-java
        log.warn("[swarm.assembly] configure_global_skills_dir stubbed (risk 9): {}", skillsLibrary);

        Map<String, Object> config = Config.getConfig();

        // Resolve team workspace root
        Object workspace = getField(spec, "workspace");
        String teamWsRoot = null;
        if (workspace != null) {
            Object rootPath = getField(workspace, "root_path");
            if (rootPath == null) {
                rootPath = getField(workspace, "rootPath");
            }
            if (rootPath != null && !rootPath.toString().isEmpty()) {
                teamWsRoot = rootPath.toString();
            }
        }
        if (teamWsRoot == null || teamWsRoot.isEmpty()) {
            // Fallback: ~/.openjiuwen/teams/<team_name>/team-workspace
            Object teamName = getField(spec, "team_name");
            if (teamName == null) {
                teamName = getField(spec, "teamName");
            }
            String teamNameStr = teamName != null ? teamName.toString() : "default";
            String home = System.getProperty("user.home");
            teamWsRoot = home + "/.openjiuwen/teams/" + teamNameStr + "/team-workspace";
        }

        String teamVisibilityPath = java.nio.file.Paths.get(
                teamWsRoot, "skills-visibility.json").toString();
        String globalSkillsDir = skillsLibrary.toString();

        // Build the per-team base context
        SwarmBuildContext base = new SwarmBuildContext();
        base.setSessionId(sessionId != null ? sessionId : "");
        base.setRequestId(requestId);
        base.setChannelId(channelId);
        base.setChannel(channelId != null ? channelId : "default");
        base.setRequestMetadata(requestMetadata);
        base.setMode(mode != null ? mode : "team");
        base.setProjectDir(projectDir);
        base.setTrustedDirs(trustedDirs);
        base.setDisableTeammateWorktree(channelId != null && "web".equals(channelId.trim().toLowerCase()));
        Object teamName = getField(spec, "team_name");
        if (teamName == null) {
            teamName = getField(spec, "teamName");
        }
        base.setTeamId(teamName != null ? teamName.toString() : "");
        base.setTeamWsRoot(teamWsRoot);
        base.setTeamSkillVisibilityPath(teamVisibilityPath);
        base.setGlobalSkillsDir(globalSkillsDir);
        base.setTrajectorySpanProcessor(ObservabilityRuntime.getTrajectorySpanProcessor());
        base.setConfig(config);

        // TODO Risk 9: build_enabled_mcp_server_configs not available
        List<Map<String, Object>> mcpConfigs = new ArrayList<>();
        log.warn("[swarm.assembly] build_enabled_mcp_server_configs stubbed (risk 9)");

        // Rewrite each present member spec
        for (String role : MEMBER_ROLES) {
            Object agentsObj = getField(spec, "agents");
            if (agentsObj instanceof Map<?, ?> agentsMap) {
                if (agentsMap.containsKey(role)) {
                    Object memberSpec = agentsMap.get(role);
                    // TODO Risk 9: build_member_deep_agent_spec not available
                    // memberSpec = ConfigSpecs.buildMemberDeepAgentSpec(config, mode, role, memberSpec, ...)
                    log.warn("[swarm.assembly] buildMemberDeepAgentSpec stubbed (risk 9) for role={}", role);
                    memberSpec = withProjectCwd(memberSpec, projectDir);
                    ((Map<String, Object>) agentsMap).put(role, memberSpec);
                }
            }
        }

        // Attach the base context to the spec
        setField(spec, "build_context", base);
        setField(spec, "buildContext", base);
        setField(spec, "build_context_seed", base.toSeed());
        setField(spec, "buildContextSeed", base.toSeed());

        // Log enrichment result
        List<String> presentRoles = new ArrayList<>();
        Object agentsObj = getField(spec, "agents");
        if (agentsObj instanceof Map<?, ?> agentsMap) {
            for (String role : MEMBER_ROLES) {
                if (agentsMap.containsKey(role)) {
                    presentRoles.add(role);
                }
            }
        }
        log.info("[swarm.assembly] enriched team spec '{}' (roles={}, session={}, mcps={})",
                teamName, presentRoles, sessionId, mcpConfigs.size());
    }

    // ------------------------------------------------------------------
    // Private reflection helpers
    // ------------------------------------------------------------------

    private static Object getField(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        try {
            java.lang.reflect.Field field = obj.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(obj);
        } catch (NoSuchFieldException e) {
            Class<?> clazz = obj.getClass().getSuperclass();
            while (clazz != null) {
                try {
                    java.lang.reflect.Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(obj);
                } catch (NoSuchFieldException ignored) {
                    clazz = clazz.getSuperclass();
                } catch (IllegalAccessException ignored) {
                    return null;
                }
            }
            return null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static void setField(Object obj, String fieldName, Object value) {
        if (obj == null) {
            return;
        }
        try {
            java.lang.reflect.Field field = obj.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(obj, value);
        } catch (NoSuchFieldException e) {
            Class<?> clazz = obj.getClass().getSuperclass();
            while (clazz != null) {
                try {
                    java.lang.reflect.Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    field.set(obj, value);
                    return;
                } catch (NoSuchFieldException ignored) {
                    clazz = clazz.getSuperclass();
                } catch (IllegalAccessException ignored) {
                    return;
                }
            }
            // Field doesn't exist — silently skip (risk 9 stub)
        } catch (IllegalAccessException ignored) {
            // Silently skip
        }
    }
}
