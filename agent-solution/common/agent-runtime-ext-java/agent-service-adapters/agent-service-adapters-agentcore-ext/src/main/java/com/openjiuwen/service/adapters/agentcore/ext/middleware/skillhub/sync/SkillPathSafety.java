/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Lexical and actual-parent validation. Managed trees never contain symbolic links.
 *
 * @since 2026-10-23
 */
public final class SkillPathSafety {
    /**
     * Rejects any candidate that escapes the managed root, including through links or dot segments.
     *
     * @param root directory the candidate must stay inside
     * @param candidate path to check
     * @return normalized absolute candidate
     */
    public Path requireUnder(Path root, Path candidate) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(candidate, "candidate");
        Path base = root.toAbsolutePath().normalize();
        Path target = candidate.toAbsolutePath().normalize();
        for (Path part : candidate) {
            if ("..".equals(part.toString())) {
                throw new IllegalArgumentException("Parent traversal is not allowed");
            }
        }
        if (!target.startsWith(base)) {
            throw new IllegalArgumentException("Path is outside the managed root");
        }
        Path current = target.getRoot();
        try {
            for (Path part : target) {
                current = current.resolve(part);
                if (Files.isSymbolicLink(current)) {
                    throw new IllegalArgumentException("Symbolic links are not allowed in managed paths");
                }
                if (
                        Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                        && Files.exists(base, LinkOption.NOFOLLOW_LINKS) && current.startsWith(base)
                                && !current.toRealPath().startsWith(base.toRealPath())) {
                    throw new IllegalArgumentException("Actual path is outside the managed root");
                }
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("Cannot validate managed path", error);
        }
        return target;
    }

    /**
     * Whether an untrusted relative path carries a separator or drive marker of any supported platform.
     *
     * @param relative relative path to inspect, never null
     * @return true when the path must be rejected
     */
    private static boolean hasReservedCharacter(String relative) {
        return relative.indexOf(':') >= 0 || relative.indexOf('\\') >= 0 || relative.indexOf('\0') >= 0;
    }

    /**
     * Resolve an untrusted manifest or archive path, rejecting cross-platform absolute paths.
     *
     * @param root managed root the relative path must stay inside
     * @param relative untrusted relative path
     * @return resolved absolute path under the root
     */
    public Path resolveRelative(Path root, String relative) {
        if (relative == null || relative.isBlank()) {
            throw new IllegalArgumentException("A portable relative path is required");
        }
        if (relative.startsWith("/") || relative.startsWith("\\") || hasReservedCharacter(relative)) {
            throw new IllegalArgumentException("A portable relative path is required");
        }
        Path path = Path.of(relative);
        if (path.isAbsolute()) {
            throw new IllegalArgumentException("Absolute paths are not allowed");
        }
        return requireUnder(root, root.resolve(path));
    }

    /**
     * Derives the stable directory name for one skill.
     *
     * @param adapterType adapter that owns the skill
     * @param skillId hub skill identifier
     * @return 32 hex character directory key
     */
    public String directoryKey(String adapterType, String skillId) {
        if (adapterType == null || adapterType.isBlank() || skillId == null || skillId.isBlank()) {
            throw new IllegalArgumentException("Adapter type and stable skill ID are required");
        }
        return sha256((adapterType.length() + ":" + adapterType + skillId).getBytes(StandardCharsets.UTF_8))
                .substring(0, 32);
    }

    /**
     * Builds the registry name Core uses for one skill.
     *
     * @param displayName hub display name, may be blank
     * @param directoryKey directory key of the skill
     * @return local name unique inside the registry
     */
    public String localName(String displayName, String directoryKey) {
        if (directoryKey == null || !directoryKey.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("A derived directory key is required");
        }
        String readable = displayName == null ? "skill"
                : displayName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (readable.isEmpty()) {
            readable = "skill";
        }
        // Keep the full stable suffix, including on case-insensitive file systems.
        readable = readable.substring(0, Math.min(readable.length(), 28)).replaceAll("-+$", "");
        return "sk-" + readable + "-" + directoryKey;
    }

