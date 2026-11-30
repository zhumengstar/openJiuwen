/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.bundle;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests for missing sub-workflow reference warnings in offline bundles.
 *
 * @since 0.1.1
 */
class MissingSubWorkflowRefCheckerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void isAvailableMatchesNormalizedKeys() {
        Set<String> keys = Set.of("workflow/ir/child/child.json");
        assertThat(MissingSubWorkflowRefChecker.isAvailable("workflow/ir/child/child.json", keys))
                .isTrue();
        assertThat(MissingSubWorkflowRefChecker.isAvailable("workflow/ir/missing/x.json", keys))
                .isFalse();
    }

    @Test
    void checkAndWarnWhenCompositeRefMissingFromBundle(@TempDir Path bundle) throws Exception {
        ObjectNode ir = mapper.createObjectNode();
        ir.put("workflowId", "parent-wf");
        ArrayNode components = ir.putArray("components");
        ObjectNode composite = components.addObject();
        composite.put("id", "sub1");
        composite.put("type", "jiuwen.workflowComposite");
        composite.putObject("configs").putObject("reference")
                .put("path", "workflow/ir/child/child.json")
                .put("id", "child-wf");

        Path irFile = bundle.resolve("ir").resolve("parent.json");
        Files.createDirectories(irFile.getParent());
        mapper.writeValue(irFile.toFile(), ir);

        Map<String, String> pathToLocal = new LinkedHashMap<>();
        pathToLocal.put("workflow/ir/parent/parent.json", "ir/parent.json");

        List<String> warnings = MissingSubWorkflowRefChecker.checkAndWarn(bundle, pathToLocal);
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("workflow_id=parent-wf");
        assertThat(warnings.get(0)).contains("reference.path=workflow/ir/child/child.json");
        assertThat(warnings.get(0)).contains("skipped");
    }

    @Test
    void noWarnWhenChildPresentInBundle(@TempDir Path bundle) throws Exception {
        ObjectNode ir = mapper.createObjectNode();
        ir.put("workflowId", "parent-wf");
        ArrayNode components = ir.putArray("components");
        ObjectNode composite = components.addObject();
        composite.put("id", "sub1");
        composite.put("type", "jiuwen.subWorkflow");
        composite.putObject("configs").putObject("reference")
                .put("path", "workflow/ir/child/child.json");

        Path irFile = bundle.resolve("ir").resolve("parent.json");
        Files.createDirectories(irFile.getParent());
        mapper.writeValue(irFile.toFile(), ir);
        Files.writeString(bundle.resolve("ir").resolve("child.json"), "{\"workflowId\":\"child\"}");

        Map<String, String> pathToLocal = new LinkedHashMap<>();
        pathToLocal.put("workflow/ir/parent/parent.json", "ir/parent.json");
        pathToLocal.put("workflow/ir/child/child.json", "ir/child.json");

        assertThat(MissingSubWorkflowRefChecker.checkAndWarn(bundle, pathToLocal)).isEmpty();
    }
}
