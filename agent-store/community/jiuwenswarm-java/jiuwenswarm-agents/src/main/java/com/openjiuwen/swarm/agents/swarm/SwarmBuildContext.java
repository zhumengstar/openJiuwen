/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runtime build context for swarm provider-based team assembly.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/context.py}.
 *
 * <p>{@code SwarmBuildContext} carries the live, non-serializable jiuwenswarm
 * handles a capability provider needs at build time. It extends openjiuwen's
 * {@code BuildContext} so openjiuwen's {@code setup_agent} can fill the
 * per-member view ({@code memberName} / {@code role} / {@code workspace} /
 * {@code memberCardId}) via {@code derive()} while the platform attaches the
 * per-team/per-process handles.
 *
 * <p>It deliberately holds no parent DeepAgent: team members build from the
 * shared config source ({@code config.yaml}), not by inheriting a pre-built
 * single agent.
 *
 * <p>Risk 9: openjiuwen's {@code BuildContext} base class may not exist in
 * agent-core-java yet. This class is self-contained with all fields from the
 * Python dataclass. When BuildContext is available, this should extend it.
 */
public class SwarmBuildContext {

    // Per-team / per-process fields
    private String sessionId = "";
    private String requestId;
    private String channelId;
    private String channel = "default";
    private Map<String, Object> requestMetadata;
    private String mode = "team";
    private String projectDir;
    private List<String> trustedDirs;
    private boolean disableTeammateWorktree = false;
    private String teamId = "";
    private String teamWsRoot;
    private String teamSkillVisibilityPath;
    private String globalSkillsDir;
    private Object trajectorySpanProcessor;
    private Map<String, Object> config;

    // Per-member fields (filled by setup_agent through derive())
    private String memberName;
    private String role;
    private String language = "cn";
    private Object workspace;
    private String memberCardId;
    private Map<String, Object> extras = new LinkedHashMap<>();

    public SwarmBuildContext() {
    }

