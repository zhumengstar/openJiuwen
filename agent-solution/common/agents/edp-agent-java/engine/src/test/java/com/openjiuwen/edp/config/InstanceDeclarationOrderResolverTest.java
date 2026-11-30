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

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Issue 274 单元测试：InstanceDeclarationOrderResolver 声明顺序解析与重排.
 *
 * <p>验证：
 * <ul>
 *     <li>resolve() 从多 PropertySource 提取实例名首次出现序、去重</li>
 *     <li>order() 声明序与绑定 keySet 一致时按序重排 LinkedHashMap</li>
 *     <li>order() 声明序与绑定 keySet 不一致时抛 EDPA_INSTANCE_CONFIG_INVALID</li>
 *     <li>order() null/空输入降级处理</li>
 * </ul>
 */
@DisplayName("Issue 274: InstanceDeclarationOrderResolver 声明顺序解析与重排")
class InstanceDeclarationOrderResolverTest {
    @Test
    @DisplayName("resolve(env) 从 PostProcessor 存储的 ORDER_PROPERTY 读取声明顺序")
    void resolve_fromPostProcessor_storedOrder() {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> orderMap = new HashMap<>();
        orderMap.put("deep-agent._internal.instances-declaration-order",
                "code-assistant,data-assistant");
        env.getPropertySources().addFirst(new MapPropertySource("edpaInstanceDeclarationOrder", orderMap));

        List<String> order = InstanceDeclarationOrderResolver.resolve(env);

        assertEquals(2, order.size());
        assertEquals("code-assistant", order.get(0));
        assertEquals("data-assistant", order.get(1));
    }

    @Test
    @DisplayName("resolve(env) 无 ORDER_PROPERTY 时回退到 PropertySource 枚举")
    void resolve_noOrderProperty_fallsBackToPropertySources() {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.data-assistant.scenario", "scenarios/data");
        props.put("deep-agent.instances.code-assistant.scenario", "scenarios/code");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        List<String> order = InstanceDeclarationOrderResolver.resolve(env);

        assertEquals(2, order.size());
        assertTrue(order.contains("code-assistant"));
        assertTrue(order.contains("data-assistant"));
    }

    @Test
    @DisplayName("resolve(env, sourceArgs) 命令行参数数组顺序优先")
    void resolve_sourceArgs_orderPreserved() {
        StandardEnvironment env = new StandardEnvironment();
        String[] sourceArgs = {
                "--deep-agent.instances.code-assistant.scenario=scenarios/code",
                "--deep-agent.instances.code-assistant.workspace=/ws/code",
                "--deep-agent.instances.data-assistant.scenario=scenarios/data",
                "--deep-agent.instances.data-assistant.workspace=/ws/data"
        };

        List<String> order = InstanceDeclarationOrderResolver.resolve(env, sourceArgs);

        assertEquals(2, order.size());
        assertEquals("code-assistant", order.get(0));
        assertEquals("data-assistant", order.get(1));
    }

    @Test
    @DisplayName("resolve(env, sourceArgs) 命令行 + YAML 顺序合并")
    void resolve_sourceArgsAndYaml_merged() {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> orderMap = new HashMap<>();
        orderMap.put("deep-agent._internal.instances-declaration-order",
                "data-assistant");
        env.getPropertySources().addFirst(new MapPropertySource("edpaInstanceDeclarationOrder", orderMap));

        String[] sourceArgs = {
                "--deep-agent.instances.code-assistant.scenario=scenarios/code"
        };

        List<String> order = InstanceDeclarationOrderResolver.resolve(env, sourceArgs);

        assertEquals(2, order.size());
        assertEquals("code-assistant", order.get(0));
        assertEquals("data-assistant", order.get(1));
    }

