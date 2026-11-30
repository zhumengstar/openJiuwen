/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 控制器 IR 组装配器（§7 §4.3 / §3.2）：后序递归装配子 Agent（先子后当前，根最后为主 Agent），
 * Controller-only 强校验（§2.4 / §3.4）：根与子 Agent 的真实 configs.mode 均须为 Controller，
 * 父引用 mode 只参与引用校验与 metadata 覆盖，不豁免子 IR 自身 mode；
 * 循环与唯一性检测（§2.4 / §3.2）：同一规范化 ir_path 在祖先链上重入 → CONTROLLER_IR_CYCLE，
 * agentId 已在全局登记集合（含根，覆盖进行中与已完成节点）→ CONTROLLER_AGENT_ID_INVALID
 * （同一 ID 不允许代表多个配置对象）；maxDepth 深度限制。
 * 只构造配置闭包；不创建 MemberAgent / HierarchicalAgentGroup / 任何运行时 session。
 *
 * @since 0.1.2
 */
public final class ControllerGroupAssembler {
    private final ControllerIrSchemaValidator validator = new ControllerIrSchemaValidator();
    private final ControllerAgentConfigMapper mapper = new ControllerAgentConfigMapper();

    // —— 递归装配状态（单次 assemble 生命周期内共享） ——

    private final List<String> referencePaths = new ArrayList<>();
    private final Map<String, AgentConfig> agentsById = new LinkedHashMap<>();

    /**
     * 全局已登记 agentId 集合（§2.4"Agent ID 缺失或重复"）：enterAgent 时登记（含根），
     * 覆盖进行中与已完成节点；同一 ID 再次进入即代表多个配置对象 → CONTROLLER_AGENT_ID_INVALID。
     * 生命周期与 agentsById 一致（每次 assemble 前清零）。
     */
    private final Set<String> seenAgentIds = new LinkedHashSet<>();

    private final List<String> agentIdStack = new ArrayList<>();
    private final List<String> pathStack = new ArrayList<>();

