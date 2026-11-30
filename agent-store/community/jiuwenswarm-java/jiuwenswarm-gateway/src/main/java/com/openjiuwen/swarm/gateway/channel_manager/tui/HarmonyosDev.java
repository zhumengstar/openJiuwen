/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.tui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.Paths;

/**
 * DevEco CLI bootstrap support for the TUI channel.
 *
 * <p>Mirrors Python's {@code harmonyos_dev.py}. Installs/manages the built-in HarmonyOS DevVS Code
 * "skill suite" — npm/devecocli install, atomic suite replacement, metadata digesting,
 * streaming install tasks.
 *
 * @since 0.2.5
 */
public final class HarmonyosDev {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final double DEFAULT_COMMAND_TIMEOUT_SECONDS = 30.0;
    static final double INSTALL_TIMEOUT_SECONDS = 5 * 60.0;
    static final double UPDATE_TIMEOUT_SECONDS = 3 * 60.0;
    static final double INIT_TIMEOUT_SECONDS = 2 * 60.0;
    static final double COMMAND_TERMINATION_TIMEOUT_SECONDS = 5.0;
    static final int MAX_COMMAND_OUTPUT_BYTES = 1024 * 1024;
    static final int COMMAND_OUTPUT_READ_CHUNK_BYTES = 64 * 1024;
    static final int MIN_NODE_MAJOR_VERSION = 18;
    static final String DEVECOCLI_NPM_PACKAGE = "@deveco/deveco-cli@latest";
    static final int NPM_FETCH_TIMEOUT_MILLISECONDS = 30_000;
    static final int NPM_FETCH_RETRIES = 1;
    static final String HARMONYOS_DEV_SUITE_NAME = "harmonyos-dev-suite";
    static final String HARMONYOS_DEV_SUITE_VERSION = "1";
    static final String HARMONYOS_DEV_SUITE_METADATA = ".jiuwenswarm-managed.json";
    static final int HARMONYOS_DEV_SUITE_METADATA_SCHEMA = 1;
    static final Set<String> HARMONYOS_DEV_SUITE_HISTORICAL_OFFICIAL_DIGESTS = Set.of(
            "9b6658ba256a3b24ae0c5c8c23b4055993cb7d69fe1cc8eab18a515632681470"
    );
    static final String DEVECO_BASE_SKILL_NAME = "deveco-cli";
    static final String HARMONYOS_KNOWLEDGE_MCP_NAME = "harmonyos_developer_knowledge";
    static final String HARMONYOS_KNOWLEDGE_MCP_URL =
            "https://connect-api.cloud.huawei.com/api/developerknowledge/mcp";
    static final List<String> HARMONYOS_KNOWLEDGE_MCP_TOOLS = List.of("searchDocuments", "getDocumentsById");

    private HarmonyosDev() {
    }

    // ── public API ────────────────────────────────────────

    public static CompletableFuture<Map<String, Object>> runHarmonyosProjectInit(Map<String, Object> params) {
        return CompletableFuture.supplyAsync(() -> {
            Object rawPath = params.get("path");
            if (rawPath == null) rawPath = params.get("project_dir");
            if (rawPath == null) rawPath = params.get("cwd");
            if (!(rawPath instanceof String) || ((String) rawPath).strip().isEmpty()) {
                throw new HarmonyosProjectError("project path is required");
            }
            String pathStr = ((String) rawPath).strip();
            Map<String, Object> context = HarmonyosProject.inspectHarmonyosProject(pathStr);
            Path statePath = HarmonyosProject.persistHarmonyosProjectContext(context);

            return detectExecutable("devecocli", List.of("devecocli", "--version")).thenApply(runtime -> {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("ok", true);
                result.put("context", context);
                result.put("runtime", Map.of("devecocli", runtime));
                result.put("statePath", statePath.toString());
                return result;
            }).join();
        });
    }

