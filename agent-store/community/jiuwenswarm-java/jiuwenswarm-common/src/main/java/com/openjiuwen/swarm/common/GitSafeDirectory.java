package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

/**
 * Helpers for reporting Git dubious ownership checks.
 *
 * <p>Mirrors {@code jiuwenswarm/common/git_safe_directory.py}.
 */
public final class GitSafeDirectory {

    private static final List<String> DUBIOUS_OWNERSHIP_MARKERS = List.of(
            "detected dubious ownership in repository",
            "dubious ownership"
    );

    private GitSafeDirectory() {
    }

    /**
     * Return {@code true} when a git command failed because of safe.directory checks.
     *
     * @param returnCode the process exit code
     * @param stdout     the captured stdout (may be {@code null})
     * @param stderr     the captured stderr (may be {@code null})
     * @return {@code true} when dubious ownership markers are found in the output
     */
    public static boolean isDubiousOwnershipError(int returnCode, String stdout, String stderr) {
        if (returnCode == 0) {
            return false;
        }
        String output = ((stdout == null ? "" : stdout) + "\n" + (stderr == null ? "" : stderr)).toLowerCase();
        return DUBIOUS_OWNERSHIP_MARKERS.stream().anyMatch(output::contains);
    }

    /**
     * Normalize a project path for {@code git config safe.directory}.
     *
     * @param path the raw project path
     * @return the POSIX-form resolved absolute path, or the original string on failure
     */
    public static String safeDirectoryValue(String path) {
        try {
            Path resolved = Path.of(path).toRealPath();
            return resolved.toString().replace(FileSystems.getDefault().getSeparator(), "/");
        } catch (InvalidPathException | IOException e) {
            try {
                Path absolute = Path.of(path).toAbsolutePath().normalize();
                return absolute.toString().replace(FileSystems.getDefault().getSeparator(), "/");
            } catch (Exception ex) {
                return path;
            }
        }
    }

    /**
     * Return a user-facing command suggestion for Git safe.directory.
     *
     * @param path the raw project path
     * @return a localized command string
     */
    public static String safeDirectoryHint(String path) {
        String safeDir = safeDirectoryValue(path);
        return "请在终端执行: git config --global --add safe.directory " + safeDir;
    }
}
