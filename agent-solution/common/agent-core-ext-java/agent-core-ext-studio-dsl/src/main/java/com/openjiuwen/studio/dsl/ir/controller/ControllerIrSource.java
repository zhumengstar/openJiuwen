/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.studio.dsl.ir.IrAssembleException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 控制器 IR 引用解析源（§7 §4.4）。实现须把 ir_path / is_published 注入加载的 IR Map
 * （oracle async_ir_load 语义：两字段来自加载上下文而非 IR 文件内容）。
 *
 * @since 0.1.2
 */
public interface ControllerIrSource {
    /**
     * 按引用路径加载 IR Map；缺失 / 路径逃逸抛
     * {@link ControllerIrAssembleException#CONTROLLER_IR_REFERENCE_MISSING}。
     *
     * @param irPath 引用路径（IR 上下文中的 ir_path）
     * @return 注入 ir_path / is_published 后的 IR Map
     */
    Map<String, Object> load(String irPath);

    /**
     * 子工作流 IR 解析（§4 {@code IrAssembleContext.childIrLoader} 语义）：
     * 入参为子流节点的 {@code configs.reference.path}；返回 null / 空 Map 时装配期 WARN + skip
     * （不失败父装配，{@code SkippedSubWorkflowComponent} 契约）。默认恒空实现（源不支持子流解析，
     * 装配期与「返回空 Map」同路径 WARN + skip）。
     *
     * @return 子流 IR 加载函数；不支持时返回恒空实现的加载器
     */
    default Function<String, Map<String, Object>> childIrLoader() {
        return irPath -> Map.of();
    }

    /**
     * 注入 {@code ir_path} / {@code is_published} 的浅拷贝；不修改入参 Map（Global Constraint #4）。
     *
     * @param irPath 引用路径，作为 {@code ir_path} 写入拷贝
     * @param ir 原始 IR Map
     * @return 注入两字段后的浅拷贝
     */
    static Map<String, Object> injectSourceFields(String irPath, Map<String, Object> ir) {
        Map<String, Object> copy = new HashMap<>(ir);
        copy.put("ir_path", irPath);
        copy.put("is_published", isPublished(irPath));
        return copy;
    }

