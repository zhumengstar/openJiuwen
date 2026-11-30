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

package com.openjiuwen.edp.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.tools.spi.EdpaToolProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Function;

/**
 * EDPAgent 内置工具注册表。
 *
 * <p>文件作用：</p>
 * <ul>
 *     <li>建立工具名称（YAML 中 allowed_tools 列表）到 Java 构建函数的映射。</li>
 *     <li>使 {@link EdpaBusinessTools#build} 可以按配置驱动注册，而非硬编码。</li>
 *     <li>场景级自定义工具通过 EdpaToolProvider SPI 扩展。</li>
 * </ul>
 *
 * <p>注意：</p>
 * <ul>
 *     <li>bash、skill_tool 是 DeepAgent 原生工具，不在此注册表中。</li>
 *     <li>todo_create / todo_modify / todo_list / todo_get 由 Core 框架 TaskPlanningRail 自动注册。</li>
 * </ul>
 *
 * @since 2024-01-01
 */

public final class EdpaToolRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaToolRegistry.class);

    // call_versatile 保留：携带 query_intent 等业务参数，由 VersatileDelegateRail 拦截后
    // 转换为 a2a_delegate 中断（agentName=versatile-agent），交由框架 A2AEnabledServeOrchestrator 接管。
    private static final Map<String, Function<EdpConfig, Tool>> BUILTIN_TOOLS = Map.of(
            EdpaBusinessTools.TOOL_CALL_MCP, cfg -> CallMcpTool.build(),
            EdpaBusinessTools.TOOL_CALL_VERSATILE, cfg -> CallVersatileTool.build(),
            EdpaBusinessTools.TOOL_CALL_SUBAGENT, cfg -> CallSubagentTool.build(),
            EdpaBusinessTools.TOOL_ENHANCED_ASK_USER, cfg -> EnhancedAskUserTool.build(),
            EdpaBusinessTools.TOOL_CANCEL_TASK, cfg -> CancelTaskTool.build());

    private EdpaToolRegistry() {
    }

    /**
     * Discovers an immutable provider snapshot using the host classloader.
     *
     * @return discovered providers keyed by tool name
     */
    public static Map<String, EdpaToolProvider> discoverProviders() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return discoverProviders(loader == null ? EdpaToolProvider.class.getClassLoader() : loader);
    }

    /**
     * Discovers providers while isolating failures of individual extensions.
     *
     * @param loader host class loader
     * @return immutable provider snapshot
     * @throws IllegalStateException when two external providers declare the same name
     */
    static Map<String, EdpaToolProvider> discoverProviders(ClassLoader loader) {
        Map<String, EdpaToolProvider> providers = new LinkedHashMap<>();
        Iterator<EdpaToolProvider> iterator = ServiceLoader.load(EdpaToolProvider.class, loader).iterator();
        while (true) {
            EdpaToolProvider provider;
            try {
                if (!iterator.hasNext()) {
                    break;
                }
            } catch (RuntimeException | ServiceConfigurationError error) {
                LOGGER.warn("EDPA-INVALID-TOOL-PROVIDER: cannot advance service descriptor");
                break;
            }
            try {
                provider = iterator.next();
            } catch (RuntimeException | ServiceConfigurationError error) {
                LOGGER.warn("EDPA-INVALID-TOOL-PROVIDER: provider construction failed");
                continue;
            }
            String name;
            try {
                name = provider.toolName();
            } catch (RuntimeException error) {
                // FEAT-039 isolates arbitrary external provider failures, not only known exception types.
                LOGGER.warn("EDPA-INVALID-TOOL-PROVIDER: toolName failed");
                continue;
            }
            if (name == null || name.isBlank() || !name.equals(name.trim())) {
                LOGGER.warn("EDPA-INVALID-TOOL-PROVIDER: invalid tool name");
            } else if (isBuiltin(name)) {
                LOGGER.warn("EDPA-TOOL-PROVIDER-SHADOWED: built-in wins for {}", name);
            } else {
                EdpaToolProvider previous = providers.putIfAbsent(name, provider);
                if (previous != null) {
                    throw new IllegalStateException("EDPA-DUPLICATE-TOOL-PROVIDER: " + name);
                }
            }
        }
        return Map.copyOf(providers);
    }

    /**
     * Builds a tool while isolating external construction and card inspection failures.
     *
     * @param name allowed tool name
     * @param config agent configuration
     * @param providers discovered provider snapshot
     * @return valid tool, or empty when the provider is absent or invalid
     */
    static Optional<Tool> build(String name, EdpConfig config, Map<String, EdpaToolProvider> providers) {
        if (isBuiltin(name)) {
            return build(name, config);
        }
        EdpaToolProvider provider = providers.get(name);
        if (provider == null) {
            return Optional.empty();
        }
        try {
            Tool tool = provider.build(config);
            if (tool != null && tool.getCard() != null && name.equals(tool.getCard().getName())) {
                return Optional.of(tool);
            }
            LOGGER.warn("EDPA-INVALID-TOOL-PROVIDER: missing or mismatched card for {}", name);
        } catch (RuntimeException | ServiceConfigurationError error) {
            LOGGER.warn("EDPA-INVALID-TOOL-PROVIDER: build failed for {}", name);
        }
        return Optional.empty();
    }

    /**
     * 根据工具名称构建工具实例。
     *
     * @param name 工具名称（如 "call_mcp"）
     * @param edpConfig EDP 专有配置
     * @return 工具实例，未知名称返回 Optional.empty()
     */

    public static Optional<Tool> build(String name, EdpConfig edpConfig) {
        Function<EdpConfig, Tool> builder = BUILTIN_TOOLS.get(name);
        return builder != null ? Optional.of(builder.apply(edpConfig)) : Optional.empty();
    }

    /**
     * 判断是否为已知内置工具。
     *
     * @param name 工具名称
     * @return true 如果此名称在注册表中
     */

    public static boolean isBuiltin(String name) {
        return BUILTIN_TOOLS.containsKey(name);
    }
}
