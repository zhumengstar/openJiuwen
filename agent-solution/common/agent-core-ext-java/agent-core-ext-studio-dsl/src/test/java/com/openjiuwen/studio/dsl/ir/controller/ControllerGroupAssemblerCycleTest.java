/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * ControllerGroupAssembler 循环/深度/ID 唯一性检测测试（FEAT-031 §7）：同一规范化 ir_path 在祖先链上
 * 重入（真引用环）报 CONTROLLER_IR_CYCLE，超深报 CONTROLLER_IR_DEPTH_EXCEEDED；
 * agentId 已在全局登记集合（含根，覆盖进行中与已完成节点，不限于链上）报
 * CONTROLLER_AGENT_ID_INVALID——同一 ID 不允许代表多个配置对象（issue #422 新语义）。
 *
 * @since 0.1.2
 */
class ControllerGroupAssemblerCycleTest {
    // M-6：maxIteration / sysPromptTemplate 为 oracle 必填项（types.py:197-220），最小合法 IR 亦须声明
    private static Map<String, Object> agentIr(String id, Object agents) {
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", id,
                "agentVersion", "0.6.0",
                "agentName", id,
                "description", id,
                "configs", agents == null
                        ? Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "")
                        : Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                                "agents", agents));
    }

    private static ControllerIrAssembleContext contextWith(Map<String, Map<String, Object>> irByPath) {
        return ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(irByPath))
                .build();
    }

    @Test
    void mutualCycleFailsWithReferencePath() {
        // root -> a -> b -> a（循环）
        Map<String, Object> root = agentIr("root", List.of(
                Map.of("id", "a", "ir_path", "ir/a.json")));
        Map<String, Object> a = agentIr("a", List.of(
                Map.of("id", "b", "ir_path", "ir/b.json")));
        Map<String, Object> b = agentIr("b", List.of(
                Map.of("id", "a", "ir_path", "ir/a.json")));

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root,
                contextWith(Map.of("ir/a.json", a, "ir/b.json", b))))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_CYCLE);
                            assertThat(ex.getMessage()).contains("root").contains("a").contains("b");
                            // locate 汇聚点填充（§4.1）：循环点定位字段非空且引用链含根
                            assertThat(ex.agentId()).isNotNull();
                            assertThat(ex.referencePath()).contains("root");
                        });
    }

    @Test
    void selfReferenceFails() {
        // 根 IR 需自带 ir_path（agentIr 的 Map.of 不可变，用 HashMap 注入）：根 enter 时压入
        // pathStack，子引用同路径命中 → 真引用环报 CYCLE（path 检查先于全局 ID 检查）
        Map<String, Object> root = new java.util.HashMap<>(agentIr("root", List.of(
                Map.of("id", "root", "ir_path", "ir/root.json"))));
        root.put("ir_path", "ir/root.json");

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root,
                contextWith(Map.of("ir/root.json", root))))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_CYCLE));
    }

    @Test
    void depthExceededFails() {
        Map<String, Object> deep = agentIr("deep", null);
        Map<String, Object> c = agentIr("c", List.of(Map.of("id", "deep", "ir_path", "ir/deep.json")));
        Map<String, Object> b = agentIr("b", List.of(Map.of("id", "c", "ir_path", "ir/c.json")));
        Map<String, Object> root = agentIr("root", List.of(Map.of("id", "b", "ir_path", "ir/b.json")));
        Map<String, Map<String, Object>> byPath = Map.of(
                "ir/deep.json", deep, "ir/c.json", c, "ir/b.json", b);

        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(byPath))
                .maxDepth(2)
                .build();

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root, ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_DEPTH_EXCEEDED));
    }

    @Test
    void duplicateAgentIdFails() {
        // 两个父引用指向同一个子 id（不同路径）；enterAgent 全局 ID 检查提前拦截
        Map<String, Object> root = agentIr("root", List.of(
                Map.of("id", "a", "ir_path", "ir/a1.json"),
                Map.of("id", "a", "ir_path", "ir/a2.json")));
        Map<String, Object> a1 = agentIr("a", null);
        Map<String, Object> a2 = agentIr("a", null);

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root,
                contextWith(Map.of("ir/a1.json", a1, "ir/a2.json", a2))))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_AGENT_ID_INVALID));
    }

    @Test
    void rootChildIdConflictFails() {
        // issue #422 精确镜像：根 agentId 与子引用 id 相同但 ir_path 不同（非真环）
        // → 同一 ID 代表多个配置对象，报重复 ID 而非循环
        Map<String, Object> root = agentIr("shared", List.of(
                Map.of("id", "shared", "ir_path", "ir/child.json")));
        Map<String, Object> child = agentIr("shared", null);

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root,
                contextWith(Map.of("ir/child.json", child))))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_AGENT_ID_INVALID));
    }

    @Test
    void chainRepeatedIdDifferentPathFailsAsDuplicateId() {
        // 新语义（issue #422）：ID 在链上重入但 ir_path 不同 → 属重复 ID 而非循环
        // （区别于 ir_path 重入的真环 CYCLE），仍报 CONTROLLER_AGENT_ID_INVALID
        Map<String, Object> root = agentIr("root", List.of(
                Map.of("id", "a", "ir_path", "ir/a.json")));
        Map<String, Object> a = agentIr("a", List.of(
                Map.of("id", "a", "ir_path", "ir/a2.json")));
        Map<String, Object> a2 = agentIr("a", null);

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root,
                contextWith(Map.of("ir/a.json", a, "ir/a2.json", a2))))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_AGENT_ID_INVALID));
    }

    @Test
    void pathAliasReentryVariantsFailAsCycle() {
        // issue #437 / N43：同一文件经 ./ 点段、重复分隔符、反斜杠或 .. 等价写法重入祖先链
        // → 规范化后路径栈先命中，报 CONTROLLER_IR_CYCLE（不得落到 CONTROLLER_AGENT_ID_INVALID）
        for (String alias : List.of("./ir/root.json", "ir//root.json", "ir/./root.json",
                "ir\\root.json", "ir/../ir/root.json")) {
            Map<String, Object> root = new java.util.HashMap<>(agentIr("root", List.of(
                    Map.of("id", "root", "ir_path", alias))));
            root.put("ir_path", "ir/root.json");

            assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root,
                    contextWith(Map.of(alias, root))))
                    .as("alias: %s", alias)
                    .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                            ex -> assertThat(ex.code())
                                    .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_CYCLE));
        }
    }

    @Test
    void unresolvableLeadingDotDotNotTreatedAsCycle() {
        // 前导 .. 无法折叠时原样保留（不误等价于剥掉 .. 的路径）：../a.json 与普通装配无环冲突
        Map<String, Object> root = agentIr("root", List.of(
                Map.of("id", "a", "ir_path", "../a.json")));
        Map<String, Object> a = agentIr("a", null);

        var result = new ControllerGroupAssembler().assemble(root,
                contextWith(Map.of("../a.json", a)));
        assertThat(result.agentCount()).isEqualTo(2);
    }

    @Test
    void invalidMaxAgentCallsFails() {
        Map<String, Object> root = new java.util.HashMap<>(agentIr("root", null));
        root.put("max_agent_calls", 0);

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(root, contextWith(Map.of())))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_GROUP_CONFIG_INVALID));
    }

    @Test
    void explicitMaxAgentCallsWins() {
        Map<String, Object> root = new java.util.HashMap<>(agentIr("root", null));
        root.put("max_agent_calls", 7);

        var result = new ControllerGroupAssembler().assemble(root, contextWith(Map.of()));
        assertThat(result.groupConfig().getMaxAgentCalls()).isEqualTo(7);
    }
}
