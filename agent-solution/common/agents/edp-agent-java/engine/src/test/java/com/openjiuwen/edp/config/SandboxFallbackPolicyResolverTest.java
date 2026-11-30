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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 沙箱降级策略解析单元测试。
 *
 * <p>验证统一策略解析规则：新键（sandbox.fallback.mode）优先、旧键
 * （deep-agent.sandbox.fallback-on-failure）兼容映射、两键均未声明时缺省 fail、
 * 非法取值启动 fail-fast 且错误信息含配置键、非法值与合法取值集合。</p>
 */
class SandboxFallbackPolicyResolverTest {
    private final SandboxFallbackProperties props = new SandboxFallbackProperties();

    private final SandboxConfig legacy = new SandboxConfig();

    @Test
    void resolve_newModeFail_returnsFail() {
        props.setMode("fail");
        assertEquals(SandboxFallbackPolicy.FAIL, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_newModeLocalExecute_returnsLocalExecute() {
        props.setMode("local-execute");
        assertEquals(SandboxFallbackPolicy.LOCAL_EXECUTE, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_newKeyWinsOverLegacySwitch() {
        props.setMode("fail");
        legacy.setFallbackOnFailure(true);
        assertEquals(SandboxFallbackPolicy.FAIL, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_legacyTrue_mapsToLocalExecute() {
        legacy.setFallbackOnFailure(true);
        assertEquals(SandboxFallbackPolicy.LOCAL_EXECUTE, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_legacyFalse_mapsToFail() {
        legacy.setFallbackOnFailure(false);
        assertEquals(SandboxFallbackPolicy.FAIL, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_bothAbsent_defaultsToFail() {
        assertEquals(SandboxFallbackPolicy.FAIL, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_legacyDefaultFalse_defaultsToFail() {
        assertFalse(legacy.isFallbackOnFailure());
        assertEquals(SandboxFallbackPolicy.FAIL, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_illegalMode_failsFastWithConfigKeyAndValidValues() {
        props.setMode("retry");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> SandboxFallbackPolicyResolver.resolve(props, legacy));
        assertTrue(ex.getMessage().contains("sandbox.fallback.mode"));
        assertTrue(ex.getMessage().contains("retry"));
        assertTrue(ex.getMessage().contains("fail"));
        assertTrue(ex.getMessage().contains("local-execute"));
    }

    @Test
    void resolve_modeMatchingIsCaseSensitive() {
        props.setMode("FAIL");
        assertThrows(IllegalStateException.class, () -> SandboxFallbackPolicyResolver.resolve(props, legacy));
    }

    @Test
    void resolve_blankModeTreatedAsNotDeclared() {
        props.setMode("");
        assertEquals(SandboxFallbackPolicy.FAIL, SandboxFallbackPolicyResolver.resolve(props, legacy));
    }
}
