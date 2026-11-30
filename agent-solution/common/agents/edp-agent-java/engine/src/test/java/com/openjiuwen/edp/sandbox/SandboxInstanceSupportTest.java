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

package com.openjiuwen.edp.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 沙箱实例派生规则单元测试。
 *
 * <p>验证多实例形态下隔离键与部署路径的强制派生：
 * 单实例（null / default）保持原值，具名实例派生 {@code {prefix}-{instanceName}}
 * 与 {@code {path}/{instanceName}}。</p>
 */
class SandboxInstanceSupportTest {
    @Test
    void isDefaultInstance_nullOrDefaultIsDefault() {
        assertTrue(SandboxInstanceSupport.isDefaultInstance(null));
        assertTrue(SandboxInstanceSupport.isDefaultInstance("default"));
        assertFalse(SandboxInstanceSupport.isDefaultInstance("inst-a"));
    }

    @Test
    void deriveCustomId_defaultInstanceKeepsPrefix() {
        assertEquals("edp", SandboxInstanceSupport.deriveCustomId("edp", null));
        assertEquals("edp", SandboxInstanceSupport.deriveCustomId("edp", "default"));
    }

    @Test
    void deriveCustomId_namedInstanceAppendsSuffix() {
        assertEquals("edp-inst-a", SandboxInstanceSupport.deriveCustomId("edp", "inst-a"));
    }

    @Test
    void deriveCustomId_sessionPlaceholderPreserved() {
        assertEquals("edp-{session_id}-inst-a",
                SandboxInstanceSupport.deriveCustomId("edp-{session_id}", "inst-a"));
    }

    @Test
    void deriveSkillDeployPath_defaultInstanceKeepsPath() {
        assertEquals("/app/skills", SandboxInstanceSupport.deriveSkillDeployPath("/app/skills", null));
        assertEquals("/app/skills", SandboxInstanceSupport.deriveSkillDeployPath("/app/skills", "default"));
    }

    @Test
    void deriveSkillDeployPath_namedInstanceAppendsSegment() {
        assertEquals("/app/skills/inst-a", SandboxInstanceSupport.deriveSkillDeployPath("/app/skills", "inst-a"));
    }
}
