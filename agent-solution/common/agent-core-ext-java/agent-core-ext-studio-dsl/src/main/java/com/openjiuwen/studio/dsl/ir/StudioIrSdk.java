/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.bridge.StudioWorkflowAgentBridge;
import com.openjiuwen.studio.dsl.ir.controller.ControllerGroupAssembler;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleContext;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleException;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrAssembleResult;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrLoader;
import com.openjiuwen.studio.dsl.ir.controller.ControllerIrSource;
import com.openjiuwen.studio.dsl.ir.controller.LoadedControllerIr;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Public SDK entry for FEAT-031 §4: load Studio IR and assemble a runnable {@link Workflow}
 * (IRConverter-style runtime assembly, not codegen).
 *
 * @since 0.1.1
 */
public final class StudioIrSdk {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * map type.
     */
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /**
     * Creates a new StudioIrSdk instance.
     */
    private StudioIrSdk() {
        throw new AssertionError("no StudioIrSdk instances");
    }

    /**
     * load workflow.
     *
     * @param irData {@code Map<String, Object>} value
     * @return Workflow result
     */
    public static Workflow loadWorkflow(Map<String, Object> irData) {
        String id = stringOr(irData.get("workflowId"), "studio-ir-workflow");
        return assembleResult(irData, IrAssembleContext.builder().workflowId(id).build()).workflow();
    }

    /**
     * load workflow.
     *
     * @param irData {@code Map<String, Object>} value
     * @param ctx IrAssembleContext value
     * @return Workflow result
     */
    public static Workflow loadWorkflow(Map<String, Object> irData, IrAssembleContext ctx) {
        return assembleResult(irData, ctx).workflow();
    }

    /**
     * load result.
     *
     * @param irData {@code Map<String, Object>} value
     * @return IrAssembleResult result
     */
    public static IrAssembleResult loadResult(Map<String, Object> irData) {
        String id = stringOr(irData.get("workflowId"), "studio-ir-workflow");
        return assembleResult(irData, IrAssembleContext.builder().workflowId(id).build());
    }

    /**
     * load result.
     *
     * @param irData {@code Map<String, Object>} value
     * @param ctx IrAssembleContext value
     * @return IrAssembleResult result
     */
    public static IrAssembleResult loadResult(Map<String, Object> irData, IrAssembleContext ctx) {
        return assembleResult(irData, ctx);
    }

    /**
     * 装配期校验（§7 控制器挂载预检）：schema + 模型映射强校验，不构建 Workflow 图。
     *
     * @param irData IR map
     * @param ctx IrAssembleContext value
     */
    public static void validateIr(Map<String, Object> irData, IrAssembleContext ctx) {
        IrWorkflowAssembler.validate(irData, ctx);
    }

    /**
     * load result json.
     *
     * @param json String value
     * @return IrAssembleResult result
     */
    public static IrAssembleResult loadResultJson(String json) {
        try {
            Map<String, Object> ir = MAPPER.readValue(json, MAP_TYPE);
            return loadResult(ir);
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot parse IR JSON", e);
        }
    }

    /**
     * assemble result.
     *
     * @param irData Map<String, Object> value
     * @param ctx IrAssembleContext value
     * @return IrAssembleResult result
     */
    private static IrAssembleResult assembleResult(Map<String, Object> irData, IrAssembleContext ctx) {
        return IrWorkflowAssembler.assembleResult(irData, ctx);
    }

    /**
     * load workflow json.
     *
     * @param json String value
     * @return Workflow result
     */
    public static Workflow loadWorkflowJson(String json) {
        try {
            Map<String, Object> ir = MAPPER.readValue(json, MAP_TYPE);
            return loadWorkflow(ir);
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot parse IR JSON", e);
        }
    }

