/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * ControllerGroupAssembler 递归装配测试（FEAT-031 §7）：多级子 Agent 闭包、父级覆盖与 metadata
 * 回写、引用链诊断，以及同一装配器实例重复装配无状态残留。
 *
 * @since 0.1.2
 */
class ControllerGroupAssemblerRecursiveTest {
    // M-6：maxIteration / sysPromptTemplate 为 oracle 必填项（types.py:197-220），最小合法 IR 亦须声明
    private static Map<String, Object> rootIr() {
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "root",
                "agentVersion", "0.6.0",
                "agentName", "根",
                "description", "根描述",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                        "agents",
                        List.of(Map.of("id", "child", "name", "子",
                                "description", "父覆盖描述",
                                "ir_path", "workflow/ir/child_1726123456789"))));
    }

    private static Map<String, Object> childIr() {
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "child",
                "agentVersion", "0.6.0",
                "agentName", "子",
                "description", "子默认描述",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", ""));
    }

    private static ControllerIrAssembleContext contextWith(Map<String, Map<String, Object>> irByPath) {
        return ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(irByPath))
                .build();
    }

    private static ControllerIrAssembleResult assemble(Map<String, Object> rootIr,
                                                       Map<String, Map<String, Object>> irByPath) {
        return new ControllerGroupAssembler().assemble(rootIr, contextWith(irByPath));
    }

    @Test
    void singleLevelAssemblyProducesFullClosure() {
        ControllerIrAssembleResult result = assemble(rootIr(), Map.of("workflow/ir/child_1726123456789", childIr()));

        AgentGroupConfig group = result.groupConfig();
        assertThat(result.rootAgentId()).isEqualTo("root");
        assertThat(result.agentCount()).isEqualTo(2);
        assertThat(result.referencePaths()).contains("root", "root->child(workflow/ir/child_1726123456789)");
        assertThat(group.getGroupId()).isEqualTo("root");
        assertThat(group.getGroupName()).isEqualTo("根");
        assertThat(group.getMaxAgentCalls()).isEqualTo(10);
        assertThat(group.getMainAgent().getId()).isEqualTo("root");
        assertThat(group.getAgents()).extracting(AgentConfig::getId)
                .containsExactly("child", "root");
        // 父级覆盖生效；子 IR 未污染
        AgentConfig child = group.getAgents().get(0);
        assertThat(child.getControllerConfig().getMetadata().getDescription()).isEqualTo("父覆盖描述");
        assertThat(child.getControllerConfig().getMetadata().getIrPath())
                .isEqualTo("workflow/ir/child_1726123456789");
        // 父级 metadata 回写（oracle 语义）
        assertThat(child.getControllerConfig().getParentAgentMetadata().getId()).isEqualTo("root");
        assertThat(group.getMainAgent().getControllerConfig().getChildAgentsMetadata())
                .extracting(m -> m.getId()).containsExactly("child");
        // factory 未设置（Global Constraint #11）
        assertThat(child.getFactory()).isNull();
    }

    @Test
    void childReferenceIdMayDifferFromChildAgentId() {
        // 真实 Studio 导出：父 configs.agents[].id 是引用句柄 sub_controller_<uuid>，
        // 子 IR agentId 是子 Agent 的真实 id（Python _recursive_create 以子 IR 为准）。
        Map<String, Object> root = new java.util.HashMap<>(rootIr());
        root.put("configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                "agents", List.of(Map.of("id", "sub_controller_7e4a", "name", "子",
                        "description", "父覆盖描述",
                        "ir_path", "workflow/ir/child_1726123456789"))));
        Map<String, Object> child = new java.util.HashMap<>(childIr());
        child.put("agentId", "child-agent");

        ControllerIrAssembleResult result =
                assemble(root, Map.of("workflow/ir/child_1726123456789", child));

        assertThat(result.agentCount()).isEqualTo(2);
        assertThat(result.groupConfig().getAgents()).extracting(AgentConfig::getId)
                .containsExactly("child-agent", "root");
        assertThat(result.referencePaths())
                .contains("root->sub_controller_7e4a(workflow/ir/child_1726123456789)");
        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getChildAgentsMetadata())
                .extracting(m -> m.getId()).containsExactly("child-agent");
    }

    @Test
    void nestedAssemblyIncludesGrandchild() {
        Map<String, Object> nested = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "nested",
                "agentVersion", "0.6.0",
                "agentName", "孙",
                "description", "孙描述",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", ""));
        Map<String, Object> child = new java.util.HashMap<>(childIr());
        child.put("configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                "agents",
                List.of(Map.of("id", "nested", "ir_path", "workflow/ir/nested_1726123456789"))));

        ControllerIrAssembleResult result = assemble(rootIr(), Map.of(
                "workflow/ir/child_1726123456789", child,
                "workflow/ir/nested_1726123456789", nested));

        assertThat(result.agentCount()).isEqualTo(3);
        assertThat(result.groupConfig().getAgents()).extracting(AgentConfig::getId)
                .containsExactly("nested", "child", "root");
        assertThat(result.referencePaths()).hasSize(3);
    }

    @Test
    void rejectsNonControllerRoot() {
        Map<String, Object> ir = new java.util.HashMap<>(rootIr());
        ir.put("configs", Map.of("mode", "ReAct"));

        assertThatThrownBy(() -> assemble(ir, Map.of()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code())
                                    .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID);
                            // locate 汇聚点填充（§4.1）：agentId 来自根 IR
                            assertThat(ex.agentId()).isEqualTo("root");
                        });
    }

    @Test
    void rejectsNonControllerChildRegardlessOfRefMode() {
        // issue #421 / L2 §2.4 / §3.4：子 Agent 真实 configs.mode 非 Controller 一律失败，
        // 父引用是否声明 mode=Controller 均不豁免；oracle 不校验子 IR mode，
        // 此为 Java 侧新增强校验（L2 §3.4"Java 侧强校验为新增约束"）
        Map<String, Object> reactChild = new java.util.HashMap<>(childIr());
        reactChild.put("configs", Map.of("mode", "ReAct", "maxIteration", 20, "sysPromptTemplate", ""));
        Map<String, Map<String, Object>> reactByPath =
                Map.of("workflow/ir/child_1726123456789", reactChild);
        Map<String, Object> refWithMode = new java.util.HashMap<>(rootIr());
        refWithMode.put("configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                "agents",
                List.of(Map.of("id", "child", "ir_path", "workflow/ir/child_1726123456789",
                        "mode", "Controller"))));

        // a) 父引用声明 mode=Controller + 子 IR mode=ReAct → 失败
        assertThatThrownBy(() -> assemble(refWithMode, reactByPath))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID));

        // b) 父引用不声明 mode + 子 IR mode=ReAct（issue #421 精确场景）→ 失败并定位子 Agent
        assertThatThrownBy(() -> assemble(rootIr(), reactByPath))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> {
                            assertThat(ex.code())
                                    .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID);
                            assertThat(ex.agentId()).isEqualTo("child");
                        });

        // c) 正向：父引用声明 mode=Controller + 子 IR mode=Controller → 装配成功；
        // 子 metadata.mode 与根 childAgentsMetadata 取父引用值（oracle ir_converter.py:1266 覆盖语义）
        ControllerIrAssembleResult result = assemble(refWithMode,
                Map.of("workflow/ir/child_1726123456789", childIr()));

        AgentConfig child = result.groupConfig().getAgents().get(0);
        assertThat(child.getControllerConfig().getMetadata().getMode()).isEqualTo("Controller");
        assertThat(child.getControllerConfig().getPlanMode()).isEqualTo("Controller");
        // 根的 childAgentsMetadata 同步取父引用 mode（路由输入 child_agent_mode）
        assertThat(result.groupConfig().getMainAgent().getControllerConfig().getChildAgentsMetadata())
                .extracting(m -> m.getMode())
                .containsExactly("Controller");
    }

    @Test
    void rejectsMissingIrSource() {
        // §2.2：IR 含子引用但未提供 irSource → CONTROLLER_IR_REFERENCE_MISSING（不 NPE）
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();

        assertThatThrownBy(() -> new ControllerGroupAssembler().assemble(rootIr(), ctx))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    @Test
    void rejectsChildIrWithoutAgentId() {
        Map<String, Object> noId = new java.util.HashMap<>(childIr());
        noId.remove("agentId");

        assertThatThrownBy(() -> assemble(rootIr(), Map.of("workflow/ir/child_1726123456789", noId)))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    @Test
    void rejectsMissingChildIr() {
        assertThatThrownBy(() -> assemble(rootIr(), Map.of()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    @Test
    void childRefModeInvalidCarriesLocationFields() {
        // issue #431 / N26：子引用 mode=ReAct → CONTROLLER_IR_MODE_INVALID，
        // 定位字段齐全（L2 §2.4 错误表面：agentId / agentPath / irPath / referencePath）
        Map<String, Object> refReAct = new java.util.HashMap<>(rootIr());
        refReAct.put("configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                "agents",
                List.of(Map.of("id", "child", "ir_path", "workflow/ir/child_1726123456789",
                        "mode", "ReAct"))));

        assertThatThrownBy(() -> assemble(refReAct,
                Map.of("workflow/ir/child_1726123456789", childIr())))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class, ex -> {
                    assertThat(ex.code())
                            .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID);
                    assertThat(ex.agentId()).isEqualTo("child");
                    assertThat(ex.agentPath()).isEqualTo("root->child");
                    assertThat(ex.irPath()).isEqualTo("workflow/ir/child_1726123456789");
                    assertThat(ex.referencePath()).isEqualTo("workflow/ir/child_1726123456789");
                });
    }

    @Test
    void maxAgentCallsInvalidCarriesRootLocation() {
        // issue #431 / N32：max_agent_calls=0 → CONTROLLER_GROUP_CONFIG_INVALID，
        // 补根定位（agentId / agentPath=root / 根 ir_path 存在时填入）
        Map<String, Object> root = new java.util.HashMap<>(rootIr());
        root.put("configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", ""));
        root.put("ir_path", "ir/root_1726123456789.json");
        root.put("max_agent_calls", 0);

        assertThatThrownBy(() -> assemble(root, Map.of()))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class, ex -> {
                    assertThat(ex.code())
                            .isEqualTo(ControllerIrAssembleException.CONTROLLER_GROUP_CONFIG_INVALID);
                    assertThat(ex.agentId()).isEqualTo("root");
                    assertThat(ex.agentPath()).isEqualTo("root");
                    assertThat(ex.irPath()).isEqualTo("ir/root_1726123456789.json");
                });
    }

    @Test
    void mainAgentAppearsExactlyOnce() {
        ControllerIrAssembleResult result = assemble(rootIr(), Map.of("workflow/ir/child_1726123456789", childIr()));
        assertThat(result.groupConfig().getAgents())
                .filteredOn(a -> a.getId().equals(result.groupConfig().getMainAgent().getId()))
                .hasSize(1);
    }

    @Test
    void sameInstanceRepeatedAssemblyHasNoStateResidue() {
        ControllerGroupAssembler assembler = new ControllerGroupAssembler();
        // 第一次：root -> child
        ControllerIrAssembleResult first = assembler.assemble(rootIr(),
                contextWith(Map.of("workflow/ir/child_1726123456789", childIr())));
        assertThat(first.agentCount()).isEqualTo(2);

        // 第二次（同一实例，不同结构）：root2 -> child2
        Map<String, Object> root2 = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "root2",
                "agentVersion", "0.6.0",
                "agentName", "根二",
                "description", "根二描述",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", "",
                        "agents",
                        List.of(Map.of("id", "child2", "ir_path", "workflow/ir/child2_1726123456789"))));
        Map<String, Object> child2 = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "child2",
                "agentVersion", "0.6.0",
                "agentName", "子二",
                "description", "子二描述",
                "configs", Map.of("mode", "Controller", "maxIteration", 20, "sysPromptTemplate", ""));

        ControllerIrAssembleResult second = assembler.assemble(root2,
                contextWith(Map.of("workflow/ir/child2_1726123456789", child2)));

        assertThat(second.agentCount()).isEqualTo(2);
        assertThat(second.rootAgentId()).isEqualTo("root2");
        // 诊断 agentPath 以结构标记 "root" 开头（与根 agentId 无关）；引用链只含第二次的 child2
        assertThat(second.referencePaths())
                .containsExactly("root", "root->child2(workflow/ir/child2_1726123456789)");
        assertThat(second.groupConfig().getAgents()).extracting(AgentConfig::getId)
                .containsExactly("child2", "root2");
        // 无残留：第一次的 child 引用链不得出现在第二次结果中
        assertThat(second.referencePaths())
                .doesNotContain("root->child(workflow/ir/child_1726123456789)");
    }
}
