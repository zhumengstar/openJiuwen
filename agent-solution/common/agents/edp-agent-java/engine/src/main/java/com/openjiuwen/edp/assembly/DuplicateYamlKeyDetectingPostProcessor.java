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

import com.openjiuwen.edp.config.YamlConfigSupport;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * YAML 重复实例名检测 EnvironmentPostProcessor（设计文档 §3.1）.
 *
 * <p>在 Spring Boot 启动早期重新解析 YAML 配置文件，
 * 使用 SnakeYAML LoaderOptions.setAllowDuplicateKeys(false)
 * 检测 deep-agent.instances 下的重复 key。</p>
 *
 * <p>0916 代码库使用 SnakeYAML 2.2，支持 LoaderOptions.setAllowDuplicateKeys(false)，
 * 重复 key 时抛出 DuplicateKeyException。</p>
 *
 * @since 2026-01-01
 */
public class DuplicateYamlKeyDetectingPostProcessor implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                        SpringApplication application) {
        // 仅当存在 deep-agent.instances 配置时检测
        if (!YamlConfigSupport.hasInstanceConfig(environment)) {
            return;
        }

        List<Resource> yamlResources = YamlConfigSupport.resolveYamlResources(environment);
        if (yamlResources.isEmpty()) {
            return;
        }

        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);

        for (Resource resource : yamlResources) {
            if (!resource.exists()) {
                continue;
            }
            try (InputStream is = resource.getInputStream()) {
                Yaml yaml = new Yaml(loaderOptions);
                yaml.load(is);
            } catch (DuplicateKeyException e) {
                throw new IllegalStateException(
                        "EDPA_INSTANCE_NAME_DUPLICATE: duplicate instance name key found"
                                + " in YAML config (check declarations under deep-agent.instances),"
                                + " SnakeYAML parse error: " + e.getMessage(), e);
            } catch (IOException | YAMLException e) {
                // 非重复 key 的解析错误不拦截，交由 Spring Boot 正常处理
            }
        }
    }
}