    /**
     * load workflow file.
     *
     * @param irFile Path value
     * @return Workflow result
     */
    public static Workflow loadWorkflowFile(Path irFile) {
        try {
            return loadWorkflow(MAPPER.readValue(Files.readAllBytes(irFile), MAP_TYPE));
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot read IR file: " + irFile, e);
        }
    }

    /**
     * load from bundle.
     *
     * @param bundleDir Path value
     * @param mainIrRelativeOrKey String value
     * @return Workflow result
     */
    public static Workflow loadFromBundle(Path bundleDir, String mainIrRelativeOrKey) {
        return loadFromBundleResult(bundleDir, mainIrRelativeOrKey).workflow();
    }

    /**
     * load from bundle result.
     *
     * @param bundleDir Path value
     * @param mainIrRelativeOrKey String value
     * @return IrAssembleResult result
     */
    public static IrAssembleResult loadFromBundleResult(Path bundleDir, String mainIrRelativeOrKey) {
        return loadFromBundleResult(bundleDir, mainIrRelativeOrKey, null);
    }

    /**
     * load from bundle result.
     *
     * @param bundleDir Path value
     * @param mainIrRelativeOrKey String value
     * @param hostOverlay IrModelMapping value
     * @return IrAssembleResult result
     */
    public static IrAssembleResult loadFromBundleResult(
            Path bundleDir, String mainIrRelativeOrKey, IrModelMapping hostOverlay) {
        Path irFile = resolveBundleIr(bundleDir, mainIrRelativeOrKey);
        Map<String, String> pathMap = readPathMap(bundleDir);
        Function<String, Map<String, Object>> loader = path -> {
            String local = pathMap.get(path);
            if (local == null) {
                for (Map.Entry<String, String> e : pathMap.entrySet()) {
                    if (e.getKey().endsWith(path) || path.endsWith(e.getKey())) {
                        local = e.getValue();
                        break;
                    }
                }
            }
            if (local == null) {
                return Map.of();
            }
            Path child = resolveUnderBundle(bundleDir, local);
            try {
                return MAPPER.readValue(Files.readAllBytes(child), MAP_TYPE);
            } catch (IOException e) {
                throw new IrAssembleException("IR_SUBWORKFLOW_MISSING", "cannot read child IR " + local, e);
            }
        };
        try {
            Map<String, Object> ir = MAPPER.readValue(Files.readAllBytes(irFile), MAP_TYPE);
            String id = stringOr(ir.get("workflowId"), "studio-ir-workflow");
            IrModelMapping bundleMapping = readBundleModelMapping(bundleDir);
            IrModelMapping merged =
                    hostOverlay == null ? bundleMapping : bundleMapping.merge(hostOverlay);
            IrAssembleContext ctx = IrAssembleContext.builder()
                    .workflowId(id)
                    .childIrLoader(loader)
                    .modelMapping(merged)
                    .build();
            return IrWorkflowAssembler.assembleResult(ir, ctx);
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot read bundle IR: " + irFile, e);
        }
    }

    /**
     * to workflow agent.
     *
     * @param workflow Workflow value
     * @param agentId String value
     * @param description String value
     * @return WorkflowAgent result
     */
    public static WorkflowAgent toWorkflowAgent(Workflow workflow, String agentId, String description) {
        return StudioWorkflowAgentBridge.toWorkflowAgent(workflow, agentId, description);
    }

    // —— 控制器 IR 装配（FEAT-031 §7） ——

    /**
     * 从内存控制器 IR 装配 AgentGroupConfig（§7 §2.1）。
     *
     * @param rootIr 根控制器 IR Map
     * @param context 装配上下文（modelProvider 必填）
     * @return 配置闭包；失败抛 {@link ControllerIrAssembleException}
     */
    public static AgentGroupConfig loadAgentGroup(Map<String, Object> rootIr, ControllerIrAssembleContext context) {
        return loadAgentGroupResult(rootIr, context).groupConfig();
    }

