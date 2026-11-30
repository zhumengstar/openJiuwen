/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.studio.dsl.fetch.error.FetchException;
import com.openjiuwen.studio.dsl.fetch.path.IrPathResolver;
import com.openjiuwen.studio.dsl.fetch.store.ObjectKeyNormalizer;
import com.openjiuwen.studio.dsl.fetch.store.ObjectStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Pulls IR objects declared on Studio export jsonl rows into a local bundle directory.
 *
 * <p>Does not recurse {@code configs.reference.path} to pull extras (FEAT §4). After download,
 * scans pulled IRs for {@code workflowComposite} refs missing from the export and WARN-skips them
 * without failing the fetch.
 *
 * @since 0.1.1
 */
public final class OfflineBundleFetcher {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ObjectStore store;

    private final boolean release;

    /**
     * Creates a new OfflineBundleFetcher instance.
     *
     * @param store ObjectStore value
     * @param release boolean value
     */
    public OfflineBundleFetcher(ObjectStore store, boolean release) {
        if (store == null) {
            throw new FetchException("FETCH_OBS_UNAVAILABLE", "object store is null");
        }
        this.store = store;
        this.release = release;
    }

    /**
     * fetch.
     *
     * @param exportJsonl Path value
     * @param bundleDir Path value
     * @return FetchResult result
     */
    public FetchResult fetch(Path exportJsonl, Path bundleDir) {
        if (exportJsonl == null || !Files.isRegularFile(exportJsonl)) {
            throw new FetchException("FETCH_EXPORT_MISSING", "export jsonl not found: " + exportJsonl);
        }
        if (bundleDir == null) {
            throw new FetchException("FETCH_BUNDLE_INVALID", "bundleDir is null");
        }
        try {
            Files.createDirectories(bundleDir);
            Path irDir = bundleDir.resolve("ir");
            Files.createDirectories(irDir);
        } catch (IOException e) {
            throw new FetchException("FETCH_BUNDLE_INVALID", "cannot create bundle dir: " + bundleDir, e);
        }

        List<FetchedRow> rows = new ArrayList<>();
        Map<String, String> pathToLocal = new LinkedHashMap<>();
        Map<String, String> sanitizedToWorkflowId = new LinkedHashMap<>();
        int lineNo = 0;
        try (BufferedReader reader = Files.newBufferedReader(exportJsonl, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                processJsonlLine(line, lineNo, new DownloadSink(bundleDir, rows, pathToLocal, sanitizedToWorkflowId));
            }
        } catch (IOException e) {
            throw new FetchException(
                    "FETCH_EXPORT_INVALID", "cannot read export jsonl: " + exportJsonl, e);
        }

        List<String> warnings =
                MissingSubWorkflowRefChecker.checkAndWarn(bundleDir, pathToLocal);
        String modelMappingRelative = ModelMappingConventionWriter.write(bundleDir, pathToLocal);
        writeManifest(bundleDir, rows, pathToLocal, warnings, modelMappingRelative);
        return new FetchResult(
                bundleDir, rows, Map.copyOf(pathToLocal), warnings, modelMappingRelative);
    }

    /**
     * process jsonl line.
     *
     * @param line String value
     * @param lineNo int value
     * @param sink DownloadSink value
     */
    private void processJsonlLine(String line, int lineNo, DownloadSink sink) {
        JsonNode row;
        try {
            row = MAPPER.readTree(line);
        } catch (IOException e) {
            throw new FetchException(
                    "FETCH_EXPORT_INVALID", "jsonl line " + lineNo + " is not JSON", e);
        }
        String resourceType = text(row.get("resource_type"))
                .or(() -> text(row.get("resourceType")))
                .orElse(null);
        if (!isIrBearingType(resourceType)) {
            return;
        }
        // FEAT-031 §4.2 / §4.5.1: workflow_id fact source is metadata.id (not top-level resource_id);
        // FEAT-031 §7: controller/agent rows carry metadata.agent_id instead of metadata.id.
        String workflowId = resolveWorkflowId(row, resourceType, lineNo);
        String irPath = resolveIrPath(row, lineNo, workflowId);
        downloadIrRow(irPath, workflowId, resourceType, sink);
    }

    /** Sink for downloaded IR rows (bundle dir + accumulators). */
    private record DownloadSink(
            Path bundleDir,
            List<FetchedRow> rows,
            Map<String, String> pathToLocal,
            Map<String, String> sanitizedToWorkflowId) {}

    /**
     * Resolve export-row resource id from the type-specific fact source (FEAT fact rule):
     * {@code workflow} rows use {@code metadata.id} (FEAT-031 §4.2 / §4.5.1);
     * {@code controller}/{@code agent} rows use {@code metadata.agent_id} (FEAT-031 §7).
     * Top-level {@code resource_id} is never used as fallback.
     *
     * @param row JsonNode value
     * @param resourceType String value
     * @param lineNo int value
     * @return String result
     */
    private static String resolveWorkflowId(JsonNode row, String resourceType, int lineNo) {
        JsonNode metadata = row.get("metadata");
        String field = isControllerOrAgentType(resourceType) ? "agent_id" : "id";
        Optional<String> id = text(metadata == null ? null : metadata.get(field));
        if (id.isEmpty()) {
            throw new FetchException(
                    "FETCH_WORKFLOW_ID_MISSING",
                    "line "
                            + lineNo
                            + " missing required metadata."
                            + field
                            + " (resource_type "
                            + resourceType
                            + ");"
                            + " top-level resource_id is not a fact source");
        }
        return id.get();
    }

