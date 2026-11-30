/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.repo_auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * GitCode repository authentication helpers.
 *
 * <p>Mirrors Python {@code jiuwenswarm/agents/harness/common/auto_harness/repo_auth/gitcode.py}.
 * The Python module also exposes a {@code _run_git_config_secret} helper that runs a single
 * git config command; here it is folded into {@link #runGitConfigSecret} which is reused by
 * {@link #configureGitcodeAuth}.
 *
 * @since 0.2.5
 */
public final class GitcodeAuth {

    private static final Logger LOG = LoggerFactory.getLogger(GitcodeAuth.class);

    private GitcodeAuth() {
    }

    /**
     * Run a git config command that may contain secrets.
     *
     * <p>Failures are logged at error level without echoing the command arguments, which may
     * include an Authorization header. Returns a {@code (exitCode, stdout, stderr)} triple.
     */
    public static GitConfigResult runGitConfigSecret(List<String> args, Path cwd) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(command);
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        pb.redirectErrorStream(false);
        try {
            Process process = pb.start();
            String stdout = new String(process.getInputStream().readAllBytes());
            String stderr = new String(process.getErrorStream().readAllBytes());
            int code = process.waitFor();
            return new GitConfigResult(code, stdout, stderr);
        } catch (Exception exc) {
            LOG.error("[GitCodeAuth] Secret git config command failed: {}", exc.getMessage());
            return new GitConfigResult(1, "", String.valueOf(exc));
        }
    }

    /** Record for a git config command result: {@code (exitCode, stdout, stderr)}. */
    public record GitConfigResult(int exitCode, String stdout, String stderr) {
    }

    /**
     * Configure non-interactive GitCode auth for agent-run git commands.
     *
     * @param localPath   local repository path (working directory for git)
     * @param username    GitCode username (skipped when blank)
     * @param token       GitCode access token (skipped when blank)
     * @param pushRemote  named push remote; config is only written when non-blank
     */
    public static void configureGitcodeAuth(
            Path localPath, String username, String token, String pushRemote) {
        if (username == null || username.isEmpty() || token == null || token.isEmpty()) {
            return;
        }
        runGitConfigSecret(List.of("config", "credential.helper", ""), localPath);
        runGitConfigSecret(List.of("config", "credential.interactive", "never"), localPath);
        runGitConfigSecret(List.of("config", "--unset-all", "http.https://gitcode.com/.extraheader"), localPath);
        runGitConfigSecret(List.of("config", "push.default", "current"), localPath);
        if (pushRemote != null && !pushRemote.isEmpty()) {
            runGitConfigSecret(List.of("config", "remote.pushDefault", pushRemote), localPath);
        }
    }

    /**
     * Build the git auth environment map from username/token.
     *
     * <p>Convenience method used by the harness service when cloning. Mirrors the Python
     * {@code build_git_auth_env} helper from {@code openjiuwen.rsi.auto_harness.infra.git_auth}.
     *
     * @return a new environment map, or {@code null} when username/token is missing
     */
    public static Map<String, String> buildGitAuthEnv(String username, String token) {
        if (username == null || username.isEmpty() || token == null || token.isEmpty()) {
            return null;
        }
        String credUrl = "https://" + username + ":" + token + "@gitcode.com";
        Map<String, String> env = new java.util.HashMap<>(System.getenv());
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_ASKPASS", "");
        env.put("GIT_CONFIG_KEY_0", "http.https://gitcode.com/.extraheader");
        env.put("GIT_CONFIG_VALUE_0", "Authorization: Basic "
                + java.util.Base64.getEncoder()
                        .encodeToString((username + ":" + token).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        env.put("GIT_CONFIG_COUNT", "1");
        // Provide a credential helper URL for plain https git operations.
        env.put("JIUWEN_GITCODE_URL", credUrl);
        return env;
    }
}
