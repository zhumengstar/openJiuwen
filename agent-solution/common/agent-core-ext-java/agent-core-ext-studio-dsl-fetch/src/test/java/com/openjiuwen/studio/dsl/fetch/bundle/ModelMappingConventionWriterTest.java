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
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Tests for model-mapping.json convention writer.
 *
 * @since 0.1.1
 */
class ModelMappingConventionWriterTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void collectModelNamesFromConfigsModel() {
        ObjectNode ir = mapper.createObjectNode();
        ArrayNode components = ir.putArray("components");
        ObjectNode llm = components.addObject();
        llm.put("id", "n1");
        llm.put("type", "jiuwen.llm");
        llm.putObject("configs").putObject("model").put("modelName", "gpt-test");

        Set<String> names = new LinkedHashSet<>();
        ModelMappingConventionWriter.collectModelNames(ir, names);
        assertThat(names).containsExactly("gpt-test");
    }

    @Test
    void writeEmitsPlaceholdersForDiscoveredModels(@TempDir Path bundle) throws Exception {
        ObjectNode ir = mapper.createObjectNode();
        ir.put("workflowId", "wf");
        ArrayNode components = ir.putArray("components");
        ObjectNode llm = components.addObject();
        llm.put("id", "n1");
        llm.put("type", "jiuwen.llm");
        llm.putObject("configs").putObject("model").put("modelName", "studio-model-a");

        Path irFile = bundle.resolve("ir").resolve("wf.json");
        Files.createDirectories(irFile.getParent());
        mapper.writeValue(irFile.toFile(), ir);

        Map<String, String> pathToLocal = new LinkedHashMap<>();
        pathToLocal.put("workflow/ir/wf/wf.json", "ir/wf.json");

        String relative = ModelMappingConventionWriter.write(bundle, pathToLocal);
        assertThat(relative).isEqualTo("model-mapping.json");

        Path mapping = bundle.resolve(relative);
        assertThat(mapping).exists();
        var tree = mapper.readTree(mapping.toFile());
        assertThat(tree).isInstanceOf(ObjectNode.class);
        if (!(tree instanceof ObjectNode root)) {
            throw new AssertionError("expected ObjectNode");
        }
        assertThat(root.get("schemaVersion").asText()).isEqualTo("1");
        assertThat(root.get("models").get("studio-model-a").get("endpoint").asText()).isEmpty();
        assertThat(root.get("models").get("studio-model-a").get("apiKey").asText()).isEmpty();
    }
}
