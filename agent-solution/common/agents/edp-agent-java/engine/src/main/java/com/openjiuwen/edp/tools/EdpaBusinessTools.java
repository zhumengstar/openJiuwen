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

import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * EDPAgent 内置业务工具聚合入口。
 *
 * <p>文件作用：</p>
 * <ul>
 *     <li>集中定义 EDPAgent spike 阶段内置业务工具名称。</li>
 *     <li>聚合 5 个独立工具类，向注册器提供统一 build 入口。</li>
 *     <li>提供工具构造和 Schema 构造的包内共享方法。</li>
 * </ul>
 *
 * @since 2024-01-01
 */

public final class EdpaBusinessTools {
    /**
     * MCP 沙箱调用工具名。
     */

    public static final String TOOL_CALL_MCP = "call_mcp";

    /**
     * Versatile Agent 委托调用工具名。
     */

    public static final String TOOL_CALL_VERSATILE = "call_versatile";

    /**
     * 通用子智能体委托调用工具名（agent_name 由 Skill 配置动态传入）。
     */

    public static final String TOOL_CALL_SUBAGENT = "call_subagent";

    /**
     * 用户追问工具名。该工具需要触发 OpenJiuwen interrupt，而不是普通工具返回。
     */

    public static final String TOOL_ENHANCED_ASK_USER = "ask_user";

    /**
     * 任务取消工具名。
     */

    public static final String TOOL_CANCEL_TASK = "cancel_task";

    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaBusinessTools.class);

    private EdpaBusinessTools() {
    }

    /**
     * 构造 EDPAgent 内置业务工具列表，按 actrule.allowed_tools 配置驱动注册。
     *
     * <p>注册逻辑：</p>
     * <ol>
     *     <li>从 actrule.allowed_tools 读取允许的工具名称列表</li>
     *     <li>跳过 DeepAgent 原生工具（bash、skill_tool）</li>
     *     <li>通过 {@link EdpaToolRegistry} 按名称查找对应构建器并实例化</li>
     *     <li>场景级通过 SPI 提供工具，并在 actrule.allowed_tools 中显式启用</li>
     * </ol>
     *
     * @param edpConfig EDP 专有配置，用于动态生成 lite_todo_write 的 step_id 枠举
     * @param actrule 行为治理配置（从 actrule.yaml 加载），包含 allowed_tools 列表
     * @return 工具列表，顺序与 allowed_tools 一致
     */

    public static List<Tool> build(EdpConfig edpConfig, ActRuleConfig actrule) {
        List<Tool> tools = new ArrayList<>();

        if (actrule == null || actrule.getAllowedTools() == null || actrule.getAllowedTools().isEmpty()) {
            LOGGER.info("No allowed_tools configured in actrule, registering no business tools");
            return tools;
        }

        var providers = EdpaToolRegistry.discoverProviders();
        String assemblyId = UUID.randomUUID().toString();
        for (String toolName : new LinkedHashSet<>(actrule.getAllowedTools())) {
            // 跳过框架内部自动注册的工具（Core 框架 / DeepAgent 原生工具）
            if ("bash".equals(toolName) || "skill_tool".equals(toolName) || "todo_create".equals(toolName)
                    || "todo_modify".equals(toolName) || "todo_list".equals(toolName) || "todo_get".equals(toolName)) {
                continue;
            }

            if (toolName == null || toolName.isBlank()) {
                LOGGER.warn("Ignoring blank allowed_tools entry");
                continue;
            }
            Tool tool = EdpaToolRegistry.build(toolName, edpConfig, providers).orElse(null);
            if (tool != null) {
                tools.add(tool);
                LOGGER.debug("Registered business tool: {}", toolName);
            } else {
                LOGGER.warn("Unknown tool in allowed_tools: {}, skipping", toolName);
            }
        }
        validateScriptOwnership(tools);
        for (Tool tool : tools) {
            if (!EdpaToolRegistry.isBuiltin(tool.getCard().getName())) {
                tool.getCard().setId("edpa-tool:" + assemblyId + ":" + tool.getCard().getName());
            }
        }
        return tools;
    }

    /**
     * Validates the whole assembly before any global Runner resource is registered.
     *
     * @param tools assembled business tools
     */
    public static void validateScriptOwnership(List<Tool> tools) {
        Set<String> legacy = Set.of(TOOL_CALL_MCP, TOOL_CALL_VERSATILE, TOOL_CALL_SUBAGENT);
        for (Tool tool : tools) {
            Map<String, Object> properties = tool.getCard().getProperties();
            if (legacy.contains(tool.getCard().getName()) && properties != null
                    && (properties.containsKey("tool_scripts") || properties.containsKey("ui_notice"))) {
                throw new IllegalStateException("EDPA-DUAL-SCRIPT: " + tool.getCard().getName());
            }
        }
    }

    static Map<String, Object> objectProp(String description) {
        return Map.of("type", "object", "description", description);
    }

    static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    static Tool localTool(String name, String description, Map<String, Object> inputParams,
            Function<Map<String, Object>, Object> function) {
        ToolCard card = ToolCard.builder().id(name).name(name).description(description).inputParams(inputParams)
                .build();
        return new LocalFunction(card, function);
    }

    static Map<String, Object> arrayProp(String description) {
        return Map.of("type", "array", "description", description, "items", Map.of("type", "string"));
    }

    static Map<String, Object> stringProp(String description) {
        return Map.of("type", "string", "description", description);
    }

    /**
     * Builds the attachments array schema shared by the delegation tools.
     *
     * <p>Raw attachments should be declared by {@code attachmentRef} (1-based index into the
     * [ATTACHMENTS] manifest rendered by the ingress handler) so the base64 payload never
     * enters the model context; the delegate rail resolves the reference at interrupt time.</p>
     *
     * @return the result
     */
    static Map<String, Object> attachmentsProp() {
        return Map.of("type", "array",
                "description", "委托查询附件列表。用户消息携带附件时，把 [ATTACHMENTS] 清单中的条目填入此参数；"
                        + "raw 附件使用 attachmentRef 引用，不要手写 bytesBase64",
                "items", Map.of("type", "object",
                        "properties", Map.of(
                                "kind", stringProp("附件类型：url / raw / data"),
                                "attachmentRef", Map.of("type", "integer", "description",
                                        "raw 附件引用：[ATTACHMENTS] 清单中的 1-based 序号，框架据此解析原始文件内容"),
                                "filename", stringProp("文件名"),
                                "mediaType", stringProp("MIME 类型"),
                                "url", stringProp("url 附件地址（kind=url 时填写）"),
                                "bytesBase64", stringProp("raw 附件 base64 内容（仅无 attachmentRef 时填写）"),
                                "data", objectProp("结构化数据（kind=data 时填写）")),
                        "required", List.of("kind")));
    }
}