    @Test
    @DisplayName("resolve(env, sourceArgs) sourceArgs 为 null 时走 PropertySource 兜底")
    void resolve_nullSourceArgs_fallsBackToPropertySources() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SimpleCommandLinePropertySource(
                "--deep-agent.instances.code-assistant.scenario=scenarios/code",
                "--deep-agent.instances.data-assistant.scenario=scenarios/data"));

        List<String> order = InstanceDeclarationOrderResolver.resolve(env, null);

        assertEquals(2, order.size());
        assertTrue(order.contains("code-assistant"));
        assertTrue(order.contains("data-assistant"));
    }

    @Test
    @DisplayName("resolve() 无实例配置属性时返回空列表")
    void resolve_noInstanceProperties_returnsEmptyList() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SimpleCommandLinePropertySource(
                "--some.other.property=value"));

        List<String> order = InstanceDeclarationOrderResolver.resolve(env);

        assertTrue(order.isEmpty());
    }

    @Test
    @DisplayName("resolve() 跳过非实例配置前缀的属性名")
    void resolve_nonInstancePropertiesAreSkipped() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SimpleCommandLinePropertySource(
                "--deep-agent.instances.alpha.scenario=scenarios/alpha",
                "--deep-agent.scenarioHome=scenarios/default",
                "--deep-agent.instances.alpha.backend.api-base=http://localhost:8080",
                "--deep-agent.instances.beta.model.model=deepseek-v4"));

        List<String> order = InstanceDeclarationOrderResolver.resolve(env);

        assertEquals(2, order.size());
        assertTrue(order.contains("alpha"));
        assertTrue(order.contains("beta"));
    }

    @Test
    @DisplayName("order() 声明序与绑定 keySet 一致时按声明序重排")
    void order_matchingKeys_returnsReorderedMap() {
        // 绑定后的 Map 顺序为 data -> code（模拟 Spring Binder 反序）
        InstanceConfig cfgCode = new InstanceConfig();
        InstanceConfig cfgData = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        bound.put("data-assistant", cfgData);
        bound.put("code-assistant", cfgCode);

        // 声明序为 code -> data
        List<String> declarationOrder = List.of("code-assistant", "data-assistant");

        LinkedHashMap<String, InstanceConfig> ordered =
                InstanceDeclarationOrderResolver.order(bound, declarationOrder);

        // 重排后首项应为 code-assistant
        assertEquals(2, ordered.size());
        assertEquals("code-assistant", ordered.keySet().iterator().next());
        assertSame(cfgCode, ordered.get("code-assistant"));
        assertSame(cfgData, ordered.get("data-assistant"));
    }

    @Test
    @DisplayName("order() 声明序与绑定 keySet 一致但顺序不同时正确重排")
    void order_matchingKeysDifferentOrder_correctlyReorders() {
        InstanceConfig cfgA = new InstanceConfig();
        InstanceConfig cfgB = new InstanceConfig();
        InstanceConfig cfgC = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        bound.put("c", cfgC);
        bound.put("a", cfgA);
        bound.put("b", cfgB);

        List<String> declarationOrder = List.of("a", "b", "c");

        LinkedHashMap<String, InstanceConfig> ordered =
                InstanceDeclarationOrderResolver.order(bound, declarationOrder);

        assertEquals(List.of("a", "b", "c"), List.copyOf(ordered.keySet()));
        assertSame(cfgA, ordered.get("a"));
        assertSame(cfgB, ordered.get("b"));
        assertSame(cfgC, ordered.get("c"));
    }

    @Test
    @DisplayName("order() 声明序与绑定 keySet 不一致时抛 EDPA_INSTANCE_CONFIG_INVALID")
    void order_mismatchedKeys_throwsConfigInvalid() {
        InstanceConfig cfgA = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        bound.put("a", cfgA);

        // 声明序含 b，但绑定只有 a
        List<String> declarationOrder = List.of("a", "b");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> InstanceDeclarationOrderResolver.order(bound, declarationOrder));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_CONFIG_INVALID"));
    }

    @Test
    @DisplayName("order() 声明序缺项时抛 EDPA_INSTANCE_CONFIG_INVALID")
    void order_missingDeclaredName_throwsConfigInvalid() {
        InstanceConfig cfgA = new InstanceConfig();
        InstanceConfig cfgB = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        bound.put("a", cfgA);
        bound.put("b", cfgB);

        // 声明序只有 a，缺 b
        List<String> declarationOrder = List.of("a");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> InstanceDeclarationOrderResolver.order(bound, declarationOrder));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_CONFIG_INVALID"));
    }

    @Test
    @DisplayName("order() bound 为 null 时返回空 Map")
    void order_nullBound_returnsEmptyMap() {
        LinkedHashMap<String, InstanceConfig> result =
                InstanceDeclarationOrderResolver.order(null, List.of("a"));

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("order() bound 为空 Map 时返回空 Map")
    void order_emptyBound_returnsEmptyMap() {
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        LinkedHashMap<String, InstanceConfig> result =
                InstanceDeclarationOrderResolver.order(bound, List.of("a"));

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("order() declarationOrder 为 null 时降级返回原 Map 副本")
    void order_nullDeclarationOrder_returnsCopyOfBound() {
        InstanceConfig cfgA = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        bound.put("a", cfgA);

        LinkedHashMap<String, InstanceConfig> result =
                InstanceDeclarationOrderResolver.order(bound, null);

        assertEquals(1, result.size());
        assertSame(cfgA, result.get("a"));
    }

    @Test
    @DisplayName("order() declarationOrder 为空列表时降级返回原 Map 副本")
    void order_emptyDeclarationOrder_returnsCopyOfBound() {
        InstanceConfig cfgA = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> bound = new LinkedHashMap<>();
        bound.put("a", cfgA);

        LinkedHashMap<String, InstanceConfig> result =
                InstanceDeclarationOrderResolver.order(bound, List.of());

        assertEquals(1, result.size());
        assertSame(cfgA, result.get("a"));
    }
}
