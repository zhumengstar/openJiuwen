/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.studio.dsl.fetch.store.ObjectKeyNormalizer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * After download: scan pulled IRs for {@code workflowComposite}/{@code subWorkflow} references and
 * WARN when {@code configs.reference.path} is not present in the export/bundle (FEAT-031 §4).
 *
 * <p>Does not fail the fetch and does not pull from other entry points.
 *
 * @since 0.1.1
 */
public final class MissingSubWorkflowRefChecker {
    private static final Logger LOG = Logger.getLogger(MissingSubWorkflowRefChecker.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Creates a new MissingSubWorkflowRefChecker instance.
     */
    private MissingSubWorkflowRefChecker() {
        throw new AssertionError("no MissingSubWorkflowRefChecker instances");
    }

    /**
     * check and warn.
     *
     * @param bundleDir Path value
     * @param irPathToLocal {@code Map<String, String>} value
     * @return {@code List<String>} result
     */
    public static List<String> checkAndWarn(Path bundleDir, Map<String, String> irPathToLocal) {
        List<String> warnings = new ArrayList<>();
        if (bundleDir == null || irPathToLocal == null || irPathToLocal.isEmpty()) {
            return warnings;
        }
        Set<String> availableKeys = irPathToLocal.keySet();
        for (Map.Entry<String, String> e : irPathToLocal.entrySet()) {
            checkIrFile(bundleDir, e, availableKeys, warnings);
        }
        return List.copyOf(warnings);
    }

    /**
     * check ir file.
     *
     * @param bundleDir Path value
     * @param entry Map.Entry<String, String> value
     * @param availableKeys Set<String> value
     * @param warnings List<String> value
     */
    private static void checkIrFile(
            Path bundleDir,
            Map.Entry<String, String> entry,
            Set<String> availableKeys,
            List<String> warnings) {
        Path irFile = bundleDir.resolve(entry.getValue()).normalize();
        if (!Files.isRegularFile(irFile)) {
            return;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(Files.readAllBytes(irFile));
        } catch (IOException ex) {
            return;
        }
        String workflowId = text(root.get("workflowId")).orElse(entry.getKey());
        JsonNode components = root.get("components");
        if (components == null || !components.isArray()) {
            return;
        }
        for (JsonNode comp : components) {
            checkSubWorkflowComponent(comp, workflowId, availableKeys, warnings);
        }
    }

    /**
     * check sub workflow component.
     *
     * @param comp JsonNode value
     * @param workflowId String value
     * @param availableKeys Set<String> value
     * @param warnings List<String> value
     */
    private static void checkSubWorkflowComponent(
            JsonNode comp, String workflowId, Set<String> availableKeys, List<String> warnings) {
        if (!isSubWorkflowType(text(comp.get("type")).orElse(null))) {
            return;
        }
        JsonNode configs = comp.get("configs");
        JsonNode reference = configs == null ? null : configs.get("reference");
        String refPath = reference == null
                ? null
                : text(reference.get("path")).orElse(null);
        String refId = reference == null
                ? null
                : text(reference.get("id")).orElse(null);
        if (refPath == null || refPath.isBlank()) {
            String msg =
                    "WARN missing sub-workflow reference: workflow_id="
                            + workflowId
                            + " node="
                            + text(comp.get("id")).orElse(null)
                            + " configs.reference.path is empty; skipped (no pull)";
            warnings.add(msg);
            LOG.warning(msg);
            return;
        }
        if (isAvailable(refPath, availableKeys)) {
            return;
        }
        String msg =
                "WARN missing sub-workflow in export: workflow_id="
                        + workflowId
                        + " reference.path="
                        + refPath
                        + (refId == null || refId.isBlank() ? "" : " reference.id=" + refId)
                        + "; skipped (not a fetch failure, no alternate pull)";
        warnings.add(msg);
        LOG.warning(msg);
    }

    /**
     * Returns whether available.
     *
     * @param referencePath String value
     * @param availableKeys Set<String> value
     * @return boolean result
     */
    static boolean isAvailable(String referencePath, Set<String> availableKeys) {
        String want = ObjectKeyNormalizer.toObjectKey(referencePath).orElse(null);
        if (want == null || want.isBlank()) {
            return false;
        }
        if (availableKeys.contains(want)) {
            return true;
        }
        for (String key : availableKeys) {
            if (key == null) {
                continue;
            }
            if (key.equals(want)
                    || key.endsWith("/" + want)
                    || want.endsWith("/" + key)
                    || key.endsWith(want)
                    || want.endsWith(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether sub workflow type.
     *
     * @param type String value
     * @return boolean result
     */
    private static boolean isSubWorkflowType(String type) {
        if (type == null) {
            return false;
        }
        String t = type.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        return "jiuwen.subworkflow".equals(t)
                || "jiuwen.workflowcomposite".equals(t)
                || t.endsWith(".subworkflow")
                || t.endsWith(".workflowcomposite");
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
}