    /**
     * 从 JSON 字符串装配 AgentGroupConfig（§7 §2.1）。
     *
     * @param json 控制器 IR JSON 字符串
     * @param context 装配上下文（modelProvider 必填）
     * @return 配置闭包；失败抛 {@link ControllerIrAssembleException}
     */
    public static AgentGroupConfig loadAgentGroupJson(String json, ControllerIrAssembleContext context) {
        return loadAgentGroupResult(
                new ControllerIrLoader().load(json, context.rootIrPath()).ir(), context).groupConfig();
    }

    /**
     * 从内存控制器 IR 装配并返回装配元数据（§7 §2.1）。
     *
     * @param rootIr 根控制器 IR Map
     * @param context 装配上下文（modelProvider 必填）
     * @return 装配结果；失败抛 {@link ControllerIrAssembleException}
     */
    public static ControllerIrAssembleResult loadAgentGroupResult(
            Map<String, Object> rootIr, ControllerIrAssembleContext context) {
        LoadedControllerIr loaded = new ControllerIrLoader().load(rootIr, context.rootIrPath());
        Map<String, Object> ir = loaded.ir();
        if (context.rootIrPath() != null) {
            ir = ControllerIrSource.injectSourceFields(context.rootIrPath(), ir);
        }
        return new ControllerGroupAssembler().assemble(ir, context);
    }

    /**
     * 从本地 bundle 的主控制器 IR 装配（§7 §2.1）。
     * 主 IR 按 agentId 在 manifest 中定位（用户导出后仅知主 Agent 的 agentId，不知 OBS key / 本地路径）；
     * 未显式提供 irSource 时自动构造 BundleControllerIrSource；
     * 自动注入模型映射用于 Workflow 挂载校验（bundle 映射 merge {@code context.modelMapping()}）。
     *
     * @param bundleDir bundle 根目录
     * @param agentId 主 Agent 的 agentId（= 组 groupId）
     * @param context 装配上下文
     * @return AgentGroupConfig result
     */
    public static AgentGroupConfig loadAgentGroupFromBundle(
            Path bundleDir, String agentId, ControllerIrAssembleContext context) {
        return loadAgentGroupFromBundleResult(bundleDir, agentId, context).groupConfig();
    }

    /**
     * 从本地 bundle 装配并返回装配元数据（§7 §2.1）。
     * 模型映射合并链：bundle 映射 → {@code context.modelMapping()} → hostOverlay（逐级按 model id
     * 覆盖；context 显式传入优先于 bundle 工件自带，host overlay 最后覆盖）；均未提供时为 bundle 映射原样。
     *
     * @param bundleDir bundle 根目录
     * @param agentId 主 Agent 的 agentId（= 组 groupId）
     * @param context 装配上下文
     * @return ControllerIrAssembleResult result
     */
    public static ControllerIrAssembleResult loadAgentGroupFromBundleResult(
            Path bundleDir, String agentId, ControllerIrAssembleContext context) {
        return loadAgentGroupFromBundleResult(bundleDir, agentId, context, null);
    }

