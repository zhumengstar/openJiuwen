/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.prompt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Build dynamic shell environment prompt fragments.
 *
 * <p>Translates {@code prompt/shell_environment.py}.
 *
 * @since 0.2.5
 */
public final class ShellEnvironmentPrompt {

    private ShellEnvironmentPrompt() {
    }

    private static boolean isWslBashPath(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.replace("/", "\\").toLowerCase();
        return normalized.endsWith("\\system32\\bash.exe")
                || normalized.endsWith("\\sysnative\\bash.exe")
                || normalized.contains("\\windowsapps\\bash.exe");
    }

    private static String existingExecutable(Path path) {
        try {
            if (Files.isRegularFile(path)) {
                return path.toString();
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static java.util.List<Path> dedupePaths(java.util.List<Path> paths) {
        Set<String> seen = new LinkedHashSet<>();
        java.util.List<Path> result = new java.util.ArrayList<>();
        for (Path path : paths) {
            String key = path.toString().toLowerCase();
            if (seen.add(key)) {
                result.add(path);
            }
        }
        return result;
    }

    private static java.util.List<Path> gitBashCandidates() {
        java.util.List<Path> candidates = new java.util.ArrayList<>();

        for (String envName : new String[]{"GIT_BASH", "GIT_BASH_PATH"}) {
            String envValue = System.getenv(envName);
            if (envValue != null && !envValue.isBlank()) {
                String expanded = envValue.strip().replace("\"", "");
                candidates.add(Paths.get(expanded));
            }
        }

        for (String baseEnv : new String[]{"ProgramFiles", "ProgramFiles(x86)", "LocalAppData"}) {
            String basePath = System.getenv(baseEnv);
            if (basePath != null && !basePath.isBlank()) {
                Path gitRoot = Paths.get(basePath, "Git");
                candidates.add(gitRoot.resolve("bin").resolve("bash.exe"));
                candidates.add(gitRoot.resolve("usr").resolve("bin").resolve("bash.exe"));
            }
        }

        String gitExe = which("git");
        if (gitExe != null) {
            Path gitPath = Paths.get(gitExe);
            Path parent = gitPath.getParent();
            while (parent != null) {
                if (parent.getFileName() != null
                        && parent.getFileName().toString().equalsIgnoreCase("git")) {
                    candidates.add(parent.resolve("bin").resolve("bash.exe"));
                    candidates.add(parent.resolve("usr").resolve("bin").resolve("bash.exe"));
                    break;
                }
                parent = parent.getParent();
            }
        }

        return dedupePaths(candidates);
    }

    private static String availableGitBash() {
        for (Path candidate : gitBashCandidates()) {
            String exe = existingExecutable(candidate);
            if (exe != null) {
                return exe;
            }
        }
        return null;
    }

    private static String availablePowershell() {
        for (String command : new String[]{"pwsh", "powershell"}) {
            String exe = which(command);
            if (exe != null) {
                return exe;
            }
        }
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot != null && !systemRoot.isBlank()) {
            return existingExecutable(Paths.get(systemRoot, "System32", "WindowsPowerShell",
                    "v1.0", "powershell.exe"));
        }
        return null;
    }

    private static String status(String language, String path) {
        if (path != null) {
            return "cn".equals(language) ? "可用，路径 `" + path + "`" : "available at `" + path + "`";
        }
        return "cn".equals(language) ? "不可用" : "unavailable";
    }

    private static String pathBashStatus(String language, String path) {
        if (path == null) {
            return "cn".equals(language) ? "不可用" : "unavailable";
        }
        if (isWslBashPath(path)) {
            return "cn".equals(language)
                    ? "`" + path + "`（WSL stub，不作为 Git Bash 使用）"
                    : "`" + path + "` (WSL stub; do not treat it as Git Bash)";
        }
        return "cn".equals(language) ? "可用，路径 `" + path + "`" : "available at `" + path + "`";
    }

    /** Return shell capability and selection guidance for the current host. */
    public static String buildShellEnvironmentPrompt(String language, String osType) {
        String pathBash = which("bash");

        if (osType != null && osType.startsWith("win")) {
            String powershell = availablePowershell();
            String gitBash = availableGitBash();
            if ("cn".equals(language)) {
                return "Shell 能力：\n"
                        + "- PowerShell：" + status(language, powershell) + "\n"
                        + "- Git Bash：" + status(language, gitBash) + "\n"
                        + "- PATH bash：" + pathBashStatus(language, pathBash) + "\n\n"
                        + "Shell 选择规则：\n"
                        + "- Windows 且 Git Bash 可用，或 PATH bash 明确不是 WSL stub 时，"
                        + "可以使用 bash/Git Bash 执行 POSIX 命令，"
                        + "例如 `ls`、`grep`、`cat`、`mkdir -p`、bash 脚本。\n"
                        + "- Windows 且 Git Bash 不可用、PATH bash 也不可用或只是 WSL stub 时，"
                        + "不要使用 POSIX 命令；优先使用 PowerShell 或 cmd。\n"
                        + "- PowerShell cmdlet 不要包在 bash 里执行，应直接使用 PowerShell。\n"
                        + "- 使用与当前平台匹配的命令和路径语法。";
            }
            return "Shell capabilities:\n"
                    + "- PowerShell: " + status(language, powershell) + "\n"
                    + "- Git Bash: " + status(language, gitBash) + "\n"
                    + "- PATH bash: " + pathBashStatus(language, pathBash) + "\n\n"
                    + "Shell selection rules:\n"
                    + "- On Windows, when Git Bash is available, or PATH bash is clearly not a WSL stub, "
                    + "use bash/Git Bash for POSIX commands such as `ls`, `grep`, `cat`, `mkdir -p`, "
                    + "and bash scripts.\n"
                    + "- On Windows, when Git Bash is unavailable and PATH bash is unavailable or only a "
                    + "WSL stub, do not use POSIX commands; prefer PowerShell or cmd.\n"
                    + "- Do not wrap PowerShell cmdlets in bash; invoke PowerShell directly.\n"
                    + "- Use command and path syntax that matches the current platform.";
        }

        String shellPath = which("bash");
        if (shellPath == null) {
            shellPath = which("sh");
        }
        if ("cn".equals(language)) {
            return "Shell 能力：\n"
                    + "- Bash/sh：" + status(language, shellPath) + "\n\n"
                    + "Shell 选择规则：\n"
                    + "- Linux/macOS 使用 bash/sh 风格命令；bash/sh 不可用时，"
                    + "使用当前平台实际可用的 Shell 或专用工具。\n"
                    + "- 使用与当前平台匹配的命令和路径语法。";
        }
        return "Shell capabilities:\n"
                + "- Bash/sh: " + status(language, shellPath) + "\n\n"
                + "Shell selection rules:\n"
                + "- On Linux/macOS, use bash/sh-style commands; if bash/sh is unavailable, "
                + "use the Shell actually available on the platform or a dedicated tool.\n"
                + "- Use command and path syntax that matches the current platform.";
    }

    /**
     * Minimal {@code which} replacement — searches PATH for an executable.
     */
    private static String which(String command) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) {
            return null;
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase().startsWith("win");
        String pathSep = isWindows ? ";" : ":";
        for (String dir : pathEnv.split(pathSep)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Paths.get(dir, command + (isWindows ? ".exe" : ""));
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
            Path bareCandidate = Paths.get(dir, command);
            if (Files.isExecutable(bareCandidate)) {
                return bareCandidate.toString();
            }
        }
        return null;
    }
}
