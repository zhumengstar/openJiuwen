/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/** 输入 IR 只读验收（§7 §7.1：父级覆盖不回写；装配全链路不改输入）。 */
class ControllerIrInputImmutabilityTest {
    @Test
    void fullAssemblyDoesNotMutateRootOrChildIr() throws IOException {
        Map<String, Object> root = readFixture("controller_root_ir.json");
        Map<String, Object> child = readFixture("controller_child_ir.json");
        Map<String, Object> rootBefore = snapshot(root);
        Map<String, Object> childBefore = snapshot(child);

        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(
                        Map.of("workflow/ir/order-query_1726123456789", child)))
                .modelMapping(glmMapping())
                .build();
        // controller_root_ir 引用 start/end/main 三个 workflow；child 引用 query —— 都喂无模型 workflow
        Map<String, Object> wf = readFixture("workflow_ir_no_model.json");
        Map<String, Map<String, Object>> byPath = new java.util.HashMap<>();
        byPath.put("workflow/ir/order-query_1726123456789", child);
        byPath.put("workflow/ir/start_1726123456789", wf);
        byPath.put("workflow/ir/end_1726123456789", wf);
        byPath.put("workflow/ir/main_1726123456789", wf);
        byPath.put("workflow/ir/query_1726123456789", wf);
        ControllerIrAssembleContext full = ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(byPath))
                .modelMapping(glmMapping())
                .build();

        new ControllerIrLoader().load(root, "ir/root.json");          // 深拷贝路径
        new ControllerGroupAssembler().assemble(root, full);          // 装配路径（root 为原始 fixture Map）

        assertThat(root).isEqualTo(rootBefore);
        assertThat(child).isEqualTo(childBefore);
    }

    /**
     * 测试用 glm-4 占位模型映射（#423 起 fixture 声明的模型须在装配期可解析）。
     *
     * @return glm-4 的占位模型映射
     */
    private static IrModelMapping glmMapping() {
        return IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://test-endpoint", "test-key");
    }

    private static Map<String, Object> readFixture(String name) throws IOException {
        try (var in = ControllerIrInputImmutabilityTest.class.getClassLoader()
                .getResourceAsStream("controller_ir_fixtures/" + name)) {
            return new ObjectMapper().readValue(in, new TypeReference<>() {
            });
        }
    }

    private static Map<String, Object> snapshot(Map<String, Object> ir) {
        return new ObjectMapper().convertValue(ir, new TypeReference<>() {
        });
    }
}
