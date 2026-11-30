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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * T-03: EdpaInstanceNameValidator 实例名合法性校验测试.
 *
 * <p>验证 4 项校验规则（设计文档 §4.1.5）：</p>
 * <ul>
 *   <li>空名 → EDPA_INSTANCE_NAME_EMPTY</li>
 *   <li>非法字符/格式 → EDPA_INSTANCE_NAME_INVALID</li>
 *   <li>超长（>64 字符）→ EDPA_INSTANCE_NAME_INVALID</li>
 *   <li>重复名 → EDPA_INSTANCE_NAME_DUPLICATE</li>
 * </ul>
 */
@DisplayName("T-03 EdpaInstanceNameValidator 实例名校验")
class EdpaInstanceNameValidatorTest {
    @Test
    @DisplayName("合法实例名通过校验")
    void validate_legalNames_pass() {
        Set<String> names = new LinkedHashSet<>();
        names.add("code-assistant");
        names.add("data_assistant");
        names.add("a");
        names.add("Abc123");
        names.add("instance-1_name-2");

        assertDoesNotThrow(() -> EdpaInstanceNameValidator.validate(names));
    }

    @Test
    @DisplayName("空名抛出 EDPA_INSTANCE_NAME_EMPTY")
    void validate_emptyName_throwsEmpty() {
        Set<String> names = new LinkedHashSet<>();
        names.add("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_EMPTY"),
                "error message should contain EDPA_INSTANCE_NAME_EMPTY");
    }

    @Test
    @DisplayName("null 名抛出 EDPA_INSTANCE_NAME_EMPTY")
    void validate_nullName_throwsEmpty() {
        Set<String> names = new LinkedHashSet<>();
        names.add(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_EMPTY"));
    }

    @Test
    @DisplayName("数字开头实例名抛出 EDPA_INSTANCE_NAME_INVALID")
    void validate_digitStart_throwsInvalid() {
        Set<String> names = new LinkedHashSet<>();
        names.add("1code");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
        assertTrue(ex.getMessage().contains("1code"));
    }

    @Test
    @DisplayName("含空格实例名抛出 EDPA_INSTANCE_NAME_INVALID")
    void validate_containsSpace_throwsInvalid() {
        Set<String> names = new LinkedHashSet<>();
        names.add("code assistant");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
    }

    @Test
    @DisplayName("含点号实例名抛出 EDPA_INSTANCE_NAME_INVALID")
    void validate_containsDot_throwsInvalid() {
        Set<String> names = new LinkedHashSet<>();
        names.add("code.assistant");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
    }

    // ===== Issue 277：relaxed binding 会规范化的非法字符 =====

    @Test
    @DisplayName("Issue 277：含斜杠实例名抛出 EDPA_INSTANCE_NAME_INVALID")
    void validate_containsSlash_throwsInvalid() {
        Set<String> names = new LinkedHashSet<>();
        names.add("bad/id");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
        assertTrue(ex.getMessage().contains("bad/id"));
    }

    @Test
    @DisplayName("Issue 277：前导连字符实例名抛出 EDPA_INSTANCE_NAME_INVALID")
    void validate_leadingHyphen_throwsInvalid() {
        Set<String> names = new LinkedHashSet<>();
        names.add("-bad");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
        assertTrue(ex.getMessage().contains("-bad"));
    }

    @Test
    @DisplayName("Issue 277：含空格实例名在错误消息中保留原始名称")
    void validate_containsSpace_preservesOriginalNameInMessage() {
        Set<String> names = new LinkedHashSet<>();
        names.add("code assistant");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
        assertTrue(ex.getMessage().contains("code assistant"),
                "错误消息应保留原始名称（含空格），而非规范化后的名称");
    }

    @Test
    @DisplayName("超长实例名（65字符）抛出 EDPA_INSTANCE_NAME_INVALID")
    void validate_tooLong_throwsInvalid() {
        Set<String> names = new LinkedHashSet<>();
        // 65 字符：'a' + 64 个 'b'
        names.add("a" + "b".repeat(64));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
        assertTrue(ex.getMessage().contains("64"));
    }

    @Test
    @DisplayName("恰好 64 字符实例名通过校验")
    void validate_exactMaxLen_pass() {
        Set<String> names = new LinkedHashSet<>();
        // 64 字符：'a' + 63 个 'b'
        names.add("a" + "b".repeat(63));

        assertDoesNotThrow(() -> EdpaInstanceNameValidator.validate(names));
    }

    @Test
    @DisplayName("重复名抛出 EDPA_INSTANCE_NAME_DUPLICATE")
    void validate_duplicateName_throwsDuplicate() {
        // 使用 List 传入含重复元素的集合（validate 参数改为 Collection<String> 后可行）
        List<String> names = new ArrayList<>();
        names.add("dup");
        names.add("dup");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
        assertTrue(ex.getMessage().contains("dup"));
    }

    @Test
    @DisplayName("null 或空 Set 直接通过校验")
    void validate_nullOrEmptySet_pass() {
        assertDoesNotThrow(() -> EdpaInstanceNameValidator.validate(null));
        assertDoesNotThrow(() -> EdpaInstanceNameValidator.validate(new LinkedHashSet<>()));
    }

    @Test
    @DisplayName("多个合法实例名按声明顺序校验全部通过")
    void validate_multipleLegalNames_allPass() {
        Set<String> names = new LinkedHashSet<>();
        names.add("code-assistant");
        names.add("data-assistant");
        names.add("report-generator");

        assertDoesNotThrow(() -> EdpaInstanceNameValidator.validate(names));
    }

    @Test
    @DisplayName("合法名与非法名混合时，非法名触发 fail-fast")
    void validate_mixedNames_failsOnInvalid() {
        Set<String> names = new LinkedHashSet<>();
        names.add("code-assistant");
        names.add("1invalid");
        names.add("data-assistant");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpaInstanceNameValidator.validate(names));
        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_INVALID"));
    }
}
