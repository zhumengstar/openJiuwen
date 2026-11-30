/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.tui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.Paths;

/**
 * TUI-only HarmonyOS project inspection and persisted Agent context.
 *
 * <p>Mirrors Python's {@code harmonyos_project.py}. The persisted file is JiuwenSwarm-owned runtime state.
 * Project files are read only and every path derived from {@code build-profile.json5} is confined to the
 * selected project root.
 *
 * @since 0.2.5
 */
public final class HarmonyosProject {

    private static final ObjectMapper JSON = new ObjectMapper();

    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_DESCRIPTOR_BYTES = 2 * 1024 * 1024;
    static final String[] PROJECT_MARKERS = {"build-profile.json5", "oh-package.json5"};
    private static final Pattern SAFE_ID_RE = Pattern.compile("[^a-zA-Z0-9_-]+");

    private HarmonyosProject() {
    }

    // ── public API ────────────────────────────────────────

    public static Map<String, Object> inspectHarmonyosProject(String projectPath) {
        Path root = resolveProjectRoot(projectPath);
        List<String> warnings = new ArrayList<>();
        List<String> ambiguities = new ArrayList<>();
        List<String> sourceFiles = new ArrayList<>();
        Map<String, byte[]> descriptorSnapshots = new LinkedHashMap<>();
        List<String> watchedFiles = new ArrayList<>(List.of(
                "build-profile.json5", "oh-package.json5", "AppScope/app.json5"));

        Map<String, Object> buildProfile = readOptionalDescriptor(
                root, "build-profile.json5", sourceFiles, descriptorSnapshots);
        Map<String, Object> ohPackage = readOptionalDescriptor(
                root, "oh-package.json5", sourceFiles, descriptorSnapshots);
        if (buildProfile == null && ohPackage == null) {
            String markers = String.join(", ", PROJECT_MARKERS);
            throw new HarmonyosProjectError("not a HarmonyOS project: expected " + markers + " under " + root);
        }
        if (buildProfile == null) {
            warnings.add("build-profile.json5 is missing; products and modules cannot be discovered");
            buildProfile = new LinkedHashMap<>();
        }
        if (ohPackage == null) {
            warnings.add("oh-package.json5 is missing; package metadata is unavailable");
            ohPackage = new LinkedHashMap<>();
        }

        Map<String, Object> appScope = readOptionalDescriptor(
                root, "AppScope/app.json5", sourceFiles, descriptorSnapshots);
        if (appScope == null) {
            warnings.add("AppScope/app.json5 is missing; bundleName is unavailable");
            appScope = new LinkedHashMap<>();
        }

        Map<String, Object> appProfile = asDict(buildProfile.get("app"));
        List<Map<String, Object>> products = extractNamedEntries(
                appProfile.get("products"), "product", warnings);
        List<String> productNames = new ArrayList<>();
        for (Map<String, Object> item : products) productNames.add((String) item.get("name"));
        String defaultProduct = selectDefault(productNames, "default", "product", ambiguities);

        List<Map<String, Object>> buildModes = extractNamedEntries(
                appProfile.get("buildModeSet") != null ? appProfile.get("buildModeSet") : buildProfile.get("buildModeSet"),
                "build mode", warnings);
        List<String> buildModeNames = new ArrayList<>();
        for (Map<String, Object> item : buildModes) buildModeNames.add((String) item.get("name"));
        if (buildModeNames.isEmpty()) {
            buildModeNames.add("debug");
            warnings.add("no buildModeSet found; using devecocli default build mode 'debug'");
        }

        List<Map<String, Object>> modules = new ArrayList<>();
        Object rawModules = buildProfile.get("modules");
        if (rawModules == null) rawModules = List.of();
        if (!(rawModules instanceof List<?>)) {
            throw new HarmonyosProjectError("build-profile.json5 field 'modules' must be an array");
        }
        List<?> rawModuleList = (List<?>) rawModules;
        for (int index = 0; index < rawModuleList.size(); index++) {
            Object rawModule = rawModuleList.get(index);
            if (!(rawModule instanceof Map<?, ?>)) {
                warnings.add("modules[" + index + "] is not an object and was ignored");
                continue;
            }
            Map<String, Object> rm = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) rawModule);
            String name = cleanText(rm.get("name"));
            String srcPath = cleanText(rm.get("srcPath"));
            if (name == null || srcPath == null) {
                warnings.add("modules[" + index + "] is missing name or srcPath and was ignored");
                continue;
            }