    /**
     * 从本地 bundle 装配并返回装配元数据（§7 §2.1）。
     * 模型映射合并链：bundle 映射 → {@code context.modelMapping()} → hostOverlay（逐级按 model id
     * 覆盖；hostOverlay 为 null 时等价于三级链去掉末级）。
     *
     * @param bundleDir bundle 根目录
     * @param agentId 主 Agent 的 agentId（= 组 groupId）
     * @param context 装配上下文
     * @param hostOverlay host 侧模型映射 overlay（按 model id 最终覆盖）
     * @return ControllerIrAssembleResult result
     * @since 0.1.2
     */
    public static ControllerIrAssembleResult loadAgentGroupFromBundleResult(
            Path bundleDir, String agentId, ControllerIrAssembleContext context, IrModelMapping hostOverlay) {
        ControllerIrAssembleContext.Builder builder = ControllerIrAssembleContext.builder()
                .rootIrPath(context.rootIrPath())
                .maxDepth(context.maxDepth())
                .parallelism(context.parallelism());
        if (context.irSource() == null) {
            builder.irSource(new ControllerIrSource.BundleControllerIrSource(bundleDir));
        } else {
            builder.irSource(context.irSource());
        }
        // §2.4 单一异常表面：bundle 模型映射损坏不裸透 §4 IrAssembleException
        final IrModelMapping bundleMapping;
        try {
            bundleMapping = readBundleModelMapping(bundleDir);
        } catch (IrAssembleException e) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                    "bundle 模型映射不可读: " + bundleDir, e);
        }
        // §7 挂载校验 requireResolved 强校验：bundle 映射 → context.modelMapping() → hostOverlay
        // 逐级 merge（按 model id 覆盖；空映射 merge 无操作，缺席级自然跳过）
        IrModelMapping merged = bundleMapping;
        if (context.modelMapping() != null) {
            merged = merged.merge(context.modelMapping());
        }
        if (hostOverlay != null) {
            merged = merged.merge(hostOverlay);
        }
        builder.modelMapping(merged);
        final MainAgentRef main;
        try {
            main = resolveMainAgentRef(bundleDir, agentId);
        } catch (IrAssembleException e) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                    "主 IR 解析失败: agentId=" + agentId, e);
        }
        final Map<String, Object> mainIr;
        try {
            mainIr = MAPPER.readValue(main.path().toFile(), MAP_TYPE);
        } catch (IOException e) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                    "主 IR 不可读: " + main.path(), e);
        }
        Map<String, Object> injected = ControllerIrSource.injectSourceFields(main.key(), mainIr);
        return new ControllerGroupAssembler().assemble(injected, builder.build());
    }

    /**
     * 在 bundle manifest 的 irPathToLocal 中按 agentId 定位主 IR（§7 §2.1）。
     * 导出后用户仅知主 Agent 的 agentId，故扫描全部条目读取 IR 的 agentId 匹配；
     * 命中多个（歧义）或零个（缺失）均失败。返回 manifest key（供 ir_path 注入）与本地路径。
     *
     * @param bundleDir bundle 根目录
     * @param agentId 主 Agent 的 agentId
     * @return manifest key 与主 IR 本地路径；歧义 / 缺失 / 空白 agentId 抛 {@link IrAssembleException}
     */
    private static MainAgentRef resolveMainAgentRef(Path bundleDir, String agentId) {
        if (agentId == null || agentId.isBlank()) {
            throw new IrAssembleException("IR_INVALID", "agentId required");
        }
        Map<String, String> pathMap = readPathMap(bundleDir);
        String found = null;
        for (Map.Entry<String, String> e : pathMap.entrySet()) {
            Path local = resolveUnderBundle(bundleDir, e.getValue());
            if (!Files.isRegularFile(local)) {
                continue;
            }
            String candidate;
            try {
                candidate = MAPPER.readTree(local.toFile()).path("agentId").asText(null);
            } catch (IOException ex) {
                continue; // 解析失败的文件不可能命中 agentId
            }
            if (!agentId.equals(candidate)) {
                continue;
            }
            if (found != null) {
                throw new IrAssembleException("IR_INVALID",
                        "主 IR 歧义: agentId=" + agentId + " 命中多个文件: " + found + " / " + e.getKey());
            }
            found = e.getKey();
        }
        if (found == null) {
            throw new IrAssembleException("IR_INVALID", "主 IR 未找到: agentId=" + agentId);
        }
        return new MainAgentRef(found, resolveUnderBundle(bundleDir, pathMap.get(found)));
    }

    private record MainAgentRef(String key, Path path) {}

    /**
     * read bundle model mapping.
     *
     * @param bundleDir Path value
     * @return IrModelMapping result
     */
    private static IrModelMapping readBundleModelMapping(Path bundleDir) {
        Path manifest = bundleDir.resolve("manifest.json");
        String relative = "model-mapping.json";
        if (Files.isRegularFile(manifest)) {
            try {
                Map<String, Object> root = MAPPER.readValue(Files.readAllBytes(manifest), MAP_TYPE);
                Object mm = root.get("modelMapping");
                if (mm != null && !String.valueOf(mm).isBlank()) {
                    relative = String.valueOf(mm).trim();
                }
            } catch (IOException e) {
                throw new IrAssembleException("IR_INVALID", "cannot read manifest.json", e);
            }
        }
        Path mappingFile = resolveUnderBundle(bundleDir, relative);
        if (!Files.isRegularFile(mappingFile)) {
            // Bundle without mapping file: empty — assemble will fail if IR has modelNames
            return IrModelMapping.empty();
        }
        return IrModelMapping.fromJsonFile(mappingFile);
    }

    /**
     * resolve bundle ir.
     *
     * @param bundleDir Path value
     * @param mainIrRelativeOrKey String value
     * @return Path result
     */
    private static Path resolveBundleIr(Path bundleDir, String mainIrRelativeOrKey) {
        if (bundleDir == null || mainIrRelativeOrKey == null || mainIrRelativeOrKey.isBlank()) {
            throw new IrAssembleException("IR_INVALID", "bundleDir / main IR path required");
        }
        Path direct = resolveUnderBundle(bundleDir, mainIrRelativeOrKey);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Map<String, String> pathMap = readPathMap(bundleDir);
        String local = pathMap.get(mainIrRelativeOrKey);
        if (local != null) {
            Path mapped = resolveUnderBundle(bundleDir, local);
            if (Files.isRegularFile(mapped)) {
                return mapped;
            }
        }
        throw new IrAssembleException(
                "IR_INVALID", "IR not found in bundle: " + mainIrRelativeOrKey);
    }

    /**
     * Resolve {@code relative} under {@code bundleDir}, rejecting path escape and symlink escape.
     *
     * @param bundleDir Path value
     * @param relative String value
     * @return Path result inside the bundle root
     */
    private static Path resolveUnderBundle(Path bundleDir, String relative) {
        Path root = bundleDir.toAbsolutePath().normalize();
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root)) {
            throw new IrAssembleException("IR_INVALID", "path escapes bundle: " + relative);
        }
        if (!Files.exists(resolved)) {
            return resolved;
        }
        try {
            Path realRoot = root.toRealPath();
            Path realResolved = resolved.toRealPath();
            if (!realResolved.startsWith(realRoot)) {
                throw new IrAssembleException(
                        "IR_INVALID", "path escapes bundle (symlink): " + relative);
            }
            return realResolved;
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot resolve path: " + relative, e);
        }
    }

    /**
     * read path map.
     *
     * @param bundleDir Path value
     * @return String> result
     */
    @SuppressWarnings("unchecked")
    private static Map<String, String> readPathMap(Path bundleDir) {
        Path manifest = bundleDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) {
            return Map.of();
        }
        try {
            Map<String, Object> root = MAPPER.readValue(Files.readAllBytes(manifest), MAP_TYPE);
            Object mapping = root.get("irPathToLocal");
            if (!(mapping instanceof Map<?, ?> m)) {
                return Map.of();
            }
            Map<String, String> out = new LinkedHashMap<>();
            m.forEach((k, v) -> {
                if (k != null && v != null) {
                    out.put(String.valueOf(k), String.valueOf(v));
                }
            });
            return out;
        } catch (IOException e) {
            throw new IrAssembleException("IR_INVALID", "cannot read manifest.json", e);
        }
    }

    /**
     * string or.
     *
     * @param o Object value
     * @param fallback String value
     * @return String result
     */
    private static String stringOr(Object o, String fallback) {
        if (o == null) {
            return fallback;
        }
        String s = String.valueOf(o);
        return s.isBlank() ? fallback : s;
    }
}
