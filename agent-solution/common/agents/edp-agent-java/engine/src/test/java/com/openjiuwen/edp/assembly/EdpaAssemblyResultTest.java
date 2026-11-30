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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * T-补充: EdpaAssemblyResult 单/多模式工厂方法与访问器测试.
 *
 * <p>验证装配结果单一事实源（设计文档 §4.1.6）的 multi/single 工厂方法、
 * getDefaultInitResult、isMultiInstance、getInstances 行为。</p>
 */
@DisplayName("EdpaAssemblyResult 单/多模式工厂方法")
class EdpaAssemblyResultTest {
    @Test
    @DisplayName("multi() 工厂创建多实例结果，isMultiInstance=true")
    void multi_createsMultiInstanceResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handler = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        InstanceAssemblyResult result1 = new InstanceAssemblyResult("code-assistant", handler, initResult, merged);
        InstanceAssemblyResult result2 = new InstanceAssemblyResult("data-assistant", handler, initResult, merged);

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(Arrays.asList(result1, result2));

        assertTrue(assemblyResult.isMultiInstance());
        assertNotNull(assemblyResult.getInstances());
        assertEquals(2, assemblyResult.getInstances().size());
        assertEquals("code-assistant", assemblyResult.getInstances().get(0).getInstanceName());
        assertEquals("data-assistant", assemblyResult.getInstances().get(1).getInstanceName());
    }

    @Test
    @DisplayName("multi() 默认实例 = 首个声明实例")
    void multi_defaultInitResult_isFirstInstance() {
        EdpaExtHandler.InitResult initResult1 = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler.InitResult initResult2 = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handler = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        InstanceAssemblyResult result1 = new InstanceAssemblyResult("code-assistant", handler, initResult1, merged);
        InstanceAssemblyResult result2 = new InstanceAssemblyResult("data-assistant", handler, initResult2, merged);

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(Arrays.asList(result1, result2));

        assertEquals(initResult1, assemblyResult.getDefaultInitResult());
    }

    @Test
    @DisplayName("single() 工厂创建单实例结果，isMultiInstance=false")
    void single_createsSingleInstanceResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.single(initResult);

        assertFalse(assemblyResult.isMultiInstance());
        assertNull(assemblyResult.getInstances());
        assertEquals(initResult, assemblyResult.getDefaultInitResult());
    }

    @Test
    @DisplayName("multi() null 列表抛出 EDPA_INSTANCE_ASSEMBLY_FAILED")
    void multi_nullList_throws() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> EdpaAssemblyResult.multi(null));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"));
    }

    @Test
    @DisplayName("multi() 空列表抛出 EDPA_INSTANCE_ASSEMBLY_FAILED")
    void multi_emptyList_throws() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> EdpaAssemblyResult.multi(new ArrayList<>()));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"));
    }

    @Test
    @DisplayName("single() null 参数抛出 EDPA_INSTANCE_ASSEMBLY_FAILED")
    void single_null_throws() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> EdpaAssemblyResult.single(null));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"));
    }

    @Test
    @DisplayName("multi() 返回不可变列表")
    void multi_returnsImmutableList() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handler = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        List<InstanceAssemblyResult> list = new ArrayList<>();
        list.add(new InstanceAssemblyResult("foo", handler, initResult, merged));

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(list);

        assertThrows(UnsupportedOperationException.class,
                () -> assemblyResult.getInstances().add(
                        new InstanceAssemblyResult("bar", handler, initResult, merged)));
    }
}
