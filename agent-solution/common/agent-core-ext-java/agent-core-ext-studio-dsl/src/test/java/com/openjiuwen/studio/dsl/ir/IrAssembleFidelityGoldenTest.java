/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * FEAT-031 §4 M15：运行保真对齐 — IR 声明保真 + checked-in golden（可与 Python IRConverter 拓扑快照对齐）。
 *
 * @since 0.1.1
 */
class IrAssembleFidelityGoldenTest {
    private static final Logger LOG = Logger.getLogger(IrAssembleFidelityGoldenTest.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {"test_llm_flow_ir", "test_branch_flow_ir", "test_mixed_lane_stream_ir"})
    void matchesCheckedInGoldenAndIrDeclaration(String fixtureStem) throws Exception {
        Map<String, Object> ir = loadIr(fixtureStem + ".json");
        IrAssembleResult result = assembleWithMapping(ir);
        IrAssembleTopologySnapshot actual = IrAssembleTopologySnapshot.from(result, ir);

        List<String> vsIr = IrDeclarationFidelity.diffAgainstIr(actual, ir);
        assertThat(vsIr).as("assembly vs IR declaration").isEmpty();

        String goldenJson = loadResource("/ir_golden/" + fixtureStem + ".topology.json");
        IrAssembleTopologySnapshot expected = IrAssembleTopologySnapshot.fromJson(goldenJson);
        List<String> vsGolden = actual.diff(expected);
        assertThat(vsGolden)
                .as("assembly vs golden (Python-aligned topology contract)")
                .isEmpty();
    }

    /**
     * Regenerates goldens under {@code src/test/resources/ir_golden/} when
     * {@code -Dir.golden.update=true}. Used to refresh after intentional assembler changes or after
     * exporting a Python IRConverter dump into the same schema.
     *
     * @throws Exception if IO or assemble fails
     */
    @Test
    void updateGoldensWhenFlagSet() throws Exception {
        if (!Boolean.parseBoolean(System.getProperty("ir.golden.update", "false"))) {
            return;
        }
        Path outDir =
                Path.of("src/test/resources/ir_golden").toAbsolutePath().normalize();
        Files.createDirectories(outDir);
        List<String> stems =
                List.of("test_llm_flow_ir", "test_branch_flow_ir", "test_mixed_lane_stream_ir");
        for (String stem : stems) {
            Map<String, Object> ir = loadIr(stem + ".json");
            IrAssembleTopologySnapshot snap =
                    IrAssembleTopologySnapshot.from(assembleWithMapping(ir), ir);
            Path target = outDir.resolve(stem + ".topology.json");
            Files.writeString(target, snap.toJson() + "\n", StandardCharsets.UTF_8);
            LOG.log(Level.FINE, "wrote {0}", target);
        }
    }

    private static IrAssembleResult assembleWithMapping(Map<String, Object> ir) {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://golden.test", "golden-key");
        String id = String.valueOf(ir.getOrDefault("workflowId", "wf"));
        return StudioIrSdk.loadResult(
                ir, IrAssembleContext.builder().workflowId(id).modelMapping(mapping).build());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadIr(String name) throws Exception {
        try (InputStream in = IrAssembleFidelityGoldenTest.class.getResourceAsStream("/ir_fixtures/" + name)) {
            assertThat(in).as(name).isNotNull();
            return MAPPER.readValue(in, Map.class);
        }
    }

    private static String loadResource(String path) throws Exception {
        try (InputStream in = IrAssembleFidelityGoldenTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