    /**
     * 装配控制器 IR 组；单实例可重复调用，每次调用状态独立（累积字段调用前清零，
     * 递归双栈经 finally 平衡，无需重置）。失败抛 {@link ControllerIrAssembleException}。
     *
     * @param rootIr 根控制器 IR Map（configs.mode 必须为 Controller）
     * @param context 装配上下文
     * @return 装配结果（组配置 + 主 Agent id + Agent 数 + 引用路径）
     */
    public ControllerIrAssembleResult assemble(Map<String, Object> rootIr, ControllerIrAssembleContext context) {
        referencePaths.clear();
        agentsById.clear();
        seenAgentIds.clear();
        Map<String, Object> configs = asMap(rootIr.get("configs"), "root");
        if (!"Controller".equals(configs.get("mode"))) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID,
                    "根 Agent 必须为 Controller 模式，实际: " + configs.get("mode"))
                    .locate(asStringOrNull(rootIr.get("agentId")).orElse(null), "root",
                            asStringOrNull(rootIr.get("ir_path")).orElse(null), null);
        }
        AgentConfig root = assembleAgent(rootIr, ControllerAgentOverrides.none(),
                context, "root", 0);
        AgentGroupConfig group = buildGroupConfig(rootIr, root, context);
        // §4 子流解析能力随装配结果下传：运行时图装配器（IrWorkflowGraphAssembler）携带它，
        // workflowComposite 子流节点才不会被 skip（issue #440 E17 / IR_SUBWORKFLOW_MISSING）
        return new ControllerIrAssembleResult(
                group, root.getId(), group.getAgents().size(), List.copyOf(referencePaths),
                context.irSource() == null ? null : context.irSource().childIrLoader());
    }

    /**
     * 后序装配单个 Agent（§3.2）：enterAgent（校验 + 压栈）→ 构建 metadata → 递归装配子 Agent →
     * 映射自身配置 → 回填 childAgentsMetadata → finally 弹栈。
     * Controller-only 强校验置于 try 块开头：enterAgent 已保证 configs 为 Map 且 mode 属于
     * ReAct / Controller（schema 值域），此处只需拦截非 Controller；失败路径由 finally 平衡弹栈。
     *
     * @param ir 当前节点 IR
     * @param overrides 父引用覆盖（根节点为 {@link ControllerAgentOverrides#none()}）
     * @param context 装配上下文
     * @param agentPath 诊断路径（形如 root-&gt;child）
     * @param depth 递归深度（根节点为 0）
     * @return 装配完成的 Agent 配置
     * @throws ControllerIrAssembleException 校验 / 映射任一环节失败
     */
    private AgentConfig assembleAgent(Map<String, Object> ir, ControllerAgentOverrides overrides,
                                      ControllerIrAssembleContext context, String agentPath, int depth) {
        String irPath = ir.get("ir_path") instanceof String s ? s : null;
        String agentId = asStringOrNull(ir.get("agentId")).orElse(null);
        ControllerAgentFrame frame = new ControllerAgentFrame(agentPath, irPath, agentId, depth, null);
        String normalized = enterAgent(ir, context, frame);
        try {
            // §2.4 / §3.4：根或子 Agent 真实 configs.mode 非 Controller 即失败；父引用 mode 不豁免子 IR
            // （oracle 不校验子 IR mode，Java 侧强校验为新增约束）
            Map<String, Object> configs = asMap(ir.get("configs"), agentId);
            if (!"Controller".equals(configs.get("mode"))) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_MODE_INVALID,
                        "Agent 必须为 Controller 模式（Controller-only），实际: " + configs.get("mode"))
                        .locate(agentId, agentPath, irPath, agentPath);
            }
            AgentMetadata parentMetadata = ControllerAgentConfigMapper.buildMetadata(ir, overrides);
            List<AgentMetadata> childMetadatas = assembleChildren(ir, overrides, context,
                    frame.withParentMetadata(parentMetadata));
            final AgentConfig config;
            try {
                config = mapper.map(ir, overrides, context);
            } catch (ControllerIrAssembleException e) {
                throw e.locate(agentId, agentPath, irPath, null);
            }
            config.getControllerConfig().setChildAgentsMetadata(childMetadatas);
            return config;
        } finally {
            exitAgent(normalized);
        }
    }

    /**
     * 进入节点：schema 校验 + 深度 / 循环 / ID 唯一性检查，成功后压双栈并登记引用路径与全局 ID。
     * 检查顺序（§2.4 / §3.2）：深度超限 → 同一规范化 ir_path 在祖先链上重入（真引用环，
     * CONTROLLER_IR_CYCLE）→ agentId 已在全局登记集合（同一 ID 不允许代表多个配置对象，
     * CONTROLLER_AGENT_ID_INVALID）。path 检查先于 ID 检查：路径相同的真环即使 ID 也重复仍报 CYCLE。
     *
     * @param ir 当前节点 IR
     * @param context 装配上下文（maxDepth）
     * @param frame 递归装配帧（agentPath / irPath / agentId / depth）
     * @return 规范化后的 ir_path（irPath 为 null 时返回 null）
     * @throws ControllerIrAssembleException schema / 深度 / 循环 / ID 重复任一失败
     */
    private String enterAgent(Map<String, Object> ir, ControllerIrAssembleContext context,
                              ControllerAgentFrame frame) {
        String agentPath = frame.agentPath();
        String irPath = frame.irPath();
        String agentId = frame.agentId();
        int depth = frame.depth();
        try {
            validator.validateAgentIr(ir, new ControllerIrSchemaValidator.ControllerIrPath(agentPath, irPath));
        } catch (ControllerIrAssembleException e) {
            throw e.locate(agentId, agentPath, irPath, agentPath);
        }
        if (depth > context.maxDepth()) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_DEPTH_EXCEEDED,
                    "递归深度超过上限 " + context.maxDepth() + ": "
                            + String.join(" -> ", agentIdStack) + " -> " + agentId)
                    .locate(agentId, agentPath, irPath,
                            String.join(" -> ", agentIdStack) + " -> " + agentId);
        }
        String chain = String.join(" -> ", agentIdStack) + " -> " + agentId;
        String normalized = irPath == null ? null : normalizePath(irPath);
        if (normalized != null && pathStack.contains(normalized)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_CYCLE,
                    "循环引用: " + chain + "（ir_path 重复: " + irPath + "）")
                    .locate(agentId, agentPath, irPath, chain);
        }
        if (seenAgentIds.contains(agentId)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_AGENT_ID_INVALID,
                    "Agent ID 重复: " + agentId)
                    .locate(agentId, agentPath, irPath, chain);
        }
        agentIdStack.add(agentId);
        seenAgentIds.add(agentId);
        if (normalized != null) {
            pathStack.add(normalized);
        }
        referencePaths.add(irPath == null ? agentPath : agentPath + "(" + irPath + ")");
        return normalized;
    }

    // 退出节点：弹出 agentId / 规范化 ir_path 双栈（与 enterAgent 对称）；
    // seenAgentIds 不弹出：全局唯一性覆盖进行中与已完成节点
    private void exitAgent(String normalized) {
        agentIdStack.remove(agentIdStack.size() - 1);
        if (normalized != null) {
            pathStack.remove(pathStack.size() - 1);
        }
    }

    private List<AgentMetadata> assembleChildren(Map<String, Object> ir, ControllerAgentOverrides overrides,
                                                 ControllerIrAssembleContext context,
                                                 ControllerAgentFrame frame) {
        String agentId = frame.agentId();
        String agentPath = frame.agentPath();
        String irPath = frame.irPath();
        List<AgentMetadata> childMetadatas = new ArrayList<>();
        Map<String, Object> configs = asMap(ir.get("configs"), agentId);
        Object children = configs.get("agents");
        if (children == null) {
            return childMetadatas;
        }
        if (!(children instanceof List<?> childList)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID,
                    "configs.agents 必须是数组: agentId=" + agentId)
                    .locate(agentId, agentPath, irPath, null);
        }
        for (Object o : childList) {
            AgentConfig childConfig = assembleChild(o, overrides, context, frame);
            childMetadatas.add(childConfig.getControllerConfig().getMetadata());
        }
        return childMetadatas;
    }

    /**
     * 装配单个子引用：引用校验 → 加载子 IR（并校验 agentId 与引用一致）→ 递归装配 →
     * 回填 parentAgentMetadata 并登记 agentsById。
     * ID 唯一性（含与根 Agent 的冲突）由 enterAgent 的全局登记集合统一提前拦截，此处不重复检查。
     *
     * @param rawChild configs.agents[] 子引用声明
     * @param overrides 父引用覆盖
     * @param context 装配上下文
     * @param frame 当前节点帧（parentMetadata 供子节点回填）
     * @return 装配完成的子 Agent 配置
     * @throws ControllerIrAssembleException 引用校验 / 加载 / 递归装配任一失败
     */
    private AgentConfig assembleChild(Object rawChild, ControllerAgentOverrides overrides,
                                      ControllerIrAssembleContext context, ControllerAgentFrame frame) {
        int depth = frame.depth();
        AgentMetadata parentMetadata = frame.parentMetadata();
        ValidatedChildRef ref = validateChildRef(rawChild, frame);
        String childId = ref.childId();
        String childIrPath = ref.childIrPath();
        String childPath = ref.childPath();
        Map<String, Object> childIr;
        try {
            if (context.irSource() == null) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                        "IR 含子引用但未提供 irSource: agentId=" + frame.agentId());
            }
            childIr = context.irSource().load(childIrPath);
        } catch (ControllerIrAssembleException e) {
            throw e.locate(childId, childPath, childIrPath, childIrPath);
        }
        String childAgentId = childIr.get("agentId") instanceof String s ? s : null;
        if (childAgentId == null || childAgentId.isBlank()) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                    "子 IR 缺 agentId: 引用=" + childId + " @ " + childIrPath)
                    .locate(childId, childPath, childIrPath, childIrPath);
        }
        AgentConfig childConfig = assembleAgent(childIr, childOverridesOf(ref.childRef()), context, childPath,
                depth + 1);
        childConfig.getControllerConfig().setParentAgentMetadata(parentMetadata);
        // Python _recursive_create: the child's own agentId is the member id; the parent's
        // configs.agents[].id is only a reference handle (Studio exports it as
        // sub_controller_<uuid>, while the child IR carries the real agent id). Keeping the
        // reference id here rejected every real exported bundle as "agentId 与父引用不一致".
        agentsById.put(childAgentId, childConfig);
        return childConfig;
    }

    /**
     * 子引用声明校验（#431）：asMap 与 validateChildReference 的所有失败统一补引用定位
     * （L2 §2.4 错误表面；id / ir_path 本身非法时定位字段为 null，此时报的即 id / ir_path 错误）。
     *
     * @param rawChild configs.agents[] 子引用声明
     * @param frame 当前节点帧
     * @return 校验通过的子引用（声明 Map + id / ir_path / 诊断路径）
     */
    private ValidatedChildRef validateChildRef(Object rawChild, ControllerAgentFrame frame) {
        String agentPath = frame.agentPath();
        String irPath = frame.irPath();
        Map<String, Object> childRef;
        try {
            childRef = asMap(rawChild, frame.agentId());
        } catch (ControllerIrAssembleException e) {
            // agents 数组元素非对象：无可用引用定位，仅补父链定位
            throw e.locate(null, agentPath + "-><unknown>", irPath, null);
        }
        String refId = childRef.get("id") instanceof String s ? s : null;
        String refIrPath = childRef.get("ir_path") instanceof String s ? s : null;
        String childPath = agentPath + "->" + (refId != null ? refId : "<unknown>");
        try {
            validator.validateChildReference(childRef,
                    new ControllerIrSchemaValidator.ControllerIrPath(agentPath, irPath));
        } catch (ControllerIrAssembleException e) {
            throw e.locate(refId, childPath, refIrPath, refIrPath);
        }
        if (!(childRef.get("id") instanceof String childId)
                || !(childRef.get("ir_path") instanceof String childIrPath)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID,
                    "configs.agents[].id / ir_path 必须为非空字符串: agentId=" + frame.agentId())
                    .locate(refId, childPath, refIrPath, refIrPath);
        }
        return new ValidatedChildRef(childRef, childId, childIrPath, childPath);
    }

    private static ControllerAgentOverrides childOverridesOf(Map<String, Object> childRef) {
        String description = childRef.get("description") instanceof String s ? s : null;
        String intentName = null;
        String intentDescription = null;
        if (childRef.get("intent") instanceof Map<?, ?> intent) {
            intentName = intent.get("name") instanceof String s ? s : null;
            intentDescription = intent.get("description") instanceof String s ? s : null;
        }
        // 子引用 mode 已由 validateChildReference 校验（存在时必须为 Controller）
        String mode = childRef.get("mode") instanceof String s ? s : null;
        return ControllerAgentOverrides.of(description, intentName, intentDescription, mode);
    }

    private AgentGroupConfig buildGroupConfig(Map<String, Object> rootIr, AgentConfig root,
                                              ControllerIrAssembleContext context) {
        String groupId = root.getId();
        List<AgentConfig> all = new ArrayList<>(agentsById.values());
        all.add(root);
        return AgentGroupConfig.builder()
                .groupId(groupId)
                .groupName(root.getControllerConfig().getMetadata().getName() == null
                        ? "" : root.getControllerConfig().getMetadata().getName())
                .description(root.getControllerConfig().getMetadata().getDescription() == null
                        ? "" : root.getControllerConfig().getMetadata().getDescription())
                .mainAgent(root)
                .agents(all)
                .groupSettings(GroupSettings.defaults())
                .maxAgentCalls(parseMaxAgentCalls(rootIr))
                .build();
    }

    /**
     * §5.4：缺省 10；必须为非 bool 整数且 >= 1；装配路径显式传值，不触发 builder env 回退。
     * 失败按 L2 §2.4 补根定位（agentId / agentPath=root / 根 ir_path 存在时填入）。
     *
     * @param rootIr 根控制器 IR Map
     * @return 生效的 max_agent_calls（缺省 10）
     */
    private static int parseMaxAgentCalls(Map<String, Object> rootIr) {
        Object v = rootIr.get("max_agent_calls");
        if (v == null) {
            return 10;
        }
        if (!(v instanceof Integer i) || i < 1) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_GROUP_CONFIG_INVALID,
                    "max_agent_calls 必须为非 bool 整数且 >= 1，实际: " + v)
                    .locate(asStringOrNull(rootIr.get("agentId")).orElse(null), "root",
                            asStringOrNull(rootIr.get("ir_path")).orElse(null), null);
        }
        return i;
    }

    /**
     * §3.2 规范化 ir_path（#437）：反斜杠统一为 {@code /} 后词法折叠——空段与 {@code .} 跳过，
     * {@code ..} 弹出上一段（栈空或上一段亦为 {@code ..} 时保留）；平台无关（不触文件系统、
     * 不用 java.nio）。规范化结果仅用于路径栈的循环比较；错误定位与 {@code referencePaths}
     * 仍使用原始 ir_path。
     *
     * @param irPath 引用路径
     * @return 规范化路径（{@code ./ir/root.json}、{@code ir//root.json}、{@code ir/./root.json}
     *         折叠后同为 {@code ir/root.json}）
     */
    private static String normalizePath(String irPath) {
        List<String> segments = new ArrayList<>();
        for (String segment : irPath.replace('\\', '/').split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment) && !segments.isEmpty()
                    && !"..".equals(segments.get(segments.size() - 1))) {
                segments.remove(segments.size() - 1);
                continue;
            }
            segments.add(segment);
        }
        return String.join("/", segments);
    }

    private static Optional<String> asStringOrNull(Object o) {
        return Optional.ofNullable(o instanceof String s ? s : null);
    }

    private static Map<String, Object> asMap(Object o, String agentId) {
        if (!(o instanceof Map<?, ?> map)) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_SCHEMA_INVALID,
                    "期望对象，实际: " + (o == null ? "null" : o.getClass().getSimpleName())
                            + " @ agentId=" + agentId);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    /**
     * 已校验的子引用（#431）：引用声明 Map 与校验通过的 id / ir_path / 诊断路径
     * （形如 root-&gt;child），收敛 assembleChild 与 validateChildRef 之间的传递。
     */
    private record ValidatedChildRef(Map<String, Object> childRef, String childId, String childIrPath,
            String childPath) {
    }

    /**
     * 递归装配帧（§7 §4.3）：打包贯穿递归装配的引用链游标（agentPath / irPath / agentId / depth）
     * 与当前节点 metadata，收敛 enterAgent / assembleChildren / assembleChild 的参数列表。
     * 进入节点时 metadata 尚未构建（{@code parentMetadata} 为 null），构建后经
     * {@link #withParentMetadata(AgentMetadata)} 补齐；帧本身不承载校验或状态语义。
     *
     * @param agentPath 诊断路径（形如 root-&gt;child）
     * @param irPath 引用路径（可为 null）
     * @param agentId Agent ID（可为 null）
     * @param depth 递归深度（根节点为 0）
     * @param parentMetadata 当前节点 metadata（供子节点回填 parentAgentMetadata；进入节点时为 null）
     * @since 0.1.2
     */
    private record ControllerAgentFrame(String agentPath, String irPath, String agentId, int depth,
                                        AgentMetadata parentMetadata) {
        // 构建补齐当前节点 metadata 的帧副本（metadata 须在 enterAgent 之后构建，故分两段传递）
        ControllerAgentFrame withParentMetadata(AgentMetadata metadata) {
            return new ControllerAgentFrame(agentPath, irPath, agentId, depth, metadata);
        }
    }
}
