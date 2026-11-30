/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Command execution tools implemented with the {@code @ToolDefinition} style.
 *
 * <p>Java translation of Python {@code jiuwenswarm/agents/harness/common/tools/command_tools.py}.
 *
 * <p>Implements {@code mcp_exec_command}, a cross-platform command runner that
 * supports Windows cmd/PowerShell and macOS/Linux bash/sh, with safety checks,
 * a TUI spawn throttle, shell session process tracking, and output clipping.
 *
 * <p><b>Deferred dependencies</b> — the following Python modules are referenced
 * by the original but not yet available as Java equivalents in agent-core-java,
 * so they are stubbed (each stub logs a warning and returns a safe default):
 * <ul>
 *   <li>{@code openjiuwen.core.sys_operation.shell_process_registry} — the
 *       {@code register_shell_process}/{@code unregister_shell_process}/
 *       {@code terminate_shell_process}/{@code consume_shell_session_cancelled}/
 *       {@code resolve_shell_session_id} functions. No Java counterpart exists
 *       under {@code com.openjiuwen.*}; stubs return {@code null}/{@code false}.</li>
 * </ul>
 *
 * <p>{@code openjiuwen.core.sys_operation.cwd} maps to
 * {@link CwdContext#getCwd()}/{@link CwdContext#getProjectRoot()}/
 * {@link CwdContext#getWorkspace()} in agent-core-java.
 *
 * @since 0.2.5
 */
public class CommandTools {

    private static final Logger LOG = LoggerFactory.getLogger(CommandTools.class);

    /** Max TUI spawns per window per session. */
    public static final int TUI_SPAWN_LIMIT = 3;

    private static final double TUI_SPAWN_WINDOW_SECONDS = 300.0;

    private static final Map<String, List<Double>> TUI_SPAWN_HISTORY = new ConcurrentHashMap<>();
    private static volatile double TUI_SPAWN_LAST_PURGE = 0.0;

    private static final List<Pattern> TUI_SPAWN_PATTERNS = List.of(
            // Direct invocation of the installed binary.
            Pattern.compile("\\bjiuwenswarm-tui(?:\\s|$|['\"])", Pattern.CASE_INSENSITIVE),
            // @microsoft/tui-test runner driving a spec that launches the TUI.
            // We deliberately keep this loose; false positives just mean the agent
            // is asked to slow down on something that *probably* spawns TUIs.
            Pattern.compile("\\bnode\\b[^|;&\\n]*\\.spec\\.ts\\b", Pattern.CASE_INSENSITIVE)
    );

    private static final List<Map.Entry<Pattern, String>> DANGEROUS_COMMAND_PATTERNS = dangerousPatterns();

    private static final List<String> POWERSHELL_TOKENS = List.of(
            "powershell ",
            "powershell.exe ",
            "pwsh ",
            "pwsh.exe ",
            "get-childitem",
            "set-location",
            "remove-item",
            "test-path",
            "join-path",
            "select-object",
            "where-object",
            "foreach-object",
            "invoke-webrequest",
            "invoke-restmethod",
            "out-file",
            "start-process",
            "$env:",
            "$psversiontable",
            "$null",
            "$true",
            "$false"
    );

    private static final Set<String> VALID_SHELL_TYPES = Set.of("auto", "cmd", "powershell", "bash", "sh");

    private static final Pattern POWERSHELL_EXECUTABLE_PATTERN =
            Pattern.compile("^\\s*(?:powershell(?:\\.exe)?|pwsh(?:\\.exe)?)\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern POWERSHELL_COMMAND_ARG_PATTERN =
            Pattern.compile("(?is)(?:^|\\s)-(?:command|c)\\s+(?<script>.+)\\s*$");

    private static final Set<String> POSIX_COMMANDS = Set.of(
            "ls", "grep", "egrep", "fgrep", "cat", "head", "tail", "find", "rm",
            "cp", "mv", "touch", "chmod", "chown", "sed", "awk", "gawk", "cut",
            "sort", "uniq", "wc", "du", "df", "pwd", "which", "mkdir"
    );

    private static final Pattern QUOTED_WINDOWS_PATH_PATTERN =
            Pattern.compile("(?<quote>['\"])(?<path>[A-Za-z]:\\\\[^'\"]+)(\\k<quote>)");

    private static final Pattern UNQUOTED_WINDOWS_PATH_PATTERN =
            Pattern.compile("(?<![\\w/])(?<path>[A-Za-z]:\\\\[^\\s|&;]+)");

    /** Options of {@code git worktree add} that consume the following token as a value. */
    private static final Set<String> WORKTREE_ADD_VALUE_OPTS =
            Set.of("-b", "-B", "--branch", "--no-track");

    /** Cheap prescreen: only commands mentioning {@code worktree add} are worth the full parse. */
    private static final Pattern WORKTREE_ADD_PRESCREEN =
            Pattern.compile("\\bworktree\\s+add\\b", Pattern.CASE_INSENSITIVE);

    /**
     * Exception raised when a blocking command is terminated by user interrupt.
     */
    public static final class CommandCancelled extends RuntimeException {
        /** Serial version UID. */
        private static final long serialVersionUID = 1L;

        /**
         * Construct a {@link CommandCancelled} for the given command.
         *
         * @param command the cancelled command
         */
        public CommandCancelled(String command) {
            super("Command cancelled by user: " + command);
        }
    }

    /**
     * Construct the command tools instance.
     */
    public CommandTools() {
        // stateless beyond the module-level spawn history; instance is cheap.
    }

    // ------------------------------------------------------------------
    // Tool entry point
    // ------------------------------------------------------------------

    /**
     * Execute simple cross-platform command-line command in project workspace.
     *
     * <p>Supports Windows cmd/PowerShell and macOS/Linux bash/sh.
     * Optional shell_type=auto|cmd|powershell|bash|sh.
     * Set background=true to run non-blocking (e.g. start a server);
     * returns immediately on success, error on failure.
     * Set max_output_chars=0 to disable output clipping.
     * Use a larger timeout_seconds for long-running commands.
     * Returns JSON: exit_code/stdout/stderr (blocking) or pid/status (background).
     *
     * @param command          the command string to execute
     * @param timeoutSeconds   maximum execution time in seconds (clamped to env max)
     * @param workdir          working directory (relative to project workspace)
     * @param maxOutputChars   maximum output chars before clipping (0 disables)
     * @param shellType        shell selection hint (auto|cmd|powershell|bash|sh)
     * @param background       when true, run non-blocking and return a pid
     * @return JSON string describing the execution result
     */
    @ToolDefinition(
            name = "mcp_exec_command",
            description = "Execute simple cross-platform command-line command in project workspace. "
                    + "Supports Windows cmd/PowerShell and macOS/Linux bash/sh. "
                    + "Optional shell_type=auto|cmd|powershell|bash|sh. "
                    + "Set background=True to run non-blocking (e.g. start a server); "
                    + "returns immediately on success, error on failure. "
                    + "Set max_output_chars=0 to disable output clipping. "
                    + "Use a larger timeout_seconds for long-running commands. "
                    + "Returns JSON: exit_code/stdout/stderr (blocking) or pid/status (background)."
    )
    public String mcpExecCommand(
            String command,
            int timeoutSeconds,
            String workdir,
            int maxOutputChars,
            String shellType,
            boolean background
    ) {
        String cmd = command == null ? "" : command.trim();
        if (cmd.isEmpty()) {
            return "[ERROR]: command cannot be empty.";
        }

        String blockedReason = checkCommandSafety(cmd);
        if (blockedReason != null) {
            return "[ERROR]: command rejected for safety (" + blockedReason + ").";
        }

        // Guardrail: rate-limit jiuwenswarm-tui spawn loops. Returns a friendly
        // error (not a safety block) so the LLM can recover and pick an
        // alternative path. Bucket is per-session so unrelated sessions don't
        // interfere; resolution falls back to "__global__" when no session id
        // contextvar is set.
        String sessionId = resolveShellSessionId();
        String spawnBlock = enforceTuiSpawnBudget(cmd, sessionId == null ? "" : sessionId);
        if (spawnBlock != null) {
            return "[ERROR]: " + spawnBlock;
        }

        Path resolvedWorkdir;
        try {
            resolvedWorkdir = resolveCommandWorkdir(workdir);
        } catch (Exception e) {
            return "[ERROR]: workdir is outside project workspace.";
        }

        int timeout;
        try {
            timeout = Integer.parseInt(String.valueOf(timeoutSeconds));
        } catch (NumberFormatException e) {
            timeout = 300;
        }
        int maxTimeout;
        try {
            String raw = System.getenv("MCP_EXEC_COMMAND_MAX_TIMEOUT_SECONDS");
            maxTimeout = Integer.parseInt(raw == null ? "600" : raw);
        } catch (NumberFormatException e) {
            maxTimeout = 3600;
        }
        maxTimeout = Math.max(1, maxTimeout);
        timeout = Math.max(1, Math.min(timeout, maxTimeout));

        int maxOut;
        try {
            maxOut = Integer.parseInt(String.valueOf(maxOutputChars));
        } catch (NumberFormatException e) {
            maxOut = 0;
        }
        if (maxOut < 0) {
            maxOut = 0;
        }
        String normalizedShellType = normalizeShellType(shellType);

        if (background) {
            BackgroundResult br;
            try {
                br = runCommandBackground(cmd, resolvedWorkdir, normalizedShellType, 5.0);
            } catch (Exception exc) {
                return "[ERROR]: command failed to start: " + exc;
            }
            if (br.error != null) {
                return "[ERROR]: background command failed: " + br.error;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("command", cmd);
            payload.put("cwd", resolvedWorkdir.toString());
            payload.put("shell_type", normalizedShellType);
            payload.put("resolved_shell", br.resolvedShell);
            payload.put("background", true);
            payload.put("pid", br.pid);
            payload.put("status", "started");
            return stringifyPretty(payload);
        }

        SyncResult result;
        String resolvedShell;
        try {
            SyncResult sr = runCommandSync(cmd, timeout, resolvedWorkdir, normalizedShellType, sessionId);
            result = sr;
            resolvedShell = sr.resolvedShell;
        } catch (CommandCancelled e) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("command", cmd);
            payload.put("cwd", resolvedWorkdir.toString());
            payload.put("shell_type", normalizedShellType);
            payload.put("resolved_shell", normalizedShellType);
            payload.put("exit_code", -1);
            payload.put("stdout", "");
            payload.put("stderr", "[Interrupted] Command cancelled by user.");
            payload.put("cancelled", true);
            return stringifyPretty(payload);
        } catch (CommandTimeoutException e) {
            return "[ERROR]: command timed out after " + timeout + "s.";
        } catch (Exception exc) {
            return "[ERROR]: command execution failed: " + exc;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("command", cmd);
        payload.put("cwd", resolvedWorkdir.toString());
        payload.put("shell_type", normalizedShellType);
        payload.put("resolved_shell", resolvedShell);
        payload.put("exit_code", result.returnCode);
        payload.put("stdout", clipText(result.stdout == null ? "" : result.stdout, maxOut));
        payload.put("stderr", clipText(result.stderr == null ? "" : result.stderr, maxOut));
        return stringifyPretty(payload);
    }

    // ------------------------------------------------------------------
    // TUI spawn throttle
    // ------------------------------------------------------------------

    private static boolean commandSpawnsTui(String command) {
        if (command == null) {
            return false;
        }
        for (Pattern p : TUI_SPAWN_PATTERNS) {
            if (p.matcher(command).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Remove buckets whose entries have all expired.
     *
     * <p>Called opportunistically from {@link #enforceTuiSpawnBudget} so the
     * module-level history map does not grow without bound as sessions come and
     * go. Rate-limited to at most once per window; O(n_buckets) and only needed
     * when traffic is heavy enough for stale keys to matter.
     *
     * @param now current monotonic time in seconds
     */
    private static synchronized void purgeStaleTuiSpawnBuckets(double now) {
        if (now - TUI_SPAWN_LAST_PURGE < TUI_SPAWN_WINDOW_SECONDS) {
            return;
        }
        TUI_SPAWN_LAST_PURGE = now;
        double cutoff = now - TUI_SPAWN_WINDOW_SECONDS;
        List<String> staleKeys = new ArrayList<>();
        for (Map.Entry<String, List<Double>> entry : TUI_SPAWN_HISTORY.entrySet()) {
            List<Double> history = entry.getValue();
            if (history.isEmpty() || history.get(history.size() - 1) < cutoff) {
                staleKeys.add(entry.getKey());
            }
        }
        for (String key : staleKeys) {
            TUI_SPAWN_HISTORY.remove(key);
        }
    }

    /**
     * Return an error string if this session has exceeded the spawn budget; else {@code null}.
     *
     * <p>{@code sessionId} may be empty (no contextvar set). In that case we still
     * throttle under a synthetic {@code "__global__"} bucket so unattached
     * invocations can't trivially bypass the limit by clearing the session id.
     *
     * @param command   the command being executed
     * @param sessionId the shell session id (may be empty)
     * @return an error string, or {@code null} when the spawn is allowed
     */
    private static synchronized String enforceTuiSpawnBudget(String command, String sessionId) {
        if (!commandSpawnsTui(command)) {
            return null;
        }
        String bucket = (sessionId == null ? "" : sessionId).trim();
        if (bucket.isEmpty()) {
            bucket = "__global__";
        }
        double now = monotonicSeconds();
        purgeStaleTuiSpawnBuckets(now);
        List<Double> history = new ArrayList<>(TUI_SPAWN_HISTORY.getOrDefault(bucket, Collections.emptyList()));
        double cutoff = now - TUI_SPAWN_WINDOW_SECONDS;
        history.removeIf(t -> t < cutoff);
        if (history.size() >= TUI_SPAWN_LIMIT) {
            double oldest = history.get(0);
            int retryIn = Math.max(1, (int) (TUI_SPAWN_WINDOW_SECONDS - (now - oldest)));
            TUI_SPAWN_HISTORY.put(bucket, history);
            return "jiuwenswarm-tui spawn budget exceeded for this session "
                    + "(" + TUI_SPAWN_LIMIT + " spawns / " + (int) TUI_SPAWN_WINDOW_SECONDS + "s). "
                    + "Retry in ~" + retryIn + "s, or — preferred — stop driving the TUI "
                    + "via @microsoft/tui-test loops. To validate TUI behaviour, "
                    + "inspect existing recordings/snapshots, exercise the gateway "
                    + "with a non-interactive script, or ask the user to run the TUI "
                    + "manually. Each real TUI spawn opens a full gateway session and "
                    + "burns API tokens; treat it as expensive.";
        }
        history.add(now);
        TUI_SPAWN_HISTORY.put(bucket, history);
        return null;
    }

    /**
     * Clear the TUI spawn history (for testing).
     */
    public static void resetTuiSpawnHistory() {
        TUI_SPAWN_HISTORY.clear();
    }

    // ------------------------------------------------------------------
    // Dangerous command + worktree safety
    // ------------------------------------------------------------------

    private static List<Map.Entry<Pattern, String>> dangerousPatterns() {
        List<Map.Entry<Pattern, String>> list = new ArrayList<>();
        list.add(entry(Pattern.compile("\\brm\\s+-rf\\b", Pattern.CASE_INSENSITIVE), "blocked pattern: rm -rf"));
        list.add(entry(Pattern.compile("\\bdel\\s+/[a-z]*[fsq][a-z]*\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: del /f /s /q"));
        list.add(entry(Pattern.compile("\\brd\\s+/s\\s+/q\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: rd /s /q"));
        list.add(entry(Pattern.compile("\\bformat\\s+[a-z]:", Pattern.CASE_INSENSITIVE),
                "blocked pattern: format drive"));
        list.add(entry(Pattern.compile("\\bshutdown\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: shutdown"));
        list.add(entry(Pattern.compile("\\breboot\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: reboot"));
        list.add(entry(Pattern.compile("\\bdiskpart\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: diskpart"));
        list.add(entry(Pattern.compile("\\bmkfs\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: mkfs"));
        list.add(entry(Pattern.compile("\\breg\\s+delete\\b", Pattern.CASE_INSENSITIVE),
                "blocked pattern: reg delete"));
        list.add(entry(Pattern.compile("\\bremove-item\\b[^\\n\\r]*-recurse[^\\n\\r]*-force",
                Pattern.CASE_INSENSITIVE), "blocked pattern: Remove-Item -Recurse -Force"));
        list.add(entry(Pattern.compile("\\bpkill\\b[^\\n\\r;|&]*jiuwenswarm", Pattern.CASE_INSENSITIVE),
                "blocked pattern: pkill targeting jiuwenswarm (includes user TUI)"));
        list.add(entry(Pattern.compile("\\bkillall\\b[^\\n\\r;|&]*jiuwenswarm", Pattern.CASE_INSENSITIVE),
                "blocked pattern: killall targeting jiuwenswarm (includes user TUI)"));
        list.add(entry(Pattern.compile("\\bpkill\\b[^\\n\\r;|&]*jiuwenclaw", Pattern.CASE_INSENSITIVE),
                "blocked pattern: pkill targeting jiuwenclaw backend"));
        list.add(entry(Pattern.compile("\\bkillall\\b[^\\n\\r;|&]*jiuwenclaw", Pattern.CASE_INSENSITIVE),
                "blocked pattern: killall targeting jiuwenclaw backend"));
        list.add(entry(Pattern.compile("\\bkill\\b[^\\n\\r;|&]*jiuwenswarm", Pattern.CASE_INSENSITIVE),
                "blocked pattern: kill targeting jiuwenswarm (includes user TUI)"));
        list.add(entry(Pattern.compile("jiuwenswarm[^\\n\\r;|&]{0,240}\\|\\s*xargs\\s+kill\\b",
                Pattern.CASE_INSENSITIVE), "blocked pattern: xargs kill pipeline targeting jiuwenswarm"));
        return Collections.unmodifiableList(list);
    }

    private static Map.Entry<Pattern, String> entry(Pattern p, String m) {
        return Map.entry(p, m);
    }

    /**
     * Return a blocking reason string when the command matches a dangerous pattern, else {@code null}.
     *
     * @param command the command to check
     * @return a blocking reason, or {@code null} when safe
     */
    public static String checkCommandSafety(String command) {
        if (command == null) {
            return null;
        }
        for (Map.Entry<Pattern, String> e : DANGEROUS_COMMAND_PATTERNS) {
            if (e.getKey().matcher(command).find()) {
                return e.getValue();
            }
        }
        return checkWorktreePathSafety(command);
    }

    /**
     * Return the target path token of a {@code git worktree add} command, else {@code null}.
     *
     * <p>The target is the first non-option positional after {@code add}. Handles
     * {@code -b <branch>} / {@code -B <branch>} / {@code --branch=<branch>} (value-bearing)
     * and boolean options like {@code -f}/{@code --detach}/{@code --no-checkout}.
     * Returns {@code null} if the command is not a worktree-add or no positional
     * target is present.
     *
     * @param command the command to parse
     * @return the worktree target path token, or {@code null}
     */
    private static String parseWorktreeAddTarget(String command) {
        if (!WORKTREE_ADD_PRESCREEN.matcher(command).find()) {
            return null;
        }
        List<String> tokens;
        try {
            tokens = shlexSplit(command, true);
        } catch (ValueError e) {
            return null;
        }
        int addIdx;
        try {
            addIdx = findWorktreeAddIndex(tokens);
        } catch (ValueError e) {
            return null;
        }
        int i = addIdx + 1;
        while (i < tokens.size()) {
            String tok = tokens.get(i);
            if (tok.startsWith("--") && tok.contains("=")) {
                i += 1;
                continue;
            }
            if (WORKTREE_ADD_VALUE_OPTS.contains(tok)) {
                i += 2; // skip opt + its value
                continue;
            }
            if (tok.startsWith("-")) {
                i += 1; // boolean option
                continue;
            }
            return tok; // first positional = worktree target path
        }
        return null;
    }

    /**
     * Return the index of the {@code add} token in a {@code ... worktree add} chain.
     *
     * <p>Matches the positional {@code worktree add} pair regardless of a leading
     * {@code git}/{@code sudo} prefix. Raises {@link ValueError} if not found.
     *
     * @param tokens the tokenized command
     * @return the index of {@code add}
     * @throws ValueError if the chain is not a worktree add
     */
    private static int findWorktreeAddIndex(List<String> tokens) throws ValueError {
        List<String> lowered = new ArrayList<>();
        for (String t : tokens) {
            lowered.add(t.toLowerCase(Locale.ROOT));
        }
        for (int i = 0; i < lowered.size() - 1; i++) {
            if (lowered.get(i).equals("worktree") && lowered.get(i + 1).equals("add")) {
                return i + 1;
            }
        }
        throw new ValueError("not a git worktree add command");
    }

    /**
     * Block {@code git worktree add} whose target lands outside the project dir.
     *
     * <p>team.code does not mount the {@code enter_worktree} tool, so the LLM may
     * hand-run {@code git worktree add}. Without a constraint it tends to target
     * the project's sibling directory ({@code ../}). This refuses out-of-project
     * targets and points the model at {@code .worktrees/<name>}. Self-gating: only
     * triggers on a manual {@code git worktree add}; when the {@code enter_worktree}
     * tool is mounted the LLM does not hand-run the command, so this never fires.
     *
     * @param command the command to check
     * @return a blocking reason, or {@code null} when safe / not applicable
     */
    private static String checkWorktreePathSafety(String command) {
        String target = parseWorktreeAddTarget(command);
        if (target == null) {
            return null;
        }
        Path projectRoot;
        try {
            projectRoot = contextProjectRoot();
        } catch (Exception e) {
            return null; // no project context → do not risk false positives
        }
        Path targetPath;
        try {
            Path raw = Path.of(target);
            if (!raw.isAbsolute()) {
                raw = projectRoot.resolve(raw);
            }
            targetPath = raw.toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
        if (isRelativeTo(targetPath, projectRoot)) {
            return null; // inside the project (e.g. .worktrees/<name>) → allow
        }
        return "worktree target must live under the project dir at "
                + ".worktrees/<name> (e.g. `git worktree add .worktrees/<name> "
                + "-b <branch> HEAD`); refused path outside the project: " + target + ". "
                + "Do NOT use `../` or sibling directories.";
    }

    // ------------------------------------------------------------------
    // Context helpers
    // ------------------------------------------------------------------

    private static Path contextCwd() {
        try {
            return Path.of(CwdContext.getCwd()).toAbsolutePath().normalize();
        } catch (Exception e) {
            try {
                return Paths.getAgentWorkspaceDir().toAbsolutePath().normalize();
            } catch (Exception ex) {
                return Path.of(".").toAbsolutePath().normalize();
            }
        }
    }

    private static Path contextProjectRoot() {
        try {
            return Path.of(CwdContext.getProjectRoot()).toAbsolutePath().normalize();
        } catch (Exception e) {
            return contextCwd();
        }
    }

    private static Path contextWorkspaceRoot() {
        try {
            String workspace = CwdContext.getWorkspace();
            if (workspace == null || workspace.isBlank()) {
                return null;
            }
            return Path.of(workspace).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isRelativeTo(Path path, Path root) {
        Path normalized = path.toAbsolutePath().normalize();
        Path rootNormalized = root.toAbsolutePath().normalize();
        return normalized.startsWith(rootNormalized);
    }

    /**
     * Resolve and validate the command working directory.
     *
     * @param workdir the requested working directory (may be relative)
     * @return the resolved, absolute, workspace-bounded working directory
     * @throws Exception when the workdir is outside the project workspace
     */
    private static Path resolveCommandWorkdir(String workdir) throws Exception {
        Path currentCwd = contextCwd();
        Path projectRoot = contextProjectRoot();
        Path candidate;
        if (workdir == null || workdir.trim().isEmpty()) {
            candidate = currentCwd;
        } else {
            candidate = Path.of(expandUser(workdir.trim()));
            if (!candidate.isAbsolute()) {
                candidate = currentCwd.resolve(candidate);
            }
        }
        candidate = candidate.toAbsolutePath().normalize();

        List<Path> allowedRoots = new ArrayList<>();
        allowedRoots.add(projectRoot);
        Path workspaceRoot = contextWorkspaceRoot();
        if (workspaceRoot != null) {
            allowedRoots.add(workspaceRoot);
        }
        allowedRoots.add(Paths.getAgentWorkspaceDir().toAbsolutePath().normalize());

        for (Path root : allowedRoots) {
            if (isRelativeTo(candidate, root)) {
                return candidate;
            }
        }
        throw new Exception("workdir is outside project workspace");
    }

    // ------------------------------------------------------------------
    // Shell selection
    // ------------------------------------------------------------------

    private static String normalizeShellType(String shellType) {
        String value = shellType == null ? "" : shellType.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            value = "auto";
        }
        return VALID_SHELL_TYPES.contains(value) ? value : "auto";
    }

    private static boolean looksLikePowershell(String command) {
        String lowered = command == null ? "" : command.trim().toLowerCase(Locale.ROOT);
        if (lowered.isEmpty()) {
            return false;
        }
        for (String token : POWERSHELL_TOKENS) {
            if (lowered.contains(token)) {
                return true;
            }
        }
        if (command.contains("@'") || command.contains("@\"")) {
            return true;
        }
        Pattern dollar = Pattern.compile("(^|[\\s;(])\\$[A-Za-z_][A-Za-z0-9_]*");
        if (dollar.matcher(command).find()) {
            return true;
        }
        return false;
    }

    private static String availablePowershell() {
        if (isWindows()) {
            String systemRoot = envOr("SystemRoot", envOr("WINDIR", "C:\\Windows"));
            Path systemPowershell = FileSystems.getDefault().getPath(
                    systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            if (Files.exists(systemPowershell)) {
                return systemPowershell.toString();
            }
        }
        for (String candidate : new String[]{"pwsh", "powershell", "powershell.exe"}) {
            String resolved = which(candidate);
            if (resolved != null) {
                return resolved;
            }
        }
        return "powershell";
    }

    private static boolean isWslBashPath(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.replace("/", "\\").toLowerCase(Locale.ROOT);
        String systemRoot = envOr("SystemRoot", "C:\\Windows").replace("/", "\\").toLowerCase(Locale.ROOT);
        String systemBash = systemRoot + "\\system32\\bash.exe";
        return normalized.equals(systemBash) || normalized.contains("\\microsoft\\windowsapps\\bash.exe");
    }

    private static List<Path> gitBashCandidates() {
        List<Path> candidates = new ArrayList<>();
        String envPath = envOr("GIT_BASH", null);
        if (envPath == null || envPath.isBlank()) {
            envPath = envOr("GIT_BASH_PATH", null);
        }
        if (envPath != null && !envPath.isBlank()) {
            candidates.add(Path.of(expandUser(envPath)));
        }
        for (String baseEnv : new String[]{"ProgramFiles", "ProgramFiles(x86)", "LocalAppData"}) {
            String root = System.getenv(baseEnv);
            if (root != null && !root.isBlank()) {
                if (baseEnv.equals("LocalAppData")) {
                    root = root + "\\Programs";
                }
                candidates.add(FileSystems.getDefault().getPath(root, "Git", "bin", "bash.exe"));
            }
        }
        String gitPath = which("git");
        if (gitPath != null) {
            Path gitExe = Path.of(gitPath);
            Path parent = gitExe.getParent();
            if (parent != null) {
                Path grandparent = parent.getParent();
                candidates.add(gitExe.getParent().getParent().resolve("bin").resolve("bash.exe"));
            }
        }
        return candidates;
    }

    private static String availableGitBash() {
        if (!isWindows()) {
            return null;
        }
        for (Path candidate : gitBashCandidates()) {
            if (Files.exists(candidate)) {
                return candidate.toString();
            }
        }
        return null;
    }

    private static String availableBash(boolean allowWsl) {
        if (isWindows()) {
            String gitBash = availableGitBash();
            if (gitBash != null) {
                return gitBash;
            }
        }
        String resolved = which("bash");
        if (resolved != null && (allowWsl || !isWslBashPath(resolved))) {
            return resolved;
        }
        return null;
    }

    private static String availableSh() {
        if (isWindows()) {
            String gitBash = availableGitBash();
            if (gitBash != null) {
                Path shPath = Path.of(gitBash).getParent().getParent().resolve("usr").resolve("bin").resolve("sh.exe");
                if (Files.exists(shPath)) {
                    return shPath.toString();
                }
            }
        }
        return which("sh");
    }

    private static String stripMatchingQuotes(String value) {
        if (value == null) {
            return "";
        }
        String stripped = value.trim();
        if (stripped.length() >= 2 && stripped.charAt(0) == stripped.charAt(stripped.length() - 1)
                && (stripped.charAt(0) == '"' || stripped.charAt(0) == '\'')) {
            return stripped.substring(1, stripped.length() - 1);
        }
        return stripped;
    }

    private static String unwrapPowershellCommand(String command) {
        if (command == null || !POWERSHELL_EXECUTABLE_PATTERN.matcher(command).find()) {
            return null;
        }
        String remainder = POWERSHELL_EXECUTABLE_PATTERN.matcher(command).replaceFirst("").trim();
        Matcher m = POWERSHELL_COMMAND_ARG_PATTERN.matcher(remainder);
        if (!m.find()) {
            return null;
        }
        String script = stripMatchingQuotes(m.group("script"));
        return script == null || script.isEmpty() ? null : script;
    }

    /**
     * Split a command line into shell segments on unquoted {@code |}, {@code ;}, {@code &&}, {@code ||}, newlines.
     *
     * @param command the command line
     * @return the list of stripped segments
     */
    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Character quote = null;
        int index = 0;
        while (index < command.length()) {
            char c = command.charAt(index);
            if (c == '"' || c == '\'') {
                if (quote != null && quote == c) {
                    quote = null;
                } else if (quote == null) {
                    quote = c;
                }
            }
            if (quote == null && index + 1 < command.length()
                    && ((command.charAt(index) == '&' && command.charAt(index + 1) == '&')
                    || (command.charAt(index) == '|' && command.charAt(index + 1) == '|'))) {
                String segment = current.toString().trim();
                if (!segment.isEmpty()) {
                    segments.add(segment);
                }
                current.setLength(0);
                index += 2;
                continue;
            }
            if (quote == null && (c == '|' || c == ';' || c == '\n' || c == '\r')) {
                String segment = current.toString().trim();
                if (!segment.isEmpty()) {
                    segments.add(segment);
                }
                current.setLength(0);
                index += 1;
                continue;
            }
            current.append(c);
            index += 1;
        }
        String segment = current.toString().trim();
        if (!segment.isEmpty()) {
            segments.add(segment);
        }
        return segments;
    }

    private static String segmentBaseCommand(String segment) {
        List<String> tokens;
        try {
            tokens = shlexSplit(segment, false);
        } catch (ValueError e) {
            return "";
        }
        if (tokens.isEmpty()) {
            return "";
        }
        String base = stripMatchingQuotes(tokens.get(0));
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        int backslash = base.lastIndexOf('\\');
        if (backslash >= 0) {
            base = base.substring(backslash + 1);
        }
        base = base.toLowerCase(Locale.ROOT);
        if (base.endsWith(".exe")) {
            base = base.substring(0, base.length() - 4);
        }
        return base;
    }

    private static boolean looksLikePosix(String command) {
        if (command == null) {
            return false;
        }
        for (String segment : splitShellSegments(command)) {
            if (POSIX_COMMANDS.contains(segmentBaseCommand(segment))) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeWindowsPathsForBash(String command) {
        // Quoted paths first.
        Matcher quoted = QUOTED_WINDOWS_PATH_PATTERN.matcher(command);
        StringBuilder sb = new StringBuilder();
        while (quoted.find()) {
            quoted.appendReplacement(sb,
                    quoted.group("quote") + quoted.group("path").replace("\\", "/") + quoted.group("quote"));
        }
        quoted.appendTail(sb);
        // Unquoted paths second.
        Matcher unquoted = UNQUOTED_WINDOWS_PATH_PATTERN.matcher(sb.toString());
        StringBuilder sb2 = new StringBuilder();
        while (unquoted.find()) {
            unquoted.appendReplacement(sb2, unquoted.group("path").replace("\\", "/"));
        }
        unquoted.appendTail(sb2);
        return sb2.toString();
    }

    private static String[] availableUnixShell(boolean preferBash) {
        if (preferBash) {
            String bash = which("bash");
            if (bash != null) {
                return new String[]{bash, "-lc"};
            }
        }
        String sh = which("sh");
        if (sh == null) {
            sh = "/bin/sh";
        }
        return new String[]{sh, preferBash ? "-lc" : "-c"};
    }

    /**
     * Execution plan: either a command array (useShell=false) or a raw string (useShell=true).
     */
    private static final class ExecutionPlan {
        final List<String> commandArray;
        final String rawCommand;
        final boolean useShell;
        final String resolvedShell;

        ExecutionPlan(List<String> commandArray, String rawCommand, boolean useShell, String resolvedShell) {
            this.commandArray = commandArray;
            this.rawCommand = rawCommand;
            this.useShell = useShell;
            this.resolvedShell = resolvedShell;
        }

        @SuppressWarnings("unused")
        String describe() {
            return useShell ? rawCommand : String.join(" ", commandArray);
        }
    }

    private static ExecutionPlan resolveExecutionPlan(String command, String shellType) {
        String normalized = normalizeShellType(shellType);
        boolean isWindows = isWindows();

        if (isWindows) {
            if (normalized.equals("auto")) {
                String powershellCommand = unwrapPowershellCommand(command);
                if (powershellCommand != null) {
                    String exe = availablePowershell();
                    return new ExecutionPlan(
                            Arrays.asList(exe, "-NoProfile", "-NonInteractive", "-Command", powershellCommand),
                            null, false, "powershell");
                }
                if (looksLikePowershell(command)) {
                    String exe = availablePowershell();
                    return new ExecutionPlan(
                            Arrays.asList(exe, "-NoProfile", "-NonInteractive", "-Command", command),
                            null, false, "powershell");
                }
                if (looksLikePosix(command)) {
                    String exe = availableBash(false);
                    if (exe != null) {
                        return new ExecutionPlan(
                                Arrays.asList(exe, "-lc", normalizeWindowsPathsForBash(command)),
                                null, false, "bash");
                    }
                    String translated = translatePosixForPowershell(command);
                    String psExe = availablePowershell();
                    if (translated != null && psExe != null) {
                        return new ExecutionPlan(
                                Arrays.asList(psExe, "-NoProfile", "-NonInteractive", "-Command", translated),
                                null, false, "powershell");
                    }
                    if (psExe != null) {
                        return new ExecutionPlan(
                                Arrays.asList(psExe, "-NoProfile", "-NonInteractive", "-Command", command),
                                null, false, "powershell");
                    }
                }
                normalized = "cmd";
            }
            if (normalized.equals("powershell")) {
                String exe = availablePowershell();
                String unwrapped = unwrapPowershellCommand(command);
                String finalCommand = unwrapped != null ? unwrapped : command;
                return new ExecutionPlan(
                        Arrays.asList(exe, "-NoProfile", "-NonInteractive", "-Command", finalCommand),
                        null, false, "powershell");
            }
            if (normalized.equals("cmd")) {
                return new ExecutionPlan(null, command, true, "cmd");
            }
            if (normalized.equals("bash") || normalized.equals("sh")) {
                String exe = normalized.equals("bash") ? availableBash(true) : availableSh();
                if (exe == null) {
                    throw new RuntimeException(
                            "Requested shell '" + normalized + "' is not available on this system.");
                }
                String flag = normalized.equals("bash") ? "-lc" : "-c";
                return new ExecutionPlan(
                        Arrays.asList(exe, flag, normalizeWindowsPathsForBash(command)),
                        null, false, normalized);
            }
            throw new RuntimeException("Unsupported shell_type for Windows: " + normalized);
        }

        // POSIX hosts.
        if (normalized.equals("auto")) {
            normalized = which("bash") != null ? "bash" : "sh";
        }
        if (normalized.equals("powershell")) {
            String exe = which("pwsh");
            if (exe == null) {
                exe = which("powershell");
            }
            if (exe == null) {
                throw new RuntimeException("Requested shell 'powershell' is not available on this system.");
            }
            return new ExecutionPlan(
                    Arrays.asList(exe, "-NoProfile", "-NonInteractive", "-Command", command),
                    null, false, "powershell");
        }
        if (normalized.equals("cmd")) {
            throw new RuntimeException("shell_type 'cmd' is only supported on Windows.");
        }
        if (normalized.equals("bash")) {
            String[] parts = availableUnixShell(true);
            return new ExecutionPlan(Arrays.asList(parts[0], parts[1], command), null, false, "bash");
        }
        if (normalized.equals("sh")) {
            String[] parts = availableUnixShell(false);
            return new ExecutionPlan(Arrays.asList(parts[0], parts[1], command), null, false, "sh");
        }
        throw new RuntimeException("Unsupported shell_type: " + normalized);
    }

    private static String translateMkdirPToPowershell(String segment) {
        List<String> tokens;
        try {
            tokens = shlexSplit(segment, false);
        } catch (ValueError e) {
            return null;
        }
        if (tokens.isEmpty()) {
            return null;
        }
        String base = stripMatchingQuotes(tokens.get(0));
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        int backslash = base.lastIndexOf('\\');
        if (backslash >= 0) {
            base = base.substring(backslash + 1);
        }
        base = base.toLowerCase(Locale.ROOT);
        if (base.endsWith(".exe")) {
            base = base.substring(0, base.length() - 4);
        }
        if (!base.equals("mkdir")) {
            return null;
        }
        boolean hasP = false;
        List<String> paths = new ArrayList<>();
        List<String> otherFlags = new ArrayList<>();
        for (int i = 1; i < tokens.size(); i++) {
            String stripped = stripMatchingQuotes(tokens.get(i));
            if (stripped.equals("-p") || stripped.equals("--parents")) {
                hasP = true;
            } else if (stripped.startsWith("-")) {
                otherFlags.add(stripped);
            } else {
                paths.add(tokens.get(i));
            }
        }
        if (!hasP || !otherFlags.isEmpty() || paths.isEmpty()) {
            return null;
        }
        List<String> items = new ArrayList<>();
        for (String p : paths) {
            String bare = stripMatchingQuotes(p);
            String escaped = bare.replace("'", "''");
            items.add("New-Item -ItemType Directory -Path '" + escaped + "' -Force");
        }
        return String.join("; ", items);
    }

    private static String translatePosixSegmentForPowershell(String segment) {
        List<String> tokens;
        try {
            tokens = shlexSplit(segment, false);
        } catch (ValueError e) {
            return null;
        }
        if (tokens.isEmpty()) {
            return null;
        }
        String base = stripMatchingQuotes(tokens.get(0));
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        int backslash = base.lastIndexOf('\\');
        if (backslash >= 0) {
            base = base.substring(backslash + 1);
        }
        base = base.toLowerCase(Locale.ROOT);
        if (base.endsWith(".exe")) {
            base = base.substring(0, base.length() - 4);
        }
        if (base.equals("mkdir")) {
            return translateMkdirPToPowershell(segment);
        }
        return null;
    }

    private static String translatePosixForPowershell(String command) {
        List<String> segments = splitShellSegments(command);
        if (segments.size() != 1) {
            return null;
        }
        return translatePosixSegmentForPowershell(segments.get(0));
    }

    private static String resolveEncoding(String resolvedShell) {
        // bash / sh on Windows (e.g. Git Bash / MSYS2) output UTF-8 by default.
        // cmd uses the system code page (typically CP936/GBK on Chinese Windows).
        // PowerShell also uses the system code page by default; safest to use
        // the system code page and rely on replace() for edge cases.
        if (isWindows() && (resolvedShell.equals("bash") || resolvedShell.equals("sh"))) {
            return "utf-8";
        }
        String preferred = System.getProperty("file.encoding");
        return (preferred == null || preferred.isBlank()) ? "utf-8" : preferred;
    }

    // ------------------------------------------------------------------
    // Process execution
    // ------------------------------------------------------------------

    /** Holder for a completed synchronous command result. */
    private static final class SyncResult {
        final int returnCode;
        final String stdout;
        final String stderr;
        final String resolvedShell;

        SyncResult(int returnCode, String stdout, String stderr, String resolvedShell) {
            this.returnCode = returnCode;
            this.stdout = stdout;
            this.stderr = stderr;
            this.resolvedShell = resolvedShell;
        }
    }

    /** Holder for a started background command result. */
    private static final class BackgroundResult {
        final long pid;
        final String resolvedShell;
        final String error;

        BackgroundResult(long pid, String resolvedShell, String error) {
            this.pid = pid;
            this.resolvedShell = resolvedShell;
            this.error = error;
        }
    }

    /** Internal signal for a subprocess timeout, mirroring {@code subprocess.TimeoutExpired}. */
    private static final class CommandTimeoutException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CommandTimeoutException(String message) {
            super(message);
        }
    }

    private static Process startProcess(ExecutionPlan plan, Path workdir, boolean redirectStreamsToPipes)
            throws IOException {
        List<String> command;
        if (plan.useShell) {
            String shell = isWindows() ? envOr("ComSpec", "cmd.exe") : "/bin/sh";
            command = Arrays.asList(shell, isWindows() ? "/c" : "-c", plan.rawCommand);
        } else {
            command = plan.commandArray;
        }
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workdir.toFile());
        if (redirectStreamsToPipes) {
            pb.redirectInput(ProcessBuilder.Redirect.PIPE);
            pb.redirectOutput(ProcessBuilder.Redirect.PIPE);
            pb.redirectError(ProcessBuilder.Redirect.PIPE);
        } else {
            pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        }
        return pb.start();
    }

    private static boolean jwStartNewSessionEnabled() {
        String raw = System.getenv("JW_START_NEW_SESSION");
        if (raw == null) {
            return true;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return !(s.equals("0") || s.equals("false") || s.equals("no") || s.equals("off"));
    }

    /**
     * Run a command synchronously, returning its completed result.
     *
     * @param command        the command string
     * @param timeoutSeconds the hard timeout
     * @param workdir        the resolved working directory
     * @param shellType      the shell selection hint
     * @param sessionId      the shell session id (may be {@code null})
     * @return the completed process result plus resolved shell name
     */
    private SyncResult runCommandSync(String command, int timeoutSeconds, Path workdir, String shellType,
                                     String sessionId) throws Exception {
        ExecutionPlan plan = resolveExecutionPlan(command, shellType);
        String encoding = resolveEncoding(plan.resolvedShell);
        Charset charset = encoding.equalsIgnoreCase("utf-8") || encoding.equalsIgnoreCase("utf8")
                ? StandardCharsets.UTF_8 : Charset.forName(encoding);

        Process proc = startProcess(plan, workdir, true);
        String sid = sessionId == null ? "" : sessionId.trim();
        if (!sid.isEmpty()) {
            registerShellProcess(sid, proc);
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try {
            // Poll for exit; cancel/timeout checks happen inside the loop so a
            // long-running command can be interrupted responsively instead of
            // blocking for the full timeout.
            while (proc.isAlive()) {
                if (System.nanoTime() >= deadlineNanos) {
                    terminateShellProcess(proc);
                    throw new CommandTimeoutException("command timed out after " + timeoutSeconds + "s");
                }
                if (!sid.isEmpty() && consumeShellSessionCancelled(sid)) {
                    terminateShellProcess(proc);
                    throw new CommandCancelled(command);
                }
                // sleep 0.1s
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    terminateShellProcess(proc);
                    throw new CommandCancelled(command);
                }
            }

            // Child exited, but grandchildren may still hold pipe FDs open.
            // Use the remaining deadline as the read timeout to avoid blocking
            // forever when a grandchild inherits stdout/stderr (e.g. `cmd &`).
            long remainingNanos = deadlineNanos - System.nanoTime();
            long remainingMs = Math.max(remainingNanos, TimeUnit.SECONDS.toNanos(1L)) / 1_000_000L;
            String stdout = readStream(proc.getInputStream(), charset, remainingMs);
            String stderr = readStream(proc.getErrorStream(), charset, remainingMs);
            // Final cancel check after the pipes drain — covers the case where
            // cancel arrived between the last poll iteration and the read.
            if (!sid.isEmpty() && consumeShellSessionCancelled(sid)) {
                throw new CommandCancelled(command);
            }
            int returnCode = proc.exitValue();
            return new SyncResult(returnCode, stdout == null ? "" : stdout, stderr == null ? "" : stderr,
                    plan.resolvedShell);
        } catch (CommandCancelled e) {
            throw e;
        } catch (CommandTimeoutException e) {
            throw e;
        } catch (Exception e) {
            terminateShellProcess(proc);
            throw e;
        } finally {
            if (!sid.isEmpty()) {
                unregisterShellProcess(sid, proc);
            }
            closeQuietly(proc.getInputStream());
            closeQuietlyOutput(proc.getOutputStream());
            closeQuietly(proc.getErrorStream());
            proc.destroyForcibly();
        }
    }

    /**
     * Start a command in the background.
     *
     * @param command   the command string
     * @param workdir   the resolved working directory
     * @param shellType the shell selection hint
     * @param graceSeconds how long to wait to detect immediate failures
     * @return (pid, resolved_shell, error_msg); error_msg is {@code null} on success
     */
    private BackgroundResult runCommandBackground(String command, Path workdir, String shellType,
                                                  double graceSeconds) throws Exception {
        ExecutionPlan plan = resolveExecutionPlan(command, shellType);
        // Detached: redirect stdin/stdout/stderr to a platform-inherited null.
        ProcessBuilder pb;
        if (plan.useShell) {
            String shell = isWindows() ? envOr("ComSpec", "cmd.exe") : "/bin/sh";
            pb = new ProcessBuilder(shell, isWindows() ? "/c" : "-c", plan.rawCommand);
        } else {
            pb = new ProcessBuilder(plan.commandArray);
        }
        pb.directory(workdir.toFile());
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process proc = pb.start();
        // Detach: the parent must not hold the child's stdin open, otherwise the
        // child may block on its first read. We close the parent end of stdin.
        closeQuietlyOutput(proc.getOutputStream());

        try {
            long graceMs = (long) (graceSeconds * 1000.0);
            boolean exited = proc.waitFor(graceMs, TimeUnit.MILLISECONDS);
            if (exited) {
                int exitCode = proc.exitValue();
                if (exitCode != 0) {
                    return new BackgroundResult(proc.pid(), plan.resolvedShell,
                            "Process exited with code " + exitCode);
                }
            }
            // Still running after grace period -> success
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new BackgroundResult(proc.pid(), plan.resolvedShell, null);
    }

    private static String readStream(InputStream in, Charset charset, long timeoutMs) throws IOException {
        if (in == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(timeoutMs, 0L));
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, charset));
        char[] buf = new char[4096];
        try {
            while (true) {
                if (reader.ready()) {
                    int n = reader.read(buf);
                    if (n < 0) {
                        break;
                    }
                    if (n > 0) {
                        sb.append(buf, 0, n);
                    }
                } else {
                    if (System.nanoTime() >= deadline) {
                        break;
                    }
                    try {
                        Thread.sleep(10L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            // Replace undecodable sequences rather than throwing — mirrors
            // Python's errors='replace' on the subprocess text stream.
            String raw = sb.toString();
            return raw;
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException e) {
                // contextlib.suppress(Exception)
            }
        }
    }

    private static void closeQuietlyOutput(java.io.OutputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException e) {
                // contextlib.suppress(Exception)
            }
        }
    }

    // ------------------------------------------------------------------
    // shlex subset — minimal shell argument splitter
    // ------------------------------------------------------------------

    /** Sentinel for shlex parse errors, mirroring Python {@code ValueError}. */
    private static final class ValueError extends Exception {
        private static final long serialVersionUID = 1L;

        ValueError(String message) {
            super(message);
        }
    }

    /**
     * Minimal reimplementation of {@code shlex.split} supporting single and double
     * quotes and backslash escaping. When {@code posix=false} (the default used
     * throughout this module), quotes are preserved on the token as Python does,
     * so callers that need the bare value must call {@link #stripMatchingQuotes}.
     *
     * @param segment the segment to split
     * @param posix   when {@code true}, quotes are stripped from tokens
     * @return the token list
     * @throws ValueError when a quote is left unclosed
     */
    private static List<String> shlexSplit(String segment, boolean posix) throws ValueError {
        List<String> tokens = new ArrayList<>();
        if (segment == null) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        Character quote = null;
        boolean escape = false;
        boolean hasToken = false;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (escape) {
                current.append(c);
                escape = false;
                continue;
            }
            if (c == '\\' && quote != null && quote == '\"') {
                escape = true;
                continue;
            }
            if (quote != null) {
                if (c == quote.charValue()) {
                    if (posix) {
                        quote = null;
                    } else {
                        // posix=False: keep the quote chars on the token, matching Python.
                        current.append(c);
                        quote = null;
                    }
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                if (posix) {
                    quote = c;
                } else {
                    quote = c;
                    current.append(c);
                }
                hasToken = true;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }
            current.append(c);
            hasToken = true;
        }
        if (quote != null) {
            throw new ValueError("No closing quotation");
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    // ------------------------------------------------------------------
    // PATH / env helpers
    // ------------------------------------------------------------------

    private static boolean isWindows() {
        String osName = System.getProperty("os.name", "");
        return osName.toLowerCase(Locale.ROOT).startsWith("win");
    }

    private static String envOr(String name, String def) {
        String value = System.getenv(name);
        return (value == null || value.isEmpty()) ? def : value;
    }

    /**
     * Minimal {@code which} replacement — searches PATH for an executable.
     *
     * @param command the command to locate
     * @return the absolute path, or {@code null} when not found
     */
    private static String which(String command) {
        if (command == null || command.isEmpty()) {
            return null;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isEmpty()) {
            return null;
        }
        String pathSep = isWindows() ? ";" : ":";
        String exeSuffix = isWindows() ? ".exe" : "";
        for (String dir : pathEnv.split(Pattern.quote(pathSep))) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            Path candidate = FileSystems.getDefault().getPath(dir, command + exeSuffix);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate.toString();
            }
            Path bareCandidate = FileSystems.getDefault().getPath(dir, command);
            if (Files.isRegularFile(bareCandidate) && Files.isExecutable(bareCandidate)) {
                return bareCandidate.toString();
            }
        }
        return null;
    }

    /**
     * Replace a leading {@code ~} with the JVM user home directory.
     *
     * @param path the path potentially starting with {@code ~}
     * @return the expanded path
     */
    private static String expandUser(String path) {
        if (path == null) {
            return null;
        }
        if (path.equals("~")) {
            return System.getProperty("user.home");
        }
        if (path.startsWith("~" + FileSystems.getDefault().getSeparator())
                || path.startsWith("~/") || path.startsWith("~\\")) {
            return System.getProperty("user.home") + path.substring(1);
        }
        return path;
    }

    /**
     * Truncate text to {@code maxChars} characters, appending a truncation marker.
     *
     * @param value   the text to clip
     * @param maxChars the maximum number of characters to keep (0 disables)
     * @return the possibly clipped text
     */
    private static String clipText(String value, int maxChars) {
        if (maxChars <= 0 || value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxChars) + "\n...[truncated]";
    }

    private static double monotonicSeconds() {
        return System.nanoTime() / 1_000_000_000.0;
    }

    /**
     * Pretty-print an object to a JSON string, matching Python's {@code json.dumps(..., indent=2)}.
     *
     * <p>Delegates to the shared {@link Json#MAPPER} so the project's single
     * Jackson convention is preserved. Uses the pretty-printer directly rather
     * than {@code Json.stringifyPretty} because the latter is only present in
     * newer {@code jiuwenswarm-common} builds; going through {@code MAPPER}
     * works against any released version.
     *
     * @param value the object to serialize
     * @return the indented JSON string
     */
    private static String stringifyPretty(Object value) {
        try {
            return Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("JSON serialization failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Stubs for not-yet-translated shell_process_registry module
    // ------------------------------------------------------------------

    /**
     * Register a shell process against a session id for cancellation tracking.
     *
     * <p><b>Stub:</b> Python's {@code openjiuwen.core.sys_operation.shell_process_registry.register_shell_process}
     * is not yet available in agent-core-java. This stub logs a warning and does
     * nothing; cancellation tracking will not work until the registry is ported.
     *
     * @param sessionId the shell session id
     * @param proc      the subprocess to track
     */
    private static void registerShellProcess(String sessionId, Process proc) {
        LOG.warn("[CommandTools] register_shell_process is a stub; shell_process_registry not yet ported. session_id={}",
                sessionId);
    }

    /**
     * Unregister a previously registered shell process.
     *
     * <p><b>Stub:</b> see {@link #registerShellProcess(String, Process)}.
     *
     * @param sessionId the shell session id
     * @param proc      the subprocess to untrack
     */
    private static void unregisterShellProcess(String sessionId, Process proc) {
        LOG.warn("[CommandTools] unregister_shell_process is a stub; shell_process_registry not yet ported. session_id={}",
                sessionId);
    }

    /**
     * Terminate a tracked shell process (best-effort).
     *
     * <p><b>Stub:</b> Python's {@code terminate_shell_process} walks a process tree
     * and kills descendants first. This stub performs only the local
     * {@link Process#destroyForcibly()} so grandchildren spawned via shell
     * wrappers may survive. Wire the real registry when it is ported.
     *
     * @param proc the subprocess to terminate
     */
    private static void terminateShellProcess(Process proc) {
        LOG.warn("[CommandTools] terminate_shell_process is a stub; performing local destroyForcibly only.");
        if (proc != null) {
            proc.destroyForcibly();
        }
    }

    /**
     * Consume (clear and return) the pending cancellation flag for a session.
     *
     * <p><b>Stub:</b> always returns {@code false}; cancellation cannot be honoured
     * until the registry is ported.
     *
     * @param sessionId the shell session id
     * @return {@code true} when a cancellation was pending and is now consumed
     */
    private static boolean consumeShellSessionCancelled(String sessionId) {
        LOG.debug("[CommandTools] consume_shell_session_cancelled is a stub; returning false. session_id={}",
                sessionId);
        return false;
    }

    /**
     * Resolve the current shell session id from the request context.
     *
     * <p><b>Stub:</b> Python's {@code resolve_shell_session_id} reads a contextvar
     * bound to the active request. Not yet ported; returns {@code null} so the
     * spawn throttle falls back to the {@code __global__} bucket and synchronous
     * cancellation tracking is skipped.
     *
     * @return the shell session id, or {@code null}
     */
    private static String resolveShellSessionId() {
        return null;
    }
}