            Path moduleDir = resolveProjectChild(root, srcPath, true);
            Path descriptorPath = moduleDir.resolve("src").resolve("main").resolve("module.json5");
            watchedFiles.add(relativePosix(root, descriptorPath));
            Map<String, Object> descriptor = readDescriptorAt(
                    root, descriptorPath, sourceFiles, descriptorSnapshots, false);
            boolean descriptorFound = descriptor != null;
            if (descriptor == null) {
                warnings.add("module '" + name + "' has no src/main/module.json5");
                descriptor = new LinkedHashMap<>();
            }
            Map<String, Object> moduleProfile = asDict(descriptor.get("module"));
            String declaredName = cleanText(moduleProfile.get("name"));
            if (declaredName != null && !declaredName.equals(name)) {
                warnings.add("module '" + name + "' descriptor declares name '" + declaredName + "'");
            }

            List<String> targets = extractModuleTargets(rm.get("targets"), name, warnings);
            List<Map<String, Object>> abilities = extractAbilities(moduleProfile.get("abilities"), name, warnings);
            String mainElement = cleanText(moduleProfile.get("mainElement"));
            String selectedAbility = selectAbility(name, abilities, mainElement, ambiguities);
            String moduleType = cleanText(moduleProfile.get("type"));

            Map<String, Object> module = new LinkedHashMap<>();
            module.put("name", name);
            module.put("type", moduleType);
            module.put("srcPath", relativePosix(root, moduleDir));
            module.put("targets", targets);
            module.put("mainElement", mainElement);
            module.put("abilities", abilities);
            module.put("selectedAbility", selectedAbility);
            module.put("descriptor", descriptorFound ? relativePosix(root, descriptorPath.toAbsolutePath().normalize()) : null);
            modules.add(module);
        }

        String selectedModule = selectModule(modules, ambiguities);
        String selectedAbility = null;
        if (selectedModule != null) {
            for (Map<String, Object> module : modules) {
                if (selectedModule.equals(module.get("name"))) {
                    selectedAbility = (String) module.get("selectedAbility");
                    break;
                }
            }
        }

        Map<String, Object> appMetadata = asDict(appScope.get("app"));
        String bundleName = cleanText(appMetadata.get("bundleName"));
        String packageName = cleanText(ohPackage.get("name"));
        String appLabel = cleanText(appMetadata.get("label"));
        if (appLabel != null && appLabel.startsWith("$")) appLabel = null;
        String projectName = packageName != null ? packageName
                : (appLabel != null ? appLabel : root.getFileName().toString());
        String projectId = projectId(root, projectName);

        if (modules.isEmpty()) warnings.add("no valid modules were discovered");
        if (productNames.isEmpty()) warnings.add("no products were discovered");

        List<String> normalizedWatchedFiles = new ArrayList<>(new HashSet<>(watchedFiles));
        Collections.sort(normalizedWatchedFiles);
        Map<String, byte[]> watchedSnapshots = new LinkedHashMap<>();
        for (String rp : normalizedWatchedFiles) {
            watchedSnapshots.put(rp, descriptorSnapshots.get(rp));
        }
        String sourceFingerprint = fingerprintDescriptorSnapshots(watchedSnapshots);

        Map<String, Object> project = new LinkedHashMap<>();
        project.put("id", projectId);
        project.put("name", projectName);
        project.put("path", root.toString());
        project.put("packageName", packageName);
        project.put("bundleName", bundleName);

        Map<String, Object> selected = new LinkedHashMap<>();
        selected.put("product", defaultProduct);
        selected.put("module", selectedModule);
        selected.put("ability", selectedAbility);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", SCHEMA_VERSION);
        result.put("kind", "harmonyos-project");
        result.put("project", project);
        result.put("products", products);
        result.put("defaultProduct", defaultProduct);
        result.put("buildModes", buildModeNames);
        result.put("modules", modules);
        result.put("selected", selected);
        result.put("ambiguities", ambiguities);
        result.put("warnings", warnings);
        result.put("sourceFiles", new ArrayList<>(new HashSet<>(sourceFiles)));
        @SuppressWarnings({"unchecked", "rawtypes"})
        List<Comparable<Object>> sfList = (List<Comparable<Object>>) (List) result.get("sourceFiles");
        Collections.sort(sfList);
        result.put("watchedFiles", normalizedWatchedFiles);
        result.put("sourceFingerprint", sourceFingerprint);
        result.put("updatedAt", utcNow());
        return result;
    }

    public static Path persistHarmonyosProjectContext(Map<String, Object> context) {
        if (Boolean.TRUE.equals(context.get("stale"))) {
            throw new HarmonyosProjectError("refusing to persist stale HarmonyOS project context");
        }
        Map<String, Object> project = asDict(context.get("project"));
        String projectPath = project.get("path") instanceof String s ? s.strip() : "";
        if (projectPath.isEmpty()) {
            throw new HarmonyosProjectError("context.project.path is required");
        }
        Path root = resolveProjectRoot(projectPath);
        String projectName = cleanText(project.get("name"));
        if (projectName == null) projectName = root.getFileName().toString();
        String pid = projectId(root, projectName);

        Map<String, Object> payload = new LinkedHashMap<>(context);
        payload.remove("stale");
        payload.remove("refreshError");
        payload.put("schemaVersion", SCHEMA_VERSION);
        payload.put("kind", "harmonyos-project");
        payload.computeIfAbsent("project", k -> new LinkedHashMap<>());
        @SuppressWarnings("unchecked")
        Map<String, Object> payloadProject = (Map<String, Object>) payload.get("project");
        payloadProject.put("id", pid);
        payloadProject.put("path", root.toString());
        payload.put("updatedAt", utcNow());

        Path stateDir = stateDir();
        ensureStateDir(stateDir);
        Path target = stateDir.resolve(pid + ".json");
        if (Files.isSymbolicLink(target)) {
            throw new HarmonyosProjectError("refusing symbolic-link state file: " + target);
        }

        Path tmp = null;
        try {
            String serialized = writeJsonSorted(payload) + "\n";
            tmp = Files.createTempFile(stateDir, "." + pid + ".", ".tmp");
            Files.writeString(tmp, serialized, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Windows: posix permissions not supported
            }
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new HarmonyosProjectError("failed to persist context: " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
        return target;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadHarmonyosProjectContext(String projectPath, boolean allowStale) {
        Path root;
        try {
            root = resolveProjectRoot(projectPath);
        } catch (HarmonyosProjectError e) {
            return null;
        }
        Path stateDir = stateDir();
        if (Files.isSymbolicLink(stateDir) || !Files.isDirectory(stateDir)) {
            return null;
        }

        String pathHash = sha256Hex(root.toString()).substring(0, 16);

        List<Path> matches = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(stateDir, "*-" + pathHash + ".json")) {
            stream.forEach(matches::add);
        } catch (IOException e) {
            return null;
        }
        matches.sort(Comparator.comparingLong(HarmonyosProject::stateMtime).reversed());

        for (Path match : matches) {
            if (Files.isSymbolicLink(match)) continue;
            Map<String, Object> payload;
            try {
                payload = JSON.readValue(match.toFile(), Map.class);
            } catch (Exception e) {
                continue;
            }
            if (!(payload.get("project") instanceof Map<?, ?> projMap)) continue;
            String storedPath = projMap.get("path") instanceof String s ? s : null;
            if (!root.toString().equals(storedPath)) continue;
            if (!Integer.valueOf(SCHEMA_VERSION).equals(payload.get("schemaVersion"))) continue;

            if (!contextIsFresh(root, payload)) {
                try {
                    Map<String, Object> refreshed = inspectHarmonyosProject(root.toString());
                    try {
                        persistHarmonyosProjectContext(refreshed);
                    } catch (Exception ignored) {}
                    return refreshed;
                } catch (HarmonyosProjectError e) {
                    if (!allowStale) return null;
                    Map<String, Object> stale = deepCopy(payload);
                    stale.put("stale", true);
                    stale.put("refreshError", clipText(e.getMessage(), 2000));
                    return stale;
                }
            }
            return payload;
        }
        return null;
    }

    // ── internal helpers ──────────────────────────────────

    static Path resolveProjectRoot(String projectPath) {
        String raw = projectPath.strip();
        if (raw.isEmpty()) {
            throw new HarmonyosProjectError("project path is required");
        }
        Path root = Path.of(raw).toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            throw new HarmonyosProjectError("project path does not exist: " + raw);
        }
        if (!Files.isDirectory(root)) {
            throw new HarmonyosProjectError("project path is not a directory: " + root);
        }
        return root;
    }

    private static Map<String, Object> readOptionalDescriptor(
            Path root, String relativePath,
            List<String> sourceFiles, Map<String, byte[]> descriptorSnapshots) {
        return readDescriptorAt(root, root.resolve(relativePath), sourceFiles, descriptorSnapshots, false);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readDescriptorAt(
            Path root, Path path,
            List<String> sourceFiles, Map<String, byte[]> descriptorSnapshots,
            boolean required) {
        String relativePath;
        try {
            relativePath = relativePosix(root, path);
        } catch (Exception e) {
            throw new HarmonyosProjectError("descriptor escapes project root: " + path);
        }
        Object[] resolvedArr = safeReadProjectFileBytes(root, path, !required, "read");
        Path resolved = (Path) resolvedArr[0];
        byte[] rawBytes = resolvedArr[1] == null ? null : (byte[]) resolvedArr[1];
        if (rawBytes == null) {
            descriptorSnapshots.put(relativePath, null);
            return null;
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8);
        assertJson5StructurallyComplete(text, path.toString());
        Object parsed;
        try {
            parsed = JSON.readValue(text, Object.class);
        } catch (Exception e) {
            throw new HarmonyosProjectError("cannot parse JSON5 descriptor " + resolved + ": " + e.getMessage());
        }
        if (!(parsed instanceof Map<?, ?>)) {
            throw new HarmonyosProjectError("descriptor root must be an object: " + resolved);
        }
        descriptorSnapshots.put(relativePath, rawBytes);
        String resolvedRelative = relativePosix(root, resolved != null ? resolved : path);
        sourceFiles.add(resolvedRelative);
        return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) parsed);
    }

    static Path resolveProjectChild(Path root, String rawPath, boolean expectDir) {
        Path candidate = root.resolve(rawPath).toAbsolutePath().normalize();
        if (!candidate.startsWith(root)) {
            throw new HarmonyosProjectError("module srcPath escapes project root or does not exist: '" + rawPath + "'");
        }
        assertNoSymlinkBetween(root, candidate);
        if (!Files.exists(candidate)) {
            throw new HarmonyosProjectError("module srcPath escapes project root or does not exist: '" + rawPath + "'");
        }
        if (expectDir && !Files.isDirectory(candidate)) {
            throw new HarmonyosProjectError("module srcPath is not a directory: '" + rawPath + "'");
        }
        return candidate;
    }

    private static boolean contextIsFresh(Path root, Map<String, Object> payload) {
        Object expected = payload.get("sourceFingerprint");
        Object watchedFiles = payload.get("watchedFiles");
        if (!(expected instanceof String) || !(watchedFiles instanceof List<?>)) return false;
        for (Object item : (List<?>) watchedFiles) {
            if (!(item instanceof String s) || s.isEmpty()) return false;
        }
        try {
            String current = descriptorFingerprint(root, (List<?>) watchedFiles);
            return expected.equals(current);
        } catch (HarmonyosProjectError e) {
            return false;
        }
    }

    static void assertJson5StructurallyComplete(String text, String path) {
        Deque<Character> stack = new ArrayDeque<>();
        Character inString = null;
        boolean escaped = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        int length = text.length();
        int index = 0;
        while (index < length) {
            char ch = text.charAt(index);
            char nxt = index + 1 < length ? text.charAt(index + 1) : '\0';
            if (inLineComment) {
                if (ch == '\n') inLineComment = false;
                index++;
                continue;
            }
            if (inBlockComment) {
                if (ch == '*' && nxt == '/') { inBlockComment = false; index += 2; continue; }
                index++; continue;
            }
            if (inString != null) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == inString) inString = null;
                index++; continue;
            }
            if (ch == '"' || ch == '\'') { inString = ch; index++; continue; }
            if (ch == '/' && nxt == '/') { inLineComment = true; index += 2; continue; }
            if (ch == '/' && nxt == '*') { inBlockComment = true; index += 2; continue; }
            if (ch == '{' || ch == '[') { stack.push(ch); index++; continue; }
            if (ch == '}' || ch == ']') {
                if (stack.isEmpty()) {
                    throw new HarmonyosProjectError("descriptor is structurally incomplete (unmatched " + ch + "): " + path);
                }
                char opener = stack.pop();
                if ((opener == '{' && ch != '}') || (opener == '[' && ch != ']')) {
                    throw new HarmonyosProjectError("descriptor is structurally incomplete (mismatched " + opener + ch + "): " + path);
                }
                index++; continue;
            }
            index++;
        }
        if (inString != null) {
            throw new HarmonyosProjectError("descriptor is structurally incomplete (truncated string): " + path);
        }
        if (inBlockComment) {
            throw new HarmonyosProjectError("descriptor is structurally incomplete (unclosed block comment): " + path);
        }
        if (!stack.isEmpty()) {
            throw new HarmonyosProjectError("descriptor is structurally incomplete (unclosed " + stack.peek() + "): " + path);
        }
    }

    private static Object[] safeReadProjectFileBytes(Path root, Path candidate, boolean missingOk, String errorVerb) {
        if (Files.isSymbolicLink(candidate)) {
            throw new HarmonyosProjectError("descriptor must not be a symbolic link: " + candidate);
        }
        if (!Files.exists(candidate)) {
            if (missingOk) return new Object[]{null, null};
            throw new HarmonyosProjectError("required descriptor is missing: " + candidate);
        }
        Path resolved = candidate.toAbsolutePath().normalize();
        if (!resolved.startsWith(root)) {
            throw new HarmonyosProjectError("descriptor escapes project root: " + candidate);
        }
        if (!Files.isRegularFile(resolved)) {
            throw new HarmonyosProjectError("descriptor is not a file: " + resolved);
        }
        try {
            long size = Files.size(resolved);
            if (size > MAX_DESCRIPTOR_BYTES) {
                throw new HarmonyosProjectError("descriptor is too large: " + resolved);
            }
            byte[] raw = Files.readAllBytes(resolved);
            return new Object[]{resolved, raw};
        } catch (HarmonyosProjectError e) {
            throw e;
        } catch (IOException e) {
            throw new HarmonyosProjectError("cannot " + errorVerb + " descriptor " + resolved + ": " + e.getMessage());
        }
    }

    private static String descriptorFingerprint(Path root, List<?> relativePaths) {
        Map<String, byte[]> snapshots = new LinkedHashMap<>();
        Set<String> sortedSet = new HashSet<>();
        for (Object rp : relativePaths) sortedSet.add(String.valueOf(rp));
        List<String> sorted = new ArrayList<>(sortedSet);
        Collections.sort(sorted);
        for (String relativePath : sorted) {
            Path relative = Path.of(relativePath);
            if (relative.isAbsolute()) {
                throw new HarmonyosProjectError("invalid descriptor fingerprint path: '" + relativePath + "'");
            }
            for (Path part : relative) {
                if ("..".equals(part.toString())) {
                    throw new HarmonyosProjectError("invalid descriptor fingerprint path: '" + relativePath + "'");
                }
            }
            Path candidate = root.resolve(relative);
            Object[] result = safeReadProjectFileBytes(root, candidate, true, "fingerprint");
            snapshots.put(relative.toString().replace('\\', '/'), (byte[]) result[1]);
        }
        return fingerprintDescriptorSnapshots(snapshots);
    }

    static String fingerprintDescriptorSnapshots(Map<String, byte[]> descriptorSnapshots) {
        MessageDigest digest = newDigest();
        List<String> sortedPaths = new ArrayList<>(descriptorSnapshots.keySet());
        Collections.sort(sortedPaths);
        for (String relativePath : sortedPaths) {
            digest.update(relativePath.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            byte[] raw = descriptorSnapshots.get(relativePath);
            if (raw == null) {
                digest.update("missing\0".getBytes(StandardCharsets.UTF_8));
                continue;
            }
            digest.update("file\0".getBytes(StandardCharsets.UTF_8));
            digest.update(raw);
            digest.update((byte) 0);
        }
        return "sha256:" + hex(digest.digest());
    }

    private static void assertNoSymlinkBetween(Path root, Path candidate) {
        Path absCandidate = candidate.toAbsolutePath();
        Path relative = root.relativize(absCandidate);
        Path current = root;
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new HarmonyosProjectError("symbolic links are not allowed in module srcPath: " + candidate);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractNamedEntries(Object raw, String label, List<String> warnings) {
        if (raw == null) return new ArrayList<>();
        if (!(raw instanceof List<?>)) {
            warnings.add(label + " list is not an array and was ignored");
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<?> items = (List<?>) raw;
        for (int index = 0; index < items.size(); index++) {
            Object item = items.get(index);
            if (!(item instanceof Map<?, ?>)) {
                warnings.add(label + "[" + index + "] is not an object and was ignored");
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) item);
            String name = cleanText(m.get("name"));
            if (name == null || seen.contains(name)) {
                warnings.add(label + "[" + index + "] has a missing or duplicate name and was ignored");
                continue;
            }
            seen.add(name);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            result.add(entry);
        }
        return result;
    }

    private static List<String> extractModuleTargets(Object raw, String moduleName, List<String> warnings) {
        List<Map<String, Object>> entries = extractNamedEntries(raw, "module " + moduleName + " target", warnings);
        List<String> result = new ArrayList<>();
        for (Map<String, Object> entry : entries) result.add((String) entry.get("name"));
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractAbilities(Object raw, String moduleName, List<String> warnings) {
        if (raw == null) return new ArrayList<>();
        if (!(raw instanceof List<?>)) {
            warnings.add("module '" + moduleName + "' abilities is not an array");
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<?> items = (List<?>) raw;
        for (int index = 0; index < items.size(); index++) {
            Object item = items.get(index);
            if (!(item instanceof Map<?, ?>)) {
                warnings.add("module '" + moduleName + "' ability[" + index + "] is not an object");
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) item);
            String name = cleanText(m.get("name"));
            if (name == null || seen.contains(name)) {
                warnings.add("module '" + moduleName + "' ability[" + index + "] has a missing or duplicate name");
                continue;
            }
            seen.add(name);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            entry.put("srcEntry", cleanText(m.get("srcEntry")));
            entry.put("exported", boolOr(m.get("exported"), false));
            result.add(entry);
        }
        return result;
    }

    private static String selectDefault(List<String> names, String preferred, String label, List<String> ambiguities) {
        if (names.contains(preferred)) return preferred;
        if (names.size() == 1) return names.get(0);
        if (names.size() > 1) {
            ambiguities.add("multiple " + label + "s found; select one explicitly: " + String.join(", ", names));
        }
        return null;
    }

    private static String selectModule(List<Map<String, Object>> modules, List<String> ambiguities) {
        List<String> entryModules = new ArrayList<>();
        for (Map<String, Object> item : modules) {
            if ("entry".equals(item.get("type"))) entryModules.add((String) item.get("name"));
        }
        if (entryModules.size() == 1) return entryModules.get(0);
        if (entryModules.size() > 1) {
            ambiguities.add("multiple entry modules found; select one explicitly: " + String.join(", ", entryModules));
            return null;
        }
        if (modules.size() == 1) return (String) modules.get(0).get("name");
        if (modules.size() > 1) {
            List<String> names = new ArrayList<>();
            for (Map<String, Object> item : modules) names.add((String) item.get("name"));
            ambiguities.add("no unique entry module found; select one explicitly: " + String.join(", ", names));
        }
        return null;
    }

    private static String selectAbility(String moduleName, List<Map<String, Object>> abilities,
                                         String mainElement, List<String> ambiguities) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> item : abilities) names.add((String) item.get("name"));
        if (mainElement != null && names.contains(mainElement)) return mainElement;
        if (mainElement != null && !names.contains(mainElement)) {
            ambiguities.add("module '" + moduleName + "' mainElement '" + mainElement + "' does not match an ability");
        }
        if (names.size() == 1) return names.get(0);
        if (names.size() > 1) {
            ambiguities.add("module '" + moduleName + "' has multiple abilities; select one explicitly: " + String.join(", ", names));
        }
        return null;
    }

    static Path stateDir() {
        return Paths.getUserWorkspaceDir().resolve("agent").resolve("workspace").resolve("harmonyos-projects");
    }

    private static void ensureStateDir(Path stateDir) {
        if (Files.isSymbolicLink(stateDir)) {
            throw new HarmonyosProjectError("state directory must not be a symbolic link: " + stateDir);
        }
        try {
            Files.createDirectories(stateDir);
        } catch (IOException e) {
            throw new HarmonyosProjectError("cannot create state directory: " + stateDir + ": " + e.getMessage());
        }
        if (!Files.isDirectory(stateDir)) {
            throw new HarmonyosProjectError("state path is not a directory: " + stateDir);
        }
    }

    private static String projectId(Path root, String name) {
        String slug = SAFE_ID_RE.matcher(name).replaceAll("-").replaceAll("^-+|-+$", "").toLowerCase();
        if (slug.isEmpty()) slug = "harmonyos-project";
        if (slug.length() > 48) slug = slug.substring(0, 48);
        String digest = sha256Hex(root.toString()).substring(0, 16);
        return slug + "-" + digest;
    }

    static String relativePosix(Path root, Path path) {
        Path relative = root.relativize(path.toAbsolutePath().normalize());
        return relative.toString().replace('\\', '/');
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asDict(Object value) {
        if (value instanceof Map<?, ?>) return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) value);
        return new LinkedHashMap<>();
    }

    static String cleanText(Object value) {
        if (!(value instanceof String s)) return null;
        s = s.strip();
        return s.isEmpty() ? null : s;
    }

    static String clipText(Object value, int limit) {
        String cleaned = cleanText(value);
        if (cleaned == null) return null;
        return cleaned.length() <= limit ? cleaned : cleaned.substring(0, limit) + "...[truncated]";
    }

    private static String utcNow() {
        return DateTimeFormatter.ISO_INSTANT.format(Instant.now());
    }

    private static long stateMtime(Path path) {
        try {
            if (Files.isSymbolicLink(path)) return -1;
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return -1;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> source) {
        try {
            return JSON.readValue(JSON.writeValueAsString(source), Map.class);
        } catch (Exception e) {
            return new LinkedHashMap<>(source);
        }
    }

    private static String writeJsonSorted(Map<String, Object> payload) {
        TreeMapWithSorting sorted = new TreeMapWithSorting(payload);
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(sorted);
        } catch (Exception e) {
            throw new HarmonyosProjectError("failed to serialize context: " + e.getMessage());
        }
    }

    private static boolean boolOr(Object value, boolean fallback) {
        if (value == null) return fallback;
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if (s.equalsIgnoreCase("true") || s.equals("1")) return true;
            if (s.equalsIgnoreCase("false") || s.equals("0")) return false;
        }
        if (value instanceof Number n) return n.intValue() != 0;
        return fallback;
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String sha256Hex(String input) {
        return hex(newDigest().digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** Wrapper to produce sorted JSON keys (mirrors Python's sort_keys=True). */
    private static class TreeMapWithSorting extends java.util.TreeMap<String, Object> {
        @SuppressWarnings("unchecked")
        TreeMapWithSorting(Map<String, Object> source) {
            putAllDeep(this, source);
        }
        @SuppressWarnings("unchecked")
        private static void putAllDeep(java.util.TreeMap<String, Object> dest, Map<String, Object> source) {
            for (Map.Entry<String, Object> e : source.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Map<?, ?> && !(v instanceof java.util.TreeMap)) {
                    java.util.TreeMap<String, Object> child = new java.util.TreeMap<>();
                    putAllDeep(child, (Map<String, Object>) (Map<?, ?>) v);
                    dest.put(e.getKey(), child);
                } else {
                    dest.put(e.getKey(), v);
                }
            }
        }
    }
}