    public static CompletableFuture<Map<String, Object>> runHarmonyosDevInit(Map<String, Object> params) {
        return CompletableFuture.supplyAsync(() -> {
            boolean installConfirmed = Boolean.TRUE.equals(params.get("installDevecocliConfirmed"));
            boolean updateConfirmed = Boolean.TRUE.equals(params.get("updateDevecocliConfirmed"));
            boolean updateSkipped = Boolean.TRUE.equals(params.get("skipDevecocliUpdate"));
            if (updateConfirmed && updateSkipped) {
                throw new IllegalArgumentException(
                        "updateDevecocliConfirmed and skipDevecocliUpdate are mutually exclusive");
            }

            Path skillsDir = Paths.getAgentSkillsDir().toAbsolutePath().normalize();
            try {
                Files.createDirectories(skillsDir);
            } catch (IOException e) {
                throw new RuntimeException("cannot create skills dir: " + skillsDir, e);
            }
            Set<String> beforeSkillFiles = findSkillFiles(skillsDir);

            Map<String, Object> runtime = new LinkedHashMap<>();
            runtime.put("devecocli", detectExecutable("devecocli", List.of("devecocli", "--version")).join());

            Map<String, Object> actions = new LinkedHashMap<>();
            actions.put("skillsPath", skillsDir.toString());
            actions.put("skillsPathSource", "jiuwenswarm.common.Paths.getAgentSkillsDir");
            actions.put("installDevecocliAttempted", false);
            actions.put("updateDevecocliAttempted", false);
            actions.put("initSkillAttempted", false);
            actions.put("installSuiteAttempted", false);

            boolean needsConfirmation = false;
            boolean needsUpdateConfirmation = false;
            @SuppressWarnings("unchecked")
            boolean devecocliWasAvailable = boolOr(asMap(runtime.get("devecocli")).get("ok"), false);

            // Install devecocli if not found
            if (!boolOr(asMap(runtime.get("devecocli")).get("ok"), false)) {
                runtime.put("node", detectNode().join());
                @SuppressWarnings("unchecked")
                Map<String, Object> nodeResult = (Map<String, Object>) runtime.get("node");
                if (!boolOr(nodeResult.get("supported"), false)) {
                    actions.put("installDevecocli", Map.of(
                            "ok", false, "skipped", true,
                            "reason", "Node.js >= " + MIN_NODE_MAJOR_VERSION + " is required; "
                                    + "install or upgrade Node.js manually"));
                } else {
                    runtime.put("npm", detectExecutable("npm", List.of("npm", "--version")).join());
                    @SuppressWarnings("unchecked")
                    Map<String, Object> npmResult = (Map<String, Object>) runtime.get("npm");
                    if (boolOr(npmResult.get("ok"), false)) {
                        @SuppressWarnings("unchecked")
                        String npmPath = (String) npmResult.get("path");
                        List<String> installCommand = devecocliInstallCommand(npmPath);
                        if (installConfirmed) {
                            actions.put("installDevecocliAttempted", true);
                            actions.put("installDevecocli", installDevecocli(npmPath).join());
                            runtime.put("devecocli", detectExecutable("devecocli", List.of("devecocli", "--version")).join());
                        } else {
                            needsConfirmation = true;
                            actions.put("installDevecocli", Map.of(
                                    "ok", false, "skipped", true, "requiresConfirmation", true,
                                    "reason", "user confirmation is required before global npm install",
                                    "command", installCommand));
                        }
                    } else {
                        actions.put("installDevecocli", Map.of(
                                "ok", false, "skipped", true,
                                "reason", "npm is not available"));
                    }
                }
            }

            // Update devecocli if already available
            @SuppressWarnings("unchecked")
            Map<String, Object> devecocliResult = (Map<String, Object>) runtime.get("devecocli");
            if (devecocliWasAvailable) {
                String devecocliPath = (String) devecocliResult.get("path");
                if (updateConfirmed) {
                    actions.put("updateDevecocliAttempted", true);
                    actions.put("updateDevecocli", updateDevecocli(devecocliPath).join());
                    @SuppressWarnings("unchecked")
                    Map<String, Object> updateAction = (Map<String, Object>) actions.get("updateDevecocli");
                    if (Boolean.TRUE.equals(updateAction.get("ok"))) {
                        runtime.put("devecocli", detectExecutable("devecocli", List.of("devecocli", "--version")).join());
                        @SuppressWarnings("unchecked")
                        Map<String, Object> recheck = (Map<String, Object>) runtime.get("devecocli");
                        if (!boolOr(recheck.get("ok"), false)) {
                            actions.put("updateDevecocli", mergeMaps(updateAction, Map.of(
                                    "ok", false,
                                    "error", "devecocli update completed, but the updated executable could not be verified",
                                    "postUpdateVerification", recheck)));
                        }
                    }
                } else if (updateSkipped) {
                    actions.put("updateDevecocli", Map.of(
                            "ok", true, "skipped", true,
                            "reason", "user chose to continue without updating devecocli",
                            "command", List.of(devecocliPath, "update")));
                } else {
                    needsUpdateConfirmation = true;
                    actions.put("updateDevecocli", Map.of(
                            "ok", false, "skipped", true, "requiresConfirmation", true,
                            "reason", "user confirmation is required before updating devecocli",
                            "command", List.of(devecocliPath, "update")));
                }
            } else if (boolOr(devecocliResult.get("ok"), false)
                    && actions.get("installDevecocli") instanceof Map<?, ?> installAction
                    && Boolean.TRUE.equals(installAction.get("ok"))) {
                actions.put("updateDevecocli", Map.of(
                        "ok", true, "skipped", true,
                        "reason", "freshly installed @latest; no additional update is required"));
            } else if (boolOr(devecocliResult.get("ok"), false)) {
                actions.put("updateDevecocli", Map.of(
                        "ok", false, "skipped", true,
                        "reason", "devecocli became visible, but the confirmed installation did not "
                                + "finish successfully; Skill initialization was not attempted"));
            } else {
                actions.put("updateDevecocli", Map.of(
                        "ok", false, "skipped", true,
                        "reason", "devecocli is not available"));
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> updateAction = (Map<String, Object>) actions.get("updateDevecocli");
            boolean updateActionOk = Boolean.TRUE.equals(updateAction.get("ok"));
            boolean updateOk = updateActionOk && !needsUpdateConfirmation;
            boolean updateFailedAfterConfirm = devecocliWasAvailable && updateConfirmed && !updateActionOk;
            if (updateFailedAfterConfirm) {
                actions.put("initSkill", Map.of(
                        "ok", false, "skipped", true,
                        "reason", "devecocli update failed; Skill refresh was not attempted"));
            }

            devecocliResult = (Map<String, Object>) runtime.get("devecocli");
            if (boolOr(devecocliResult.get("ok"), false) && updateOk) {
                actions.put("initSkillAttempted", true);
                String devecocliPath = (String) devecocliResult.get("path");
                CommandResult initResult = runCommand(List.of(
                        devecocliPath, "init", "--skill", "--path", skillsDir.toString(), "--force"),
                        INIT_TIMEOUT_SECONDS).join();
                actions.put("initSkill", initResult.toMap());
            } else if (!actions.containsKey("initSkill")) {
                actions.put("initSkill", Map.of(
                        "ok", false, "skipped", true,
                        "reason", needsUpdateConfirmation
                                ? "waiting for devecocli update confirmation"
                                : "devecocli is not available"));
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> initAction = (Map<String, Object>) actions.get("initSkill");
            boolean initOk = Boolean.TRUE.equals(initAction.get("ok"));
            Path baseSkillPath = skillsDir.resolve(DEVECO_BASE_SKILL_NAME).resolve("SKILL.md");
            boolean baseSkillFound = initOk && Files.isRegularFile(baseSkillPath);

            if (baseSkillFound) {
                actions.put("installSuiteAttempted", true);
                actions.put("installSuite", installBuiltinHarmonyosDevSuite(skillsDir));
            } else {
                actions.put("installSuite", Map.of(
                        "ok", false, "skipped", true,
                        "reason", "devecocli base Skill was not verified"));
            }

            Set<String> afterSkillFiles = findSkillFiles(skillsDir);
            @SuppressWarnings("unchecked")
            Map<String, Object> suiteAction = (Map<String, Object>) actions.get("installSuite");
            boolean suiteOk = Boolean.TRUE.equals(suiteAction.get("ok"));
            Path suiteSkillPath = skillsDir.resolve(HARMONYOS_DEV_SUITE_NAME).resolve("SKILL.md");
            boolean suiteSkillFound = Files.isRegularFile(suiteSkillPath);
            boolean verificationOk = baseSkillFound && suiteOk && suiteSkillFound;

            Set<String> newSkillFiles = new HashSet<>(afterSkillFiles);
            newSkillFiles.removeAll(beforeSkillFiles);
            List<String> sortedAfter = new ArrayList<>(afterSkillFiles);
            Collections.sort(sortedAfter);
            List<String> sortedNew = new ArrayList<>(newSkillFiles);
            Collections.sort(sortedNew);

            Map<String, Object> skillVerification = new LinkedHashMap<>();
            skillVerification.put("checked", initOk);
            skillVerification.put("ok", verificationOk);
            skillVerification.put("skillsPath", skillsDir.toString());
            skillVerification.put("skillCount", afterSkillFiles.size());
            skillVerification.put("skillFiles", sortedAfter);
            skillVerification.put("newSkillFiles", sortedNew);
            skillVerification.put("baseSkillFound", baseSkillFound);
            skillVerification.put("baseSkillPath", baseSkillPath.toString());
            skillVerification.put("suiteSkillFound", suiteSkillFound);
            skillVerification.put("suiteSkillPath", suiteSkillPath.toString());
            skillVerification.put("reason", verificationOk
                    ? "devecocli base Skill and HarmonyOS Dev Suite verified"
                    : "required HarmonyOS Skills were not fully verified");

            devecocliResult = (Map<String, Object>) runtime.get("devecocli");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", boolOr(devecocliResult.get("ok"), false) && updateOk && initOk && verificationOk);
            result.put("needsConfirmation", needsConfirmation);
            result.put("needsUpdateConfirmation", needsUpdateConfirmation);
            result.put("runtime", runtime);
            result.put("actions", actions);
            result.put("skillVerification", skillVerification);
            result.put("knowledgeMcp", Map.of(
                    "status", "available",
                    "config", Map.of(
                            "name", HARMONYOS_KNOWLEDGE_MCP_NAME,
                            "enabled", true,
                            "transport", "streamable-http",
                            "url", HARMONYOS_KNOWLEDGE_MCP_URL,
                            "timeout_s", 60),
                    "expectedTools", HARMONYOS_KNOWLEDGE_MCP_TOOLS));
            return result;
        });
    }

    // ── executable detection ───────────────────────────────

    public static CompletableFuture<Map<String, Object>> detectExecutable(String name, List<String> versionCommand) {
        return CompletableFuture.supplyAsync(() -> {
            String exePath = which(name);
            if (exePath == null) {
                return Map.of("ok", false, "name", name, "path", null, "version", null,
                        "error", name + " not found in PATH");
            }
            List<String> fullCommand = new ArrayList<>();
            fullCommand.add(exePath);
            fullCommand.addAll(versionCommand.subList(1, versionCommand.size()));
            CommandResult result = runCommand(fullCommand, DEFAULT_COMMAND_TIMEOUT_SECONDS).join();
            String versionOutput = (result.stdout != null && !result.stdout.isEmpty() ? result.stdout : result.stderr).strip();
            String version = versionOutput.isEmpty() ? null : versionOutput.split("\n", 2)[0].strip();
            Map<String, Object> ret = new LinkedHashMap<>();
            ret.put("ok", result.ok);
            ret.put("name", name);
            ret.put("path", exePath);
            ret.put("version", version);
            ret.put("error", result.error);
            ret.put("command", result.toMap());
            return ret;
        });
    }

    public static CompletableFuture<Map<String, Object>> detectNode() {
        return detectExecutable("node", List.of("node", "--version")).thenApply(result -> {
            Integer major = parseNodeMajor((String) result.get("version"));
            Map<String, Object> enriched = new LinkedHashMap<>(result);
            enriched.put("major", major);
            enriched.put("minimumMajor", MIN_NODE_MAJOR_VERSION);
            enriched.put("supported", boolOr(result.get("ok"), false) && major != null && major >= MIN_NODE_MAJOR_VERSION);
            if (boolOr(result.get("ok"), false) && major == null) {
                enriched.put("error", "unable to parse Node.js version: " + result.get("version"));
            } else if (boolOr(result.get("ok"), false) && !boolOr(enriched.get("supported"), false)) {
                enriched.put("error", "Node.js " + major + " is too old; version >= " + MIN_NODE_MAJOR_VERSION + " is required");
            }
            return enriched;
        });
    }

    // ── devecocli install/update ──────────────────────────

    public static CompletableFuture<Map<String, Object>> installDevecocli(String npmPath) {
        return runCommand(devecocliInstallCommand(npmPath), INSTALL_TIMEOUT_SECONDS)
                .thenApply(result -> {
                    Map<String, Object> payload = result.toMap();
                    if (result.ok) return payload;
                    String detail = (result.error != null ? result.error : "") + "\n"
                            + result.stderr + "\n" + result.stdout;
                    detail = detail.toLowerCase();
                    List<String> networkMarkers = List.of(
                            "eai_again", "econnrefused", "econnreset", "enetunreach", "etimedout", "network");
                    if (result.timedOut) {
                        payload.put("error", "devecocli installation timed out after "
                                + (long) INSTALL_TIMEOUT_SECONDS + "s and was stopped. Check npm registry "
                                + "access with `npm ping`, then retry /harmonyos-dev-init; run the "
                                + "displayed install command in a terminal if full npm logs are needed.");
                    } else if (containsAny(detail, "eacces", "eperm", "permission denied")) {
                        payload.put("error", (result.error != null ? result.error : "npm global install failed")
                                + ". Check the writable global npm prefix with `npm config get prefix`, "
                                + "then retry /harmonyos-dev-init.");
                    } else if (containsAny(detail, networkMarkers)) {
                        payload.put("error", (result.error != null ? result.error : "npm global install failed")
                                + ". Check npm registry access with `npm ping`, then retry /harmonyos-dev-init.");
                    }
                    return payload;
                });
    }

    static List<String> devecocliInstallCommand(String npmPath) {
        return List.of(npmPath, "install", "-g", DEVECOCLI_NPM_PACKAGE,
                "--no-audit", "--no-fund",
                "--fetch-timeout=" + NPM_FETCH_TIMEOUT_MILLISECONDS,
                "--fetch-retries=" + NPM_FETCH_RETRIES);
    }

    public static CompletableFuture<Map<String, Object>> updateDevecocli(String devecocliPath) {
        return runCommand(List.of(devecocliPath, "update"), UPDATE_TIMEOUT_SECONDS)
                .thenApply(CommandResult::toMap);
    }

    // ── suite installation ────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> installBuiltinHarmonyosDevSuite(Path skillsDir) {
        Path source = builtinHarmonyosDevSuiteDir();
        Path target = skillsDir.resolve(HARMONYOS_DEV_SUITE_NAME);
        if (!Files.isRegularFile(source.resolve("SKILL.md"))) {
            return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                    "error", "built-in suite is missing SKILL.md: " + source);
        }
        if (containsSymlink(source)) {
            return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                    "error", "built-in suite contains a symbolic link: " + source);
        }
        String sourceDigest = suiteTreeDigest(source);
        if (Files.isSymbolicLink(target)) {
            return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                    "error", "suite target must not be a symbolic link: " + target);
        }
        if (Files.exists(target)) {
            if (!Files.isDirectory(target) || !Files.isRegularFile(target.resolve("SKILL.md"))) {
                return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                        "error", "invalid existing suite target: " + target);
            }
            if (containsSymlink(target)) {
                return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                        "error", "existing suite contains a symbolic link: " + target);
            }
            String targetDigest = suiteTreeDigest(target);
            Map<String, Object> metadata = readSuiteMetadata(target);
            if (targetDigest.equals(sourceDigest)) {
                writeSuiteMetadata(target, sourceDigest);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("ok", true);
                r.put("name", HARMONYOS_DEV_SUITE_NAME);
                r.put("sourcePath", source.toString());
                r.put("targetPath", target.toString());
                r.put("alreadyInstalled", true);
                r.put("managed", true);
                r.put("version", HARMONYOS_DEV_SUITE_VERSION);
                r.put("sourceDigest", sourceDigest);
                return r;
            }
            boolean managedMatch = metadataMatchesInstalledTree(metadata, targetDigest);
            boolean historicalOfficial = HARMONYOS_DEV_SUITE_HISTORICAL_OFFICIAL_DIGESTS.contains(targetDigest);
            if (managedMatch || historicalOfficial) {
                replaceSuiteAtomically(source, target, sourceDigest);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("ok", true);
                r.put("name", HARMONYOS_DEV_SUITE_NAME);
                r.put("sourcePath", source.toString());
                r.put("targetPath", target.toString());
                r.put("alreadyInstalled", false);
                r.put("updated", true);
                r.put("managed", true);
                r.put("historicalOfficial", historicalOfficial && !managedMatch);
                r.put("version", HARMONYOS_DEV_SUITE_VERSION);
                r.put("previousDigest", targetDigest);
                r.put("sourceDigest", sourceDigest);
                return r;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("name", HARMONYOS_DEV_SUITE_NAME);
            r.put("targetPath", target.toString());
            r.put("conflict", true);
            r.put("error", "existing suite is unmanaged or was modified; refusing to overwrite: " + target);
            return r;
        }

        // Fresh install: stage in temp dir, then rename
        Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory(skillsDir, "." + HARMONYOS_DEV_SUITE_NAME + ".");
            Path staged = tmpDir.resolve(HARMONYOS_DEV_SUITE_NAME);
            copyTree(source, staged);
            if (!Files.isRegularFile(staged.resolve("SKILL.md"))) {
                return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                        "error", "staged suite is missing SKILL.md");
            }
            writeSuiteMetadata(staged, sourceDigest);
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            return Map.of("ok", false, "name", HARMONYOS_DEV_SUITE_NAME,
                    "error", "failed to stage suite: " + e.getMessage());
        } finally {
            if (tmpDir != null) deleteTree(tmpDir);
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("name", HARMONYOS_DEV_SUITE_NAME);
        r.put("sourcePath", source.toString());
        r.put("targetPath", target.toString());
        r.put("alreadyInstalled", false);
        r.put("managed", true);
        r.put("version", HARMONYOS_DEV_SUITE_VERSION);
        r.put("sourceDigest", sourceDigest);
        return r;
    }

    static String suiteTreeDigest(Path root) {
        MessageDigest digest = newDigest();
        List<Path> allFiles = new ArrayList<>();
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(allFiles::add);
        } catch (IOException e) {
            throw new RuntimeException("failed to walk suite tree: " + root, e);
        }
        allFiles.sort(Comparator.comparing(p -> root.relativize(p).toString().replace('\\', '/')));
        for (Path path : allFiles) {
            String relative = root.relativize(path).toString().replace('\\', '/');
            if (relative.equals(HARMONYOS_DEV_SUITE_METADATA)) continue;
            digest.update(relative.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            try {
                byte[] fileBytes = Files.readAllBytes(path);
                int offset = 0;
                while (offset < fileBytes.length) {
                    int len = Math.min(1024 * 1024, fileBytes.length - offset);
                    digest.update(fileBytes, offset, len);
                    offset += len;
                }
            } catch (IOException e) {
                throw new RuntimeException("failed to read suite file: " + path, e);
            }
            digest.update((byte) 0);
        }
        return hex(digest.digest());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> readSuiteMetadata(Path target) {
        Path metadataPath = target.resolve(HARMONYOS_DEV_SUITE_METADATA);
        if (Files.isSymbolicLink(metadataPath) || !Files.isRegularFile(metadataPath)) return null;
        try {
            String text = Files.readString(metadataPath, StandardCharsets.UTF_8);
            return JSON.readValue(text, Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean metadataMatchesInstalledTree(Map<String, Object> metadata, String targetDigest) {
        return metadata != null
                && Integer.valueOf(HARMONYOS_DEV_SUITE_METADATA_SCHEMA).equals(metadata.get("schemaVersion"))
                && HARMONYOS_DEV_SUITE_NAME.equals(metadata.get("name"))
                && targetDigest.equals(metadata.get("sourceDigest"));
    }

    static void writeSuiteMetadata(Path target, String sourceDigest) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", HARMONYOS_DEV_SUITE_METADATA_SCHEMA);
        payload.put("name", HARMONYOS_DEV_SUITE_NAME);
        payload.put("version", HARMONYOS_DEV_SUITE_VERSION);
        payload.put("sourceDigest", sourceDigest);
        Path metadataPath = target.resolve(HARMONYOS_DEV_SUITE_METADATA);
        Path tmp = null;
        try {
            tmp = Files.createTempFile(target, "." + HARMONYOS_DEV_SUITE_METADATA + ".", null);
            String serialized = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n";
            Files.writeString(tmp, serialized, StandardCharsets.UTF_8);
            Files.move(tmp, metadataPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new RuntimeException("failed to write suite metadata: " + e.getMessage(), e);
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    static void replaceSuiteAtomically(Path source, Path target, String sourceDigest) {
        Path tmpDir = null;
        boolean preserveRecoveryCopy = false;
        try {
            tmpDir = Files.createTempDirectory(target.getParent(), "." + HARMONYOS_DEV_SUITE_NAME + ".upgrade.");
            Path staged = tmpDir.resolve(HARMONYOS_DEV_SUITE_NAME);
            Path backup = tmpDir.resolve(HARMONYOS_DEV_SUITE_NAME + ".previous");
            copyTree(source, staged);
            writeSuiteMetadata(staged, sourceDigest);
            Files.move(target, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception replaceError) {
                if (Files.exists(target)) {
                    preserveRecoveryCopy = true;
                    throw new RuntimeException("suite upgrade target reappeared; the previous managed copy "
                            + "was preserved at " + backup);
                }
                try {
                    Files.move(backup, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException restoreError) {
                    preserveRecoveryCopy = true;
                    throw new RuntimeException("suite upgrade failed and automatic rollback failed; the "
                            + "previous managed copy remains at " + backup);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("suite upgrade failed: " + e.getMessage(), e);
        } finally {
            if (!preserveRecoveryCopy && tmpDir != null) {
                deleteTree(tmpDir);
            }
        }
    }

    // ── command execution ─────────────────────────────────

    public static CompletableFuture<CommandResult> runCommand(List<String> command, double timeout) {
        return CompletableFuture.supplyAsync(() -> {
            List<String> cmd = new ArrayList<>(command);
            // Windows: .cmd/.bat files need cmd.exe /c wrapper
            if (isWindows() && !cmd.isEmpty()) {
                String exe = cmd.get(0).toLowerCase();
                if (exe.endsWith(".cmd") || exe.endsWith(".bat")) {
                    cmd.add(0, "cmd.exe");
                    cmd.add(1, "/c");
                }
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectInput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectOutput(ProcessBuilder.Redirect.PIPE);
            pb.redirectError(ProcessBuilder.Redirect.PIPE);
            if (!isWindows()) {
                // start_new_session equivalent is not directly available; ProcessBuilder handles it
            }
            Process proc;
            try {
                proc = pb.start();
            } catch (IOException e) {
                return new CommandResult(false, command, null, "", "", e.getMessage(), false);
            }

            // Read stdout/stderr concurrently with bounded capture
            StringBuilder stdoutBuf = new StringBuilder();
            StringBuilder stderrBuf = new StringBuilder();
            Thread stdoutThread = new Thread(() -> readStreamBounded(proc.getInputStream(), stdoutBuf));
            Thread stderrThread = new Thread(() -> readStreamBounded(proc.getErrorStream(), stderrBuf));
            stdoutThread.setDaemon(true);
            stderrThread.setDaemon(true);
            stdoutThread.start();
            stderrThread.start();

            boolean timedOut = false;
            try {
                boolean finished = proc.waitFor((long) timeout, TimeUnit.SECONDS);
                if (!finished) {
                    timedOut = true;
                    terminateProcessTree(proc);
                    proc.waitFor((long) COMMAND_TERMINATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                terminateProcessTree(proc);
                Thread.currentThread().interrupt();
            }
            try { stdoutThread.join((long) COMMAND_TERMINATION_TIMEOUT_SECONDS * 1000); } catch (InterruptedException ignored) {}
            try { stderrThread.join((long) COMMAND_TERMINATION_TIMEOUT_SECONDS * 1000); } catch (InterruptedException ignored) {}

            Integer returncode = proc.exitValue();
            String stdout = stdoutBuf.toString();
            String stderr = stderrBuf.toString();

            if (timedOut) {
                return new CommandResult(false, command, null, stdout, stderr,
                        "command timed out after " + (long) timeout + "s", true);
            }
            boolean ok = returncode != null && returncode == 0;
            String error = ok ? null : clip(stderr != null && !stderr.isEmpty() ? stderr : stdout);
            return new CommandResult(ok, command, returncode, stdout, stderr, error, false);
        });
    }

    private static void readStreamBounded(java.io.InputStream stream, StringBuilder buf) {
        if (stream == null) return;
        byte[] chunk = new byte[COMMAND_OUTPUT_READ_CHUNK_BYTES];
        int total = 0;
        int omitted = 0;
        try {
            int n;
            while ((n = stream.read(chunk)) != -1) {
                int remaining = MAX_COMMAND_OUTPUT_BYTES - total;
                if (remaining > 0) {
                    int take = Math.min(n, remaining);
                    buf.append(new String(chunk, 0, take, StandardCharsets.UTF_8));
                    total += take;
                }
                omitted += Math.max(0, n - remaining);
            }
        } catch (IOException ignored) {
        }
        if (omitted > 0) {
            buf.append("\n...[").append(omitted).append(" output bytes truncated]");
        }
    }

    private static void terminateProcessTree(Process proc) {
        if (isWindows()) {
            String taskkill = which("taskkill");
            if (taskkill != null && proc.pid() > 0) {
                try {
                    new ProcessBuilder(taskkill, "/PID", String.valueOf(proc.pid()), "/T", "/F")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start().waitFor((long) COMMAND_TERMINATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        }
        if (proc.isAlive()) {
            proc.destroyForcibly();
            try {
                proc.waitFor((long) COMMAND_TERMINATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
    }

    // ── helpers ───────────────────────────────────────────

    static int parseNodeMajor(String version) {
        if (version == null) return -1;
        Matcher m = Pattern.compile("^v?(\\d+)").matcher(version.strip());
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    static Path builtinHarmonyosDevSuiteDir() {
        // Python: Path(__file__).resolve().parents[3] / "resources" / "agent" / "workspace" / "skills" / SUITE_NAME
        // In Java, the equivalent is the project root / resources / agent / workspace / skills / suite
        String jarDir = System.getProperty("user.dir");
        Path root = Path.of(jarDir);
        return root.resolve("resources").resolve("agent").resolve("workspace")
                .resolve("skills").resolve(HARMONYOS_DEV_SUITE_NAME);
    }

    static Set<String> findSkillFiles(Path skillsDir) {
        Set<String> result = new HashSet<>();
        if (!Files.isDirectory(skillsDir)) return result;
        try (var stream = Files.walk(skillsDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals("SKILL.md"))
                    .forEach(p -> result.add(skillsDir.relativize(p).toString().replace('\\', '/')));
        } catch (IOException ignored) {
        }
        return result;
    }

    static String clip(String value) {
        return clip(value, 4000);
    }

    static String clip(String value, int maxChars) {
        if (value == null) return "";
        return value.length() <= maxChars ? value : value.substring(0, maxChars);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?>) return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) value);
        return new LinkedHashMap<>();
    }

    static boolean boolOr(Object value, boolean fallback) {
        if (value == null) return fallback;
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if (s.equalsIgnoreCase("true") || s.equals("1")) return true;
            if (s.equalsIgnoreCase("false") || s.equals("0")) return false;
        }
        if (value instanceof Number n) return n.intValue() != 0;
        return fallback;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mergeMaps(Map<String, Object> base, Map<String, Object> extra) {
        Map<String, Object> result = new LinkedHashMap<>(base);
        result.putAll(extra);
        return result;
    }

    static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) if (haystack.contains(n)) return true;
        return false;
    }

    static boolean containsAny(String haystack, List<String> needles) {
        for (String n : needles) if (haystack.contains(n)) return true;
        return false;
    }

    static boolean containsSymlink(Path root) {
        try (var stream = Files.walk(root)) {
            return stream.anyMatch(Files::isSymbolicLink);
        } catch (IOException e) {
            return false;
        }
    }

    static void copyTree(Path source, Path target) throws IOException {
        Files.walk(source).forEach(sourcePath -> {
            try {
                Path targetPath = target.resolve(source.relativize(sourcePath).toString());
                if (Files.isDirectory(sourcePath)) {
                    Files.createDirectories(targetPath);
                } else {
                    Files.createDirectories(targetPath.getParent());
                    Files.copy(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                throw new RuntimeException("failed to copy " + sourcePath, e);
            }
        });
    }

    static void deleteTree(Path path) {
        if (path == null || !Files.exists(path)) return;
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
        } catch (IOException ignored) {
        }
    }

    static String which(String name) {
        String osName = System.getProperty("os.name").toLowerCase();
        boolean windows = osName.contains("win");
        String execName = windows && !name.toLowerCase().endsWith(".exe") ? name + ".exe" : name;
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
            if (dir.isEmpty()) continue;
            Path candidate = Path.of(dir, execName);
            if (Files.isExecutable(candidate)) return candidate.toString();
            // Also check without .exe on Windows (for .cmd/.bat)
            if (windows) {
                Path cmdCandidate = Path.of(dir, name + ".cmd");
                if (Files.isExecutable(cmdCandidate)) return cmdCandidate.toString();
                Path batCandidate = Path.of(dir, name + ".bat");
                if (Files.isExecutable(batCandidate)) return batCandidate.toString();
            }
        }
        return null;
    }

    static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ── CommandResult ─────────────────────────────────────

    public static final class CommandResult {
        final boolean ok;
        final List<String> command;
        final Integer returncode;
        final String stdout;
        final String stderr;
        final String error;
        final boolean timedOut;

        CommandResult(boolean ok, List<String> command, Integer returncode,
                       String stdout, String stderr, String error, boolean timedOut) {
            this.ok = ok;
            this.command = command;
            this.returncode = returncode;
            this.stdout = stdout;
            this.stderr = stderr;
            this.error = error;
            this.timedOut = timedOut;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", ok);
            m.put("command", command);
            m.put("returncode", returncode);
            m.put("stdout", clip(stdout));
            m.put("stderr", clip(stderr));
            m.put("error", error);
            m.put("timed_out", timedOut);
            return m;
        }
    }

    // Need a java.util.Comparator import for sorting paths
    private static final java.util.Comparator<Path> PATH_COMPARATOR = (a, b) ->
            a.toString().compareTo(b.toString());
}