    /**
     * Reads the skill metadata of one directory without following links out of it.
     *
     * @param root skill directory
     * @return parsed skill content
     * @throws IOException when the directory cannot be read
     */
    public SkillContent inspectSkill(Path root) throws IOException {
        Path absolute = requireUnder(root, root);
        if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Skill root is not a directory");
        }
        Path markdown = skillMarkdown(absolute);
        if (Files.size(markdown) > 10L * 1024 * 1024) {
            throw new IOException("SKILL.md exceeds the core 10 MiB limit");
        }
        String text = Files.readString(markdown, StandardCharsets.UTF_8).replace("\r\n", "\n");
        if (!text.startsWith("---\n")) {
            throw new IOException("SKILL.md requires YAML front matter");
        }
        int end = text.indexOf("\n---", 4);
        if (end < 0) {
            throw new IOException("SKILL.md has incomplete YAML front matter");
        }
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(options)).load(text.substring(4, end));
        } catch (YAMLException error) {
            throw new IOException("Invalid SKILL.md YAML front matter", error);
        }
        if (
                !(loaded instanceof Map<?, ?> metadata) || !(metadata.get("description") instanceof String description)
                || description.isBlank()) {
            throw new IOException("SKILL.md requires a non-empty string description");
        }
        return new SkillContent(description, contentDigest(absolute), Files.getLastModifiedTime(markdown).toMillis());
    }

    /**
     * Locates the skill markdown file, tolerating the mixed-case names hubs publish.
     *
     * @param root skill directory
     * @return path of the skill markdown file
     * @throws IOException when the directory cannot be listed
     */
    public Path skillMarkdown(Path root) throws IOException {
        try (var files = Files.list(root)) {
            List<Path> markdown = files.filter(path -> path.getFileName().toString().equalsIgnoreCase("SKILL.md"))
                    .toList();
            if (markdown.size() != 1 || !Files.isRegularFile(markdown.get(0), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("A skill root must contain exactly one regular SKILL.md");
            }
            return requireUnder(root, markdown.get(0));
        }
    }

    /**
     * Canonical tree digest excludes timestamps and archive container metadata.
     *
     * @param root skill directory to digest
     * @return canonical digest of the directory tree
     * @throws IOException when the file system cannot be read or written
     */
    public String contentDigest(Path root) throws IOException {
        MessageDigest hash = digest();
        Path base = root.toAbsolutePath().normalize();
        try (var walk = Files.walk(base)) {
            List<Path> entries = walk.filter(path -> !path.equals(base))
                    .sorted((left, right) -> portable(base.relativize(left))
                            .compareTo(portable(base.relativize(right))))
                    .toList();
            for (Path path : entries) {
                requireUnder(base, path);
                boolean directory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
                if (!directory && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Only regular files and directories are allowed in a skill");
                }
                if (
                        !directory && path.getFileName().toString().equalsIgnoreCase("SKILL.md")
                        && !path.getParent().equals(base)) {
                    throw new IOException("Nested skill roots are ambiguous");
                }
                byte[] name = portable(base.relativize(path)).getBytes(StandardCharsets.UTF_8);
                hash.update((byte) (directory ? 'D' : 'F'));
                hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(name.length).array());
                hash.update(name);
                if (!directory) {
                    hash.update(executableBits(path));
                    hash.update(ByteBuffer.allocate(Long.BYTES).putLong(Files.size(path)).array());
                    try (InputStream input = Files.newInputStream(path)) {
                        byte[] buffer = new byte[8192];
                        for (int read; (read = input.read(buffer)) >= 0;) {
                            hash.update(buffer, 0, read);
                        }
                    }
                }
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static byte executableBits(Path file) throws IOException {
        if (!Files.getFileStore(file).supportsFileAttributeView("posix")) {
            return 0;
        }
        var permissions = Files.getPosixFilePermissions(file);
        int bits = 0;
        if (permissions.contains(PosixFilePermission.OWNER_EXECUTE)) {
            bits |= 4;
        }
        if (permissions.contains(PosixFilePermission.GROUP_EXECUTE)) {
            bits |= 2;
        }
        if (permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) {
            bits |= 1;
        }
        return (byte) bits;
    }

    /**
     * Read back the actual filesystem timestamp, accounting for coarse timestamp precision.
     *
     * @param skillRoot skill directory whose markdown timestamp must advance
     * @param previousMillis timestamp previously published for the same content
     * @return timestamp actually recorded on disk
     * @throws IOException when the file system cannot be read or written
     */
    public long advanceSkillMtime(Path skillRoot, long previousMillis) throws IOException {
        Path markdown = skillMarkdown(skillRoot);
        long desired = Math.max(System.currentTimeMillis(), Math.addExact(previousMillis, 2000));
        for (int attempt = 0; attempt < 4; attempt++) {
            Files.setLastModifiedTime(markdown, FileTime.fromMillis(desired + attempt * 2000L));
            long actual = Files.getLastModifiedTime(markdown).toMillis();
            if (actual > previousMillis) {
                return actual;
            }
        }
        throw new IOException("SKILL.md mtime could not be advanced on this filesystem");
    }

    static String portable(Path path) {
        return path.toString().replace('\\', '/');
    }

    public record SkillContent(String description, String contentDigest, long skillMdMtime) {
    }

    static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
