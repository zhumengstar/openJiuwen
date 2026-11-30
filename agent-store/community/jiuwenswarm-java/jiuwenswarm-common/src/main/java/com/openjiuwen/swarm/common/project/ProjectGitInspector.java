/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded, shell-free inspector for the two read-only project Git RPCs. */
public final class ProjectGitInspector {
    private static final int OUTPUT_LIMIT = 64 * 1024;
    private static final long TIMEOUT_SECONDS = 10;
    private static final Set<String> CONFLICT_CODES = Set.of("DD", "AU", "UD", "UA", "DU", "AA", "UU");

    /** Inspect one visible code project without changing repository state. */
    public ProjectGitStatus inspect(ProjectMetadata project) {
        if (project == null || project.hidden()) {
            throw new ProjectGitException("PROJECT_NOT_FOUND", "project not found");
        }
        if (!"code".equals(project.workMode())) {
            throw new ProjectGitException("WORK_MODE_MISMATCH", "Git operations require a code project");
        }
        Path directory = canonicalDirectory(project.projectDir());
        CommandResult inside = run(directory, true, "rev-parse", "--is-inside-work-tree");
        if (inside.exitCode() != 0 || !"true".equals(inside.output().strip())) {
            return emptyStatus();
        }
        String root = required(directory, "rev-parse", "--show-toplevel").strip();
        String branch = optional(directory, "symbolic-ref", "--quiet", "--short", "HEAD").strip();
        String head = optional(directory, "rev-parse", "HEAD").strip();
        String upstream = optional(directory, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}")
                .strip();
        String porcelain = required(directory, "status", "--porcelain=v1", "--untracked-files=all");
        Counts counts = counts(porcelain);
        String gitDirectory = required(directory, "rev-parse", "--git-dir").strip();
        Path rawGitPath = Path.of(gitDirectory);
        if (!rawGitPath.isAbsolute()) {
            rawGitPath = directory.resolve(rawGitPath).normalize();
        }
        Path gitPath = rawGitPath;
        boolean transientState = List.of("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-apply",
                "rebase-merge").stream().anyMatch(name -> Files.exists(gitPath.resolve(name)));
        List<String> locals = lines(optional(directory, "for-each-ref", "--format=%(refname:short)",
                "refs/heads"));
        List<String> remotes = lines(optional(directory, "for-each-ref", "--format=%(refname:short)",
                "refs/remotes"));
        return new ProjectGitStatus(true, root, branch, head, branch.isEmpty(), transientState, upstream,
                counts.dirty(), counts.staged(), counts.unstaged(), counts.untracked(), counts.conflicted(),
                locals, remotes, now());
    }

    private static Path canonicalDirectory(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ProjectGitException("PROJECT_DIR_MISSING", "project directory is missing");
        }
        Path path = Path.of(raw).toAbsolutePath().normalize();
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            throw new ProjectGitException("PROJECT_DIR_MISSING", "project directory does not exist");
        }
        try {
            return path.toRealPath();
        } catch (IOException error) {
            throw new ProjectGitException("PROJECT_DIR_MISSING", "project directory cannot be resolved");
        }
    }

    private static ProjectGitStatus emptyStatus() {
        return new ProjectGitStatus(false, "", "", "", false, false, "", false,
                0, 0, 0, 0, List.of(), List.of(), now());
    }

    private static String required(Path directory, String... arguments) {
        CommandResult result = run(directory, false, arguments);
        if (result.exitCode() != 0) {
            throw new ProjectGitException("GIT_COMMAND_FAILED", "Git repository status could not be read");
        }
        return result.output();
    }

    private static String optional(Path directory, String... arguments) {
        CommandResult result = run(directory, true, arguments);
        return result.exitCode() == 0 ? result.output() : "";
    }

    private static CommandResult run(Path directory, boolean allowFailure, String... arguments) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(directory.toString());
        command.addAll(List.of(arguments));
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException error) {
            throw new ProjectGitException("GIT_NOT_FOUND", "Git is not installed or cannot be started");
        }
        CompletableFuture<String> outputReader = CompletableFuture.supplyAsync(() -> readOutput(process));
        String output;
        try {
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new ProjectGitException("GIT_TIMEOUT", "Git status command timed out");
            }
            output = outputReader.get(1, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new ProjectGitException("GIT_INTERRUPTED", "Git status command was interrupted");
        } catch (TimeoutException error) {
            process.destroyForcibly();
            throw new ProjectGitException("GIT_TIMEOUT", "Git status output did not close in time");
        } catch (ExecutionException error) {
            process.destroyForcibly();
            if (error.getCause() instanceof ProjectGitException gitError) {
                throw gitError;
            }
            throw new ProjectGitException("GIT_COMMAND_FAILED", "Git status output could not be read");
        }
        if (!allowFailure && process.exitValue() != 0) {
            return new CommandResult(process.exitValue(), output);
        }
        return new CommandResult(process.exitValue(), output);
    }

    private static String readOutput(Process process) {
        try (Reader reader = process.inputReader()) {
            char[] buffer = new char[OUTPUT_LIMIT + 1];
            int used = 0;
            int read;
            while (used < buffer.length && (read = reader.read(buffer, used, buffer.length - used)) >= 0) {
                used += read;
            }
            if (used > OUTPUT_LIMIT) {
                process.destroyForcibly();
                throw new ProjectGitException("GIT_OUTPUT_LIMIT", "Git status output exceeded the safe limit");
            }
            return new String(buffer, 0, used);
        } catch (IOException error) {
            throw new ProjectGitException("GIT_COMMAND_FAILED", "Git status output could not be read");
        }
    }

    private static Counts counts(String porcelain) {
        int staged = 0;
        int unstaged = 0;
        int untracked = 0;
        int conflicted = 0;
        for (String line : porcelain.lines().toList()) {
            if (line.length() < 2) {
                continue;
            }
            String code = line.substring(0, 2);
            if ("??".equals(code)) {
                untracked++;
            } else if (CONFLICT_CODES.contains(code)) {
                conflicted++;
            } else {
                if (code.charAt(0) != ' ') {
                    staged++;
                }
                if (code.charAt(1) != ' ') {
                    unstaged++;
                }
            }
        }
        return new Counts(staged + unstaged + untracked + conflicted > 0,
                staged, unstaged, untracked, conflicted);
    }

    private static List<String> lines(String value) {
        return value.lines().map(String::strip).filter(line -> !line.isEmpty()).sorted().toList();
    }

    private static double now() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private record CommandResult(int exitCode, String output) { }

    private record Counts(boolean dirty, int staged, int unstaged, int untracked, int conflicted) { }
}