    // ------------------------------------------------------------------
    // Getters / Setters
    // ------------------------------------------------------------------

    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId != null ? sessionId : ""; }

    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }

    public String getChannelId() { return channelId; }
    public void setChannelId(String channelId) { this.channelId = channelId; }

    public String getChannel() { return channel; }
    public void setChannel(String channel) { this.channel = channel != null ? channel : "default"; }

    public Map<String, Object> getRequestMetadata() { return requestMetadata; }
    public void setRequestMetadata(Map<String, Object> requestMetadata) { this.requestMetadata = requestMetadata; }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode != null ? mode : "team"; }

    public String getProjectDir() { return projectDir; }
    public void setProjectDir(String projectDir) { this.projectDir = projectDir; }

    public List<String> getTrustedDirs() { return trustedDirs; }
    public void setTrustedDirs(List<String> trustedDirs) { this.trustedDirs = trustedDirs; }

    public boolean isDisableTeammateWorktree() { return disableTeammateWorktree; }
    public void setDisableTeammateWorktree(boolean disableTeammateWorktree) { this.disableTeammateWorktree = disableTeammateWorktree; }

    public String getTeamId() { return teamId; }
    public void setTeamId(String teamId) { this.teamId = teamId != null ? teamId : ""; }

    public String getTeamWsRoot() { return teamWsRoot; }
    public void setTeamWsRoot(String teamWsRoot) { this.teamWsRoot = teamWsRoot; }

    public String getTeamSkillVisibilityPath() { return teamSkillVisibilityPath; }
    public void setTeamSkillVisibilityPath(String teamSkillVisibilityPath) { this.teamSkillVisibilityPath = teamSkillVisibilityPath; }

    public String getGlobalSkillsDir() { return globalSkillsDir; }
    public void setGlobalSkillsDir(String globalSkillsDir) { this.globalSkillsDir = globalSkillsDir; }

    public Object getTrajectorySpanProcessor() { return trajectorySpanProcessor; }
    public void setTrajectorySpanProcessor(Object trajectorySpanProcessor) { this.trajectorySpanProcessor = trajectorySpanProcessor; }

    public Map<String, Object> getConfig() { return config; }
    public void setConfig(Map<String, Object> config) { this.config = config; }

    public String getMemberName() { return memberName; }
    public void setMemberName(String memberName) { this.memberName = memberName; }

    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }

    public String getLanguage() { return language; }
    public void setLanguage(String language) { this.language = language; }

    public Object getWorkspace() { return workspace; }
    public void setWorkspace(Object workspace) { this.workspace = workspace; }

    public String getMemberCardId() { return memberCardId; }
    public void setMemberCardId(String memberCardId) { this.memberCardId = memberCardId; }

    public Map<String, Object> getExtras() { return extras; }
    public void setExtras(Map<String, Object> extras) { this.extras = extras != null ? extras : new LinkedHashMap<>(); }

    // ------------------------------------------------------------------
    // resolve_member_skill_visibility_path
    // ------------------------------------------------------------------

    /**
     * Resolve the current member's Skill visibility metadata file path.
     *
     * <p>Derived rather than stored: the base context is per-team and
     * {@code memberName} / {@code workspace} are only filled per member by
     * {@code setup_agent} through {@code derive()}, so a per-member path
     * could never travel in {@link #toSeed()}.
     *
     * @return the absolute metadata path, or null when neither a workspace nor
     *         a (team, member) identity pair is available
     */
    public String resolveMemberSkillVisibilityPath() {
        String rootPath = null;
        if (workspace != null) {
            // Risk 9: workspace.root_path — use reflection for now
            try {
                java.lang.reflect.Field field = workspace.getClass().getDeclaredField("root_path");
                field.setAccessible(true);
                Object val = field.get(workspace);
                if (val != null) {
                    rootPath = val.toString();
                }
            } catch (Exception e) {
                try {
                    java.lang.reflect.Field field = workspace.getClass().getDeclaredField("rootPath");
                    field.setAccessible(true);
                    Object val = field.get(workspace);
                    if (val != null) {
                        rootPath = val.toString();
                    }
                } catch (Exception ignored) {
                    // no root path available
                }
            }
        }
        if (rootPath != null && !rootPath.isEmpty()) {
            return java.nio.file.Paths.get(rootPath, "skills-visibility.json").toString();
        }
        String memberNameStr = (memberName != null ? memberName.trim() : "");
        if (memberNameStr.isEmpty() || teamId == null || teamId.isEmpty()) {
            return null;
        }
        // Risk 9: ojw_paths.member_skill_visibility_path not available in agent-core-java
        // Fallback: construct path manually
        // ~/.openjiuwen/teams/<team_id>/<member_name>/skills-visibility.json
        String home = System.getProperty("user.home");
        return home + "/.openjiuwen/teams/" + teamId + "/" + memberNameStr + "/skills-visibility.json";
    }

    // ------------------------------------------------------------------
    // to_seed
    // ------------------------------------------------------------------

    /**
     * Export the serializable per-team / per-process fields as a seed.
     *
     * <p>The seed travels on {@code TeamAgentSpec.build_context_seed} across a
     * serialization boundary; {@link #fromSeed} rebuilds the context from it
     * plus locally-sourced non-serializable handles. Per-member fields and the
     * live {@code config} / {@code trajectorySpanProcessor} are excluded.
     *
     * @return a plain mapping of serializable primitives
     */
    public Map<String, Object> toSeed() {
        Map<String, Object> seed = new LinkedHashMap<>();
        seed.put("session_id", sessionId);
        seed.put("request_id", requestId);
        seed.put("channel_id", channelId);
        seed.put("channel", channel);
        seed.put("request_metadata", requestMetadata);
        seed.put("mode", mode);
        seed.put("project_dir", projectDir);
        seed.put("trusted_dirs", trustedDirs != null ? new ArrayList<>(trustedDirs) : null);
        seed.put("disable_teammate_worktree", disableTeammateWorktree);
        seed.put("team_id", teamId);
        seed.put("team_ws_root", teamWsRoot);
        seed.put("team_skill_visibility_path", teamSkillVisibilityPath);
        seed.put("global_skills_dir", globalSkillsDir);
        return seed;
    }

    // ------------------------------------------------------------------
    // from_seed
    // ------------------------------------------------------------------

    /**
     * Rebuild a context from a {@link #toSeed()} mapping plus local handles.
     *
     * @param seed                    the serializable mapping produced by toSeed()
     * @param config                  the receiving process's resolved config mapping
     * @param trajectorySpanProcessor the process-level Team trajectory processor
     * @return a SwarmBuildContext with the seed fields restored
     */
    @SuppressWarnings("unchecked")
    public static SwarmBuildContext fromSeed(
            Map<String, Object> seed,
            Map<String, Object> config,
            Object trajectorySpanProcessor) {

        SwarmBuildContext ctx = new SwarmBuildContext();
        if (seed == null) {
            seed = new LinkedHashMap<>();
        }

        ctx.setSessionId(strOrEmpty(seed.get("session_id")));
        ctx.setRequestId((String) seed.get("request_id"));
        ctx.setChannelId((String) seed.get("channel_id"));
        String ch = (String) seed.get("channel");
        ctx.setChannel(ch != null ? ch : "default");
        ctx.setRequestMetadata((Map<String, Object>) seed.get("request_metadata"));
        String md = (String) seed.get("mode");
        ctx.setMode(md != null ? md : "team");
        ctx.setProjectDir((String) seed.get("project_dir"));
        Object td = seed.get("trusted_dirs");
        if (td instanceof List<?> list) {
            List<String> tdList = new ArrayList<>();
            for (Object item : list) {
                tdList.add(String.valueOf(item));
            }
            ctx.setTrustedDirs(tdList);
        }
        Object dwt = seed.get("disable_teammate_worktree");
        ctx.setDisableTeammateWorktree(Boolean.TRUE.equals(dwt));
        ctx.setTeamId(strOrEmpty(seed.get("team_id")));
        ctx.setTeamWsRoot((String) seed.get("team_ws_root"));
        ctx.setTeamSkillVisibilityPath((String) seed.get("team_skill_visibility_path"));
        ctx.setGlobalSkillsDir((String) seed.get("global_skills_dir"));
        ctx.setTrajectorySpanProcessor(trajectorySpanProcessor);
        ctx.setConfig(config);

        return ctx;
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    private static String strOrEmpty(Object obj) {
        if (obj == null) {
            return "";
        }
        return String.valueOf(obj);
    }
}
