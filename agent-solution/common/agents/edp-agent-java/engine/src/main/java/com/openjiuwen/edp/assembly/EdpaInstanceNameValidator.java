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

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 实例名合法性校验器（设计文档 §4.1.5）.
 *
 * <p>校验规则：</p>
 * <ul>
 *     <li>非空、非 null —— 违规抛 {@code EDPA_INSTANCE_NAME_EMPTY}</li>
 *     <li>正则 {@code ^[a-zA-Z][a-zA-Z0-9_-]*$}，最长 64 字符 —— 违规抛 {@code EDPA_INSTANCE_NAME_INVALID}</li>
 *     <li>不重复（Map key 语义唯一，属防御性校验）—— 违规抛 {@code EDPA_INSTANCE_NAME_DUPLICATE}</li>
 * </ul>
 *
 * <p>与 runtime 侧 {@code HostedAgentDefinitions.isValidAgentId}（正则 {@code [A-Za-z0-9][A-Za-z0-9_-]*}）
 * 保持一致——本类更严格（要求字母开头），以更严格者为准（设计文档 §4.1.5 注意项）。</p>
 *
 * @since 2026-01-01
 */
public final class EdpaInstanceNameValidator {
    /** 实例名正则：字母开头，可含字母数字、连字符、下划线 */
    static final Pattern INSTANCE_NAME_PATTERN =
            Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]*$");

    /** 实例名最大长度 */
    static final int MAX_INSTANCE_NAME_LENGTH = 64;

    private EdpaInstanceNameValidator() {
    }

    /**
     * 校验实例名集合：空名 / 非法字符 / 超长 / 重复名 → fail-fast.
     *
     * @param names 实例名集合（来自 LinkedHashMap keySet 或含重复元素的 List）
     * @throws IllegalStateException 任一校验失败
     */
    public static void validate(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return;
        }

        Set<String> seen = new HashSet<>();

        for (String name : names) {
            // 1. empty name / null key
            if (name == null || name.isEmpty()) {
                throw new IllegalStateException(
                        "EDPA_INSTANCE_NAME_EMPTY: instance name must not be empty"
                                + " (check deep-agent.instances config)");
            }

            // 2. 正则不匹配
            if (!INSTANCE_NAME_PATTERN.matcher(name).matches()) {
                throw new IllegalStateException(
                        "EDPA_INSTANCE_NAME_INVALID: instance name '" + name
                                + "' is invalid - must start with a letter and contain"
                                + " only alphanumeric, hyphen, and underscore characters");
            }

            // 3. 超长
            if (name.length() > MAX_INSTANCE_NAME_LENGTH) {
                throw new IllegalStateException(
                        "EDPA_INSTANCE_NAME_INVALID: instance name '" + name
                                + "' exceeds max length " + MAX_INSTANCE_NAME_LENGTH);
            }

            // 4. 重复名（Map key 语义唯一，防御性校验）
            if (!seen.add(name)) {
                throw new IllegalStateException(
                        "EDPA_INSTANCE_NAME_DUPLICATE: instance name '" + name
                                + "' is declared more than once");
            }
        }
    }
}