    /**
     * oracle is_ir_published：basename 截到第一个 {@code .}（{@code split(".")[0]}，
     * open_utils.py:423-431），再按 "_" 切分，末段必须为恰好 13 位数字时间戳。
     * 文件名本体含点时（如 {@code name.with.dot_<13位>.json}）按第一段判定为未发布
     * （#436 裁决：L2 §4.4 以 oracle 为准修订，非"只剥最后一个扩展名"）。
     *
     * @param irPath 引用路径
     * @return 末段为恰好 13 位数字时间戳时返回 true；irPath 为 null 时返回 false
     */
    static boolean isPublished(String irPath) {
        if (irPath == null) {
            return false;
        }
        String base = irPath.substring(irPath.lastIndexOf('/') + 1);
        int dot = base.indexOf('.');
        if (dot >= 0) {
            base = base.substring(0, dot);
        }
        int idx = base.lastIndexOf('_');
        if (idx < 0 || idx + 1 >= base.length()) {
            return false;
        }
        String last = base.substring(idx + 1);
        if (last.length() != 13) {
            return false;
        }
        for (int i = 0; i < last.length(); i++) {
            if (!Character.isDigit(last.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** 调用方提供 ir_path -> IR Map；缺失即失败。 */
    final class MapControllerIrSource implements ControllerIrSource {
        private final Map<String, Map<String, Object>> irByPath;

        public MapControllerIrSource(Map<String, Map<String, Object>> irByPath) {
            this.irByPath = Map.copyOf(irByPath);
        }

        @Override
        public Map<String, Object> load(String irPath) {
            Map<String, Object> ir = irByPath.get(irPath);
            if (ir == null) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                        "子 IR 缺失: " + irPath);
            }
            return injectSourceFields(irPath, ir);
        }

        @Override
        public Function<String, Map<String, Object>> childIrLoader() {
            return path -> irByPath.getOrDefault(path, Map.of());
        }
    }

    /** 本地 bundle：manifest.json 的 irPathToLocal 解析；路径不得逃逸 bundle 根。 */
    final class BundleControllerIrSource implements ControllerIrSource {
        private static final ObjectMapper MAPPER = new ObjectMapper();
        private static final String MANIFEST_FILE = "manifest.json";

        private final Path bundleDir;
        private final Map<String, String> irPathToLocal;

        public BundleControllerIrSource(Path bundleDir) {
            this.bundleDir = bundleDir.toAbsolutePath().normalize();
            this.irPathToLocal = readPathMap(this.bundleDir);
        }

        @Override
        public Map<String, Object> load(String irPath) {
            String localRel = resolveLocalRelative(irPath).orElse(null);
            if (localRel == null) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                        "bundle 中无法解析 IR 引用: " + irPath);
            }
            Path local = resolveUnderBundle(bundleDir, localRel).orElse(null);
            if (local == null) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING,
                        "IR 引用逃逸 bundle 根: " + irPath + " -> " + localRel);
            }
            try {
                Map<String, Object> ir = MAPPER.readValue(local.toFile(), new TypeReference<>() {
                });
                return injectSourceFields(irPath, ir);
            } catch (IOException e) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                        "IR 文件不可读: " + local, e);
            }
        }

        /**
         * 与 §4 childIrLoader 对齐：精确 key -> 直接相对路径 -> 前缀/后缀宽松匹配。
         *
         * @param irPath 引用路径
         * @return 命中的 bundle 内相对路径；无命中返回 {@link Optional#empty()}
         */
        private Optional<String> resolveLocalRelative(String irPath) {
            String exact = irPathToLocal.get(irPath);
            if (exact != null) {
                return Optional.of(exact);
            }
            if (Files.isRegularFile(bundleDir.resolve(irPath).normalize())) {
                return Optional.of(irPath);
            }
            for (Map.Entry<String, String> e : irPathToLocal.entrySet()) {
                if (e.getKey().endsWith(irPath) || irPath.endsWith(e.getKey())) {
                    return Optional.ofNullable(e.getValue());
                }
            }
            return Optional.empty();
        }

        /**
         * 子工作流 IR 解析：同一 irPathToLocal 宽松匹配；未命中返回空 Map（装配期 WARN + skip，
         * 不失败父装配）；命中但读失败抛 {@link IrAssembleException}（与
         * {@code StudioIrSdk.loadFromBundleResult} 的 loader 同表面）。
         *
         * @return bundle 子流 IR 加载函数
         */
        @Override
        public Function<String, Map<String, Object>> childIrLoader() {
            return path -> {
                String localRel = resolveLocalRelative(path).orElse(null);
                if (localRel == null) {
                    return Map.of();
                }
                Path local = resolveUnderBundle(bundleDir, localRel).orElse(null);
                if (local == null) {
                    return Map.of();
                }
                try {
                    return MAPPER.readValue(local.toFile(), new TypeReference<>() {
                    });
                } catch (IOException e) {
                    throw new IrAssembleException(
                            "IR_SUBWORKFLOW_MISSING", "cannot read child IR " + local, e);
                }
            };
        }

        /**
         * 与 §4 StudioIrSdk.resolveUnderBundle（:285-305）同语义：词法 normalize + startsWith 后，存在时以
         * toRealPath 全路径实解析比对拒绝 symlink 逃逸（含中间目录 symlink）。
         *
         * @param bundleDir bundle 根目录
         * @param relative bundle 内相对路径
         * @return 校验通过的本地路径；逃逸 / 实解析失败返回 {@link Optional#empty()}
         */
        private static Optional<Path> resolveUnderBundle(Path bundleDir, String relative) {
            Path root = bundleDir.toAbsolutePath().normalize();
            Path resolved = root.resolve(relative).normalize();
            if (!resolved.startsWith(root)) {
                return Optional.empty();
            }
            if (!Files.exists(resolved)) {
                return Optional.of(resolved);
            }
            try {
                Path realRoot = root.toRealPath();
                Path realResolved = resolved.toRealPath();
                if (!realResolved.startsWith(realRoot)) {
                    return Optional.empty();
                }
                return Optional.of(realResolved);
            } catch (IOException e) {
                return Optional.empty();
            }
        }

        private static Map<String, String> readPathMap(Path bundleDir) {
            Path manifest = bundleDir.resolve(MANIFEST_FILE);
            if (!Files.isRegularFile(manifest)) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                        "manifest 缺失: " + manifest);
            }
            try {
                JsonNode root = MAPPER.readTree(manifest.toFile());
                JsonNode mapNode = root.get("irPathToLocal");
                if (mapNode == null || !mapNode.isObject()) {
                    throw ControllerIrAssembleException.of(
                            ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                            "manifest 缺 irPathToLocal: " + manifest);
                }
                Map<String, String> result = new LinkedHashMap<>();
                mapNode.fields().forEachRemaining(e -> result.put(e.getKey(), e.getValue().asText()));
                return result;
            } catch (IOException e) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                        "manifest 不可读: " + manifest, e);
            }
        }
    }
}
