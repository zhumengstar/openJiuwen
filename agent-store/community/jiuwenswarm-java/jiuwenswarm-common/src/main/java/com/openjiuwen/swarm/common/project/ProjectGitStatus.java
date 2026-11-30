/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Python-compatible read-only Git status used by the WebUI code-mode controls. */
public record ProjectGitStatus(
        boolean git,
        String repoRoot,
        String branch,
        String head,
        boolean detached,
        boolean transientState,
        String upstream,
        boolean dirty,
        int staged,
        int unstaged,
        int untracked,
        int conflicted,
        List<String> localBranches,
        List<String> remoteBranches,
        double generatedAt) {

    /** Build the public WebUI payload without exposing command output or local credentials. */
    public Map<String, Object> toPayload(ProjectMetadata project) {
        Map<String, Object> repo = new LinkedHashMap<>();
        repo.put("is_git", git);
        repo.put("repo_root", emptyToNull(repoRoot));
        repo.put("branch", emptyToNull(branch));
        repo.put("head", emptyToNull(head));
        repo.put("detached", detached);
        repo.put("transient", transientState);
        repo.put("upstream", emptyToNull(upstream));
        Map<String, Object> tree = Map.of("is_dirty", dirty, "staged", staged,
                "unstaged", unstaged, "untracked", untracked, "conflicted", conflicted);
        Map<String, Object> branches = new LinkedHashMap<>();
        branches.put("current", emptyToNull(branch));
        branches.put("locals", localBranches);
        branches.put("remotes", remoteBranches);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("project_id", project.projectId());
        payload.put("project_name", project.name());
        payload.put("project_dir", project.projectDir());
        payload.put("work_mode", project.workMode());
        payload.put("repo", repo);
        payload.put("working_tree", tree);
        payload.put("branches", branches);
        payload.put("generated_at", generatedAt);
        return payload;
    }

    /** Build the compact snapshot persisted with project metadata. */
    public Map<String, Object> toSnapshot() {
        return Map.of("enabled", git, "repo_root", repoRoot, "branch", branch,
                "status", git ? "ready" : "not_initialized", "is_dirty", dirty,
                "detected_at", generatedAt);
    }

    private static Object emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
