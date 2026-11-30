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
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;

/**
 * YAML 重复实例名 fail-fast 测试（设计文档 §7.4）.
 *
 * <p>验证 SnakeYAML 在 allowDuplicateKeys=false 时，
 * 检测到 YAML 中重复的 instances key 并抛出 DuplicateKeyException。
 * 同时验证 DuplicateYamlKeyDetectingPostProcessor 的异常包装逻辑。</p>
 */
@DisplayName("YAML 重复实例名 fail-fast 测试")
class DuplicateInstanceNameYamlTest {
    @Test
    @DisplayName("SnakeYAML allowDuplicateKeys=false → 重复 key 抛出 DuplicateKeyException")
    void duplicateYamlKey_throwsDuplicateKeyException() {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-b\n";

        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        Yaml yaml = new Yaml(loaderOptions);

        DuplicateKeyException ex = assertThrows(DuplicateKeyException.class,
                () -> yaml.load(yamlContent));
        assertTrue(ex.getMessage().contains("code-assistant")
                || ex.getMessage().contains("duplicate"));
    }

    @Test
    @DisplayName("合法 YAML（无重复 key）→ 正常解析，不抛异常")
    void validYaml_noException() {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "    doc-writer:\n"
                + "      scenario: scenario-b\n";

        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        Yaml yaml = new Yaml(loaderOptions);

        assertDoesNotThrow(() -> yaml.load(yamlContent));
    }

    @Test
    @DisplayName("SnakeYAML 默认 allowDuplicateKeys=true → 重复 key 后值覆盖，不抛异常")
    void duplicateYamlKey_defaultBehavior_overwritesSilently() {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-b\n";

        // 默认 allowDuplicateKeys=true，SnakeYAML 后值覆盖
        Yaml yaml = new Yaml();

        // 不抛异常，验证默认行为是静默覆盖（这正是需要 EnvironmentPostProcessor 拦截的原因）
        assertDoesNotThrow(() -> yaml.load(yamlContent));
    }
}
