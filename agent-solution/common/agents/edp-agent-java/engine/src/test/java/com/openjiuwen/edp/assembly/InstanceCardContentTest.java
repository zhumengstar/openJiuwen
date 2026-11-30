/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.assembly;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * T-13: A2A 卡片技能一致性校验测试.
 *
 * <p>验证 {@link EdpaMultiInstanceAssembler#validateCardSkillConsistency} 的行为：
 * <ul>
 *     <li>声明技能与 SkillManager 实际注册一致 → 通过</li>
 *     <li>声明技能与实际注册不一致 → 抛 IllegalStateException 含 EDPA_INSTANCE_CARD_SKILLS_MISMATCH</li>
 *     <li>null/空 Map → 跳过校验</li>
 *     <li>实例未声明 skills → 跳过该实例</li>
 *     <li>DeepAgent 为 null → actualSkillNames 为空 → 不一致抛异常</li>
 *     <li>错误消息包含 declared/actual/missing/extra 详情</li>
 * </ul>
 *
 * <p>使用 Mockito RETURNS_DEEP_STUBS mock DeepAgent → Agent → SkillUtil → SkillManager 链，
 * 隔离 JAR 依赖中的 Agent/SkillUtil/SkillManager 具体类型。</p>
 */
@DisplayName("T-13: A2A 卡片技能一致性校验")
class InstanceCardContentTest {
    // ===== 1. 声明等于实际 → 通过 =====
    @Test
    @DisplayName("声明技能与 SkillManager 实际注册一致时校验通过")
    void cardSkillConsistency_declaredEqualsActual_passes() {
        InstanceAssemblyResult result = createResultWithSkills("code-agent",
                Arrays.asList("code-review", "code-fix"));

        Map<String, Set<String>> declared = new HashMap<>();
        declared.put("code-agent", new TreeSet<>(Arrays.asList("code-review", "code-fix")));

        assertDoesNotThrow(() ->
                EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), declared));
    }

    // ===== 2. 声明不等于实际 → 抛 MISMATCH =====

    @Test
    @DisplayName("声明技能与实际注册不一致时抛 IllegalStateException 含 EDPA_INSTANCE_CARD_SKILLS_MISMATCH")
    void cardSkillConsistency_declaredNotEqualsActual_throwsMismatch() {
        InstanceAssemblyResult result = createResultWithSkills("code-agent",
                Arrays.asList("code-review", "code-fix"));

        Map<String, Set<String>> declared = new HashMap<>();
        declared.put("code-agent", new TreeSet<>(Arrays.asList("code-review", "different-skill")));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), declared));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_CARD_SKILLS_MISMATCH"));
        assertTrue(ex.getMessage().contains("code-agent"));
    }

    // ===== 3. null Map → 跳过 =====

    @Test
    @DisplayName("instanceDeclaredSkills 为 null 时跳过校验（不抛异常）")
    void cardSkillConsistency_nullMap_skips() {
        InstanceAssemblyResult result = createResultWithSkills("agent-x",
                Arrays.asList("skill-a"));

        assertDoesNotThrow(() ->
                EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), null));
    }

    // ===== 4. 空 Map → 跳过 =====

    @Test
    @DisplayName("instanceDeclaredSkills 为空 Map 时跳过校验（不抛异常）")
    void cardSkillConsistency_emptyMap_skips() {
        InstanceAssemblyResult result = createResultWithSkills("agent-x",
                Arrays.asList("skill-a"));

        assertDoesNotThrow(() ->
                EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), new HashMap<>()));
    }

    // ===== 5. 实例不在声明 Map 中 → 跳过该实例 =====

    @Test
    @DisplayName("实例名不在 instanceDeclaredSkills 中时跳过该实例校验")
    void cardSkillConsistency_instanceNotInDeclared_skips() {
        InstanceAssemblyResult result = createResultWithSkills("my-instance",
                Arrays.asList("skill-a"));

        Map<String, Set<String>> declared = new HashMap<>();
        declared.put("other-instance", new TreeSet<>(Arrays.asList("skill-b")));

        assertDoesNotThrow(() ->
                EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), declared));
    }

    // ===== 6. 错误消息包含详情 =====

    @Test
    @DisplayName("不一致异常消息包含 declared/actual/missing/extra 详情")
    void cardSkillConsistency_errorMessage_containsDetails() {
        InstanceAssemblyResult result = createResultWithSkills("detail-agent",
                Arrays.asList("code-review", "code-fix"));

        Map<String, Set<String>> declared = new HashMap<>();
        declared.put("detail-agent", new TreeSet<>(Arrays.asList("code-review", "different-skill")));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), declared));

        String msg = ex.getMessage();
        assertTrue(msg.contains("declared="), "消息应包含 declared=");
        assertTrue(msg.contains("actual="), "消息应包含 actual=");
        assertTrue(msg.contains("missing="), "消息应包含 missing=");
        assertTrue(msg.contains("extra="), "消息应包含 extra=");
    }

    // ===== 7. 空声明技能集 → 跳过该实例 =====

    @Test
    @DisplayName("实例声明的技能集合为空时跳过该实例校验")
    void cardSkillConsistency_emptyDeclaredSkills_skips() {
        InstanceAssemblyResult result = createResultWithSkills("agent-y",
                Arrays.asList("skill-a"));

        Map<String, Set<String>> declared = new HashMap<>();
        declared.put("agent-y", new TreeSet<>());

        assertDoesNotThrow(() ->
                EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), declared));
    }

    // ===== 8. DeepAgent 为 null → actualSkillNames 为空 → 抛 MISMATCH =====

    @Test
    @DisplayName("DeepAgent 为 null 时 actualSkillNames 为空，与声明不一致抛 MISMATCH")
    void cardSkillConsistency_deepAgentNull_skipsActualAndThrowsMismatch() {
        InstanceAssemblyResult result = createResultWithNullDeepAgent("null-deep-agent");

        Map<String, Set<String>> declared = new HashMap<>();
        declared.put("null-deep-agent", new TreeSet<>(Arrays.asList("expected-skill")));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaMultiInstanceAssembler.validateCardSkillConsistency(
                        Arrays.asList(result), declared));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_CARD_SKILLS_MISMATCH"));
        assertTrue(ex.getMessage().contains("null-deep-agent"));
    }

    // ===== 辅助方法 =====

    /**
     * 创建带 mock DeepAgent（deep stubs）的 InstanceAssemblyResult.
     *
     * @param name       实例名
     * @param skillNames SkillManager.getNames() 返回的技能名列表（null 或空 → hasSkill=false）
     * @return mock 装配结果
     */
    private static InstanceAssemblyResult createResultWithSkills(String name, List<String> skillNames) {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class, Mockito.RETURNS_DEEP_STUBS);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        if (skillNames != null && !skillNames.isEmpty()) {
            when(mockDeepAgent.getAgent().getSkillUtil().hasSkill()).thenReturn(true);
            when(mockDeepAgent.getAgent().getSkillUtil().getSkillManager().getNames())
                    .thenReturn(skillNames);
        } else {
            when(mockDeepAgent.getAgent().getSkillUtil().hasSkill()).thenReturn(false);
        }
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);
        return new InstanceAssemblyResult(name, mock(EdpaExtHandler.class), initResult, merged);
    }

    /**
     * 创建 DeepAgent 为 null 的 InstanceAssemblyResult.
     *
     * @param name 实例名
     * @return mock 装配结果
     */
    private static InstanceAssemblyResult createResultWithNullDeepAgent(String name) {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        when(initResult.getDeepAgent()).thenReturn(null);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);
        return new InstanceAssemblyResult(name, mock(EdpaExtHandler.class), initResult, merged);
    }
}