    /**
     * Returns whether resource type is controller or agent.
     *
     * @param type String value
     * @return boolean result
     */
    private static boolean isControllerOrAgentType(String type) {
        if (type == null) {
            return false;
        }
        String t = type.toLowerCase(Locale.ROOT);
        return "controller".equals(t) || "agent".equals(t);
    }

    /**
     * resolve ir path.
     *
     * @param row JsonNode value
     * @param lineNo int value
     * @param workflowId String value
     * @return String result
     */
    private String resolveIrPath(JsonNode row, int lineNo, String workflowId) {
        JsonNode metadata = row.get("metadata");
        JsonNode releaseVersion = row.get("release_version");
        if (releaseVersion == null) {
            releaseVersion = row.get("releaseVersion");
        }
        Optional<String> irPathOpt = IrPathResolver.resolve(metadata, releaseVersion, this.release);
        if (irPathOpt.isEmpty() || irPathOpt.get().isBlank()) {
            String field = this.release ? "release_version.ir_path" : "metadata.ir_path";
            throw new FetchException(
                    "FETCH_IR_PATH_MISSING",
                    "line "
                            + lineNo
                            + " resource_id "
                            + workflowId
                            + " missing required "
                            + field
                            + " (release="
                            + this.release
                            + "; no fallback)");
        }
        return irPathOpt.get();
    }

    /**
     * download ir row.
     *
     * @param irPath String value
     * @param workflowId String value metadata.id / metadata.agent_id (per resource type)
     * @param resourceType String value
     * @param sink DownloadSink value
     */
    private void downloadIrRow(String irPath, String workflowId, String resourceType, DownloadSink sink) {
        String key = ObjectKeyNormalizer.toObjectKey(irPath).orElse("");
        byte[] bytes = store.getObject(key);
        String sanitized = sanitizeFileName(workflowId);
        String prior = sink.sanitizedToWorkflowId().putIfAbsent(sanitized, workflowId);
        if (prior != null && !prior.equals(workflowId)) {
            throw new FetchException(
                    "FETCH_WORKFLOW_ID_CONFLICT",
                    "sanitized workflow id collision: '"
                            + prior
                            + "' and '"
                            + workflowId
                            + "' both map to "
                            + sanitized
                            + ".json");
        }
        String fileName = sanitized + ".json";
        Path local = sink.bundleDir().resolve("ir").resolve(fileName);
        try {
            Files.write(local, bytes);
        } catch (IOException e) {
            throw new FetchException("FETCH_BUNDLE_INVALID", "cannot write " + local, e);
        }
        sink.pathToLocal().put(key, "ir/" + fileName);
        // FetchedRow.resourceId carries metadata.id / metadata.agent_id per type (API field name retained).
        sink.rows().add(new FetchedRow(workflowId, resourceType, key, "ir/" + fileName));
    }

    /**
     * write manifest.
     *
     * @param bundleDir Path value
     * @param rows List<FetchedRow> value
     * @param pathToLocal Map<String, String> value
     * @param warnings List<String> value
     * @param modelMappingRelative String value
     */
    private void writeManifest(
            Path bundleDir,
            List<FetchedRow> rows,
            Map<String, String> pathToLocal,
            List<String> warnings,
            String modelMappingRelative) {
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("release", release);
        manifest.put("rowCount", rows.size());
        ObjectNode mapping = manifest.putObject("irPathToLocal");
        pathToLocal.forEach(mapping::put);
        if (!warnings.isEmpty()) {
            var arr = manifest.putArray("warnings");
            warnings.forEach(arr::add);
        }
        manifest.put("modelMapping", modelMappingRelative);
        Path manifestPath = bundleDir.resolve("manifest.json");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifestPath.toFile(), manifest);
        } catch (IOException e) {
            throw new FetchException("FETCH_BUNDLE_INVALID", "cannot write manifest.json", e);
        }
    }

    /**
     * Returns whether ir bearing type.
     *
     * @param type String value
     * @return boolean result
     */
    private static boolean isIrBearingType(String type) {
        if (type == null) {
            return false;
        }
        String t = type.toLowerCase(Locale.ROOT);
        return "workflow".equals(t) || "controller".equals(t) || "agent".equals(t);
    }

    /**
     * text.
     *
     * @param n JsonNode value
     * @return Optional<String> result
     */
    private static Optional<String> text(JsonNode n) {
        if (n == null || n.isNull()) {
            return Optional.empty();
        }
        String v = n.asText(null);
        if (v == null || v.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(v.trim());
    }

    /**
     * sanitize file name.
     *
     * @param id String value
     * @return String result
     */
    private static String sanitizeFileName(String id) {
        return id.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /**
     * fetch result.
     *
     * @param bundleDir Path value
     * @param rows {@code List<FetchedRow>} value
     * @param irPathToLocal {@code Map<String, String>} value
     * @param warnings {@code List<String>} value
     * @param modelMappingRelative String value
     */
    public record FetchResult(
            Path bundleDir,
            List<FetchedRow> rows,
            Map<String, String> irPathToLocal,
            List<String> warnings,
            String modelMappingRelative) {}

    /**
     * fetched row.
     *
     * @param resourceId export-row id: {@code metadata.id} for workflow, {@code metadata.agent_id}
     *     for controller/agent (not top-level resource_id)
     * @param resourceType String value
     * @param objectKey selected ir_path OBS key
     * @param localRelative path under bundleDir
     */
    public record FetchedRow(String resourceId, String resourceType, String objectKey, String localRelative) {}
}
