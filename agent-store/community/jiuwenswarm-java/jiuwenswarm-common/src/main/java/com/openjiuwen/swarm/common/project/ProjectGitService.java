/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import com.openjiuwen.swarm.common.SensitiveDataFilter;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Bounded, shell-free Git mutations for visible code projects. */
public final class ProjectGitService {
    private static final int OUTPUT_LIMIT = 1024 * 1024;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration PUSH_TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern REMOTE_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final Pattern SAFE_REF = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/@{}+~-]{0,254}$");

    /** Initialize Git in a code project and return its current status. */
    public ProjectGitStatus initialize(ProjectMetadata project, String initialBranch) {
        Path directory = projectDirectory(project);
        String branch = validateBranch(directory, value(initialBranch, "main"));
        ProjectGitStatus current = new ProjectGitInspector().inspect(project);
        if (!current.git()) {
            requireSuccess(run(directory, DEFAULT_TIMEOUT, "init", "--initial-branch=" + branch, "."),
                    "GIT_INIT_FAILED", "Git repository could not be initialized");
        }
        return new ProjectGitInspector().inspect(project);
    }

    /** Switch to a local branch, optionally requiring a clean working tree. */
    public Map<String, Object> switchBranch(ProjectMetadata project, String branch, boolean requireClean) {
        Path directory = projectDirectory(project);
        ProjectGitStatus before = requireRepository(project);
        ensureStable(before);
        if (requireClean && before.dirty()) {
            throw new ProjectGitException("WORKTREE_DIRTY", "working tree must be clean before switching branches");
        }
        String selected = validateBranch(directory, branch);
        requireSuccess(run(directory, DEFAULT_TIMEOUT, "switch", "--", selected),
                "GIT_SWITCH_FAILED", "Git branch could not be switched");
        ProjectGitStatus after = new ProjectGitInspector().inspect(project);
        return Map.of("switched", true, "previous_branch", nullable(before.branch()),
                "current_branch", after.branch(), "status", after.toPayload(project));
    }

    /** Create a branch and optionally check it out. */
    public Map<String, Object> createBranch(ProjectMetadata project, String branch, String startPoint,
            boolean checkout) {
        Path directory = projectDirectory(project);
        ProjectGitStatus before = requireRepository(project);
        ensureStable(before);
        String selected = validateBranch(directory, branch);
        List<String> arguments = new ArrayList<>();
        if (checkout) {
            arguments.addAll(List.of("switch", "-c", selected));
        } else {
            arguments.addAll(List.of("branch", selected));
        }
        if (startPoint != null && !startPoint.isBlank()) {
            arguments.add(validateRef(startPoint));
        }
        requireSuccess(run(directory, DEFAULT_TIMEOUT, arguments.toArray(String[]::new)),
                "GIT_BRANCH_CREATE_FAILED", "Git branch could not be created");
        ProjectGitStatus after = new ProjectGitInspector().inspect(project);
        return Map.of("created", true, "checked_out", checkout, "branch", selected,
                "status", after.toPayload(project));
    }

    /** Stage selected changes and create one local commit. */
    public Map<String, Object> commit(ProjectMetadata project, String message, boolean stageAll,
            List<String> paths, boolean amend, boolean noVerify) {
        Path directory = projectDirectory(project);
        ProjectGitStatus before = requireRepository(project);
        ensureStable(before);
        if (message == null || message.isBlank() || message.length() > 16_384) {
            throw new ProjectGitException("BAD_REQUEST", "commit message is required and must be at most 16384 chars");
        }
        List<String> selectedPaths = paths == null ? List.of() : paths;
        if (stageAll && !selectedPaths.isEmpty()) {
            throw new ProjectGitException("BAD_REQUEST", "stage_all and paths are mutually exclusive");
        }
        if (stageAll) {
            requireSuccess(run(directory, DEFAULT_TIMEOUT, "add", "-A", "--"),
                    "GIT_STAGE_FAILED", "Git changes could not be staged");
        } else if (!selectedPaths.isEmpty()) {
            List<String> arguments = new ArrayList<>(List.of("add", "--"));
            for (String selectedPath : selectedPaths) {
                arguments.add(validateProjectPath(directory, selectedPath));
            }
            requireSuccess(run(directory, DEFAULT_TIMEOUT, arguments.toArray(String[]::new)),
                    "GIT_STAGE_FAILED", "Selected Git changes could not be staged");
        }
        List<String> arguments = new ArrayList<>(List.of("commit", "-m", message));
        if (amend) {
            arguments.add("--amend");
        }
        if (noVerify) {
            arguments.add("--no-verify");
        }
        requireSuccess(run(directory, DEFAULT_TIMEOUT, arguments.toArray(String[]::new)),
                "GIT_COMMIT_FAILED", "Git commit could not be created");
        String hash = requireSuccess(run(directory, DEFAULT_TIMEOUT, "rev-parse", "HEAD"),
                "GIT_COMMIT_FAILED", "Git commit hash could not be read").output().strip();
        ProjectGitStatus after = new ProjectGitInspector().inspect(project);
        return Map.of("committed", true, "commit_hash", hash, "amended", amend,
                "status", after.toPayload(project));
    }

    /** Push a branch using a named configured remote; URLs are never accepted. */
    public Map<String, Object> push(ProjectMetadata project, String remote, String branch,
            boolean setUpstream, boolean force, boolean delete) {
        Path directory = projectDirectory(project);
        ProjectGitStatus before = requireRepository(project);
        ensureStable(before);
        String selectedRemote = value(remote, "origin");
        if (!REMOTE_NAME.matcher(selectedRemote).matches()) {
            throw new ProjectGitException("BAD_REQUEST", "remote must be a configured remote name");
        }
        String selectedBranch = value(branch, before.branch());
        selectedBranch = validateRef(selectedBranch);
        if (delete && (setUpstream || force)) {
            throw new ProjectGitException("BAD_REQUEST", "delete cannot be combined with set_upstream or force");
        }
        List<String> arguments = new ArrayList<>(List.of("push"));
        if (delete) {
            arguments.addAll(List.of("--delete", selectedRemote, selectedBranch));
        } else {
            if (setUpstream) {
                arguments.add("--set-upstream");
            }
            if (force) {
                arguments.add("--force-with-lease");
            }
            arguments.addAll(List.of(selectedRemote, selectedBranch));
        }
        requireSuccess(run(directory, PUSH_TIMEOUT, arguments.toArray(String[]::new)),
                "GIT_PUSH_FAILED", "Git push failed; verify the remote and credentials on the server");
        ProjectGitStatus after = new ProjectGitInspector().inspect(project);
        return Map.of("pushed", true, "remote", selectedRemote, "branch", nullable(selectedBranch),
                "deleted", delete, "upstream_set", setUpstream, "status", after.toPayload(project));
    }

    static CommandResult run(Path directory, Duration timeout, String... arguments) {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException error) {
            throw new ProjectGitException("GIT_NOT_FOUND", "Git is not installed or cannot be started");
        }
        CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> readOutput(process));
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new ProjectGitException("GIT_TIMEOUT", "Git command timed out");
            }
            return new CommandResult(process.exitValue(), output.get(1, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new ProjectGitException("GIT_INTERRUPTED", "Git command was interrupted");
        } catch (ExecutionException | TimeoutException error) {
            process.destroyForcibly();
            Throwable cause = error instanceof ExecutionException ? error.getCause() : error;
            if (cause instanceof ProjectGitException gitError) {
                throw gitError;
            }
            throw new ProjectGitException("GIT_COMMAND_FAILED", "Git command output could not be read");
        }
    }

    private static String readOutput(Process process) {
        try (Reader reader = process.inputReader()) {
            char[] buffer = new char[OUTPUT_LIMIT + 1];
            int used = 0;
            int count;
            while (used < buffer.length && (count = reader.read(buffer, used, buffer.length - used)) >= 0) {
                used += count;
            }
            if (used > OUTPUT_LIMIT) {
                process.destroyForcibly();
                throw new ProjectGitException("GIT_OUTPUT_LIMIT", "Git command output exceeded the safe limit");
            }
            return new String(buffer, 0, used);
        } catch (IOException error) {
            throw new ProjectGitException("GIT_COMMAND_FAILED", "Git command output could not be read");
        }
    }

    private static ProjectGitStatus requireRepository(ProjectMetadata project) {
        ProjectGitStatus status = new ProjectGitInspector().inspect(project);
        if (!status.git()) {
            throw new ProjectGitException("GIT_NOT_INITIALIZED", "project is not a Git repository");
        }
        return status;
    }

    private static Path projectDirectory(ProjectMetadata project) {
        if (project == null || project.hidden()) {
            throw new ProjectGitException("PROJECT_NOT_FOUND", "project not found");
        }
        if (!"code".equals(project.workMode())) {
            throw new ProjectGitException("WORK_MODE_MISMATCH", "Git operations require a code project");
        }
        try {
            Path path = Path.of(project.projectDir()).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new ProjectGitException("PROJECT_DIR_MISSING", "project directory does not exist");
            }
            return path.toRealPath();
        } catch (IOException | SecurityException error) {
            throw new ProjectGitException("PROJECT_DIR_MISSING", "project directory cannot be resolved");
        }
    }

    private static void ensureStable(ProjectGitStatus status) {
        if (status.transientState()) {
            throw new ProjectGitException("GIT_TRANSIENT_STATE", "repository has an active merge, rebase, or revert");
        }
    }

    private static String validateBranch(Path directory, String branch) {
        String candidate = validateRef(branch);
        requireSuccess(run(directory, DEFAULT_TIMEOUT, "check-ref-format", "--branch", candidate),
                "INVALID_BRANCH", "branch name is invalid");
        return candidate;
    }

    private static String validateRef(String ref) {
        String candidate = value(ref, "");
        if (candidate.isEmpty() || candidate.startsWith("-") || candidate.contains("..")
                || !SAFE_REF.matcher(candidate).matches()) {
            throw new ProjectGitException("BAD_REQUEST", "Git ref is invalid");
        }
        return candidate;
    }

    private static String validateProjectPath(Path root, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ProjectGitException("BAD_REQUEST", "staged path must not be empty");
        }
        Path relative = Path.of(raw);
        if (relative.isAbsolute()) {
            throw new ProjectGitException("BAD_REQUEST", "staged paths must be project-relative");
        }
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) {
            throw new ProjectGitException("BAD_REQUEST", "staged path escapes the project");
        }
        Path cursor = target;
        while (cursor != null && cursor.startsWith(root)) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    if (!cursor.toRealPath().startsWith(root)) {
                        throw new ProjectGitException("BAD_REQUEST", "staged path escapes through a symbolic link");
                    }
                } catch (IOException error) {
                    throw new ProjectGitException("BAD_REQUEST", "staged path cannot be resolved");
                }
                break;
            }
            cursor = cursor.getParent();
        }
        return root.relativize(target).toString();
    }

    private static CommandResult requireSuccess(CommandResult result, String code, String message) {
        if (result.exitCode() != 0) {
            String diagnostic = SensitiveDataFilter.sanitize(result.output());
            String suffix = diagnostic == null || diagnostic.isBlank() ? "" : ": " + firstLine(diagnostic);
            throw new ProjectGitException(code, message + suffix);
        }
        return result;
    }

    private static String firstLine(String value) {
        return value.lines().findFirst().orElse("").strip();
    }

    private static String value(String candidate, String fallback) {
        return candidate == null || candidate.isBlank() ? fallback : candidate.strip();
    }

    private static Object nullable(String value) {
        return value == null || value.isBlank() ? "" : value;
    }

    record CommandResult(int exitCode, String output) { }
}
