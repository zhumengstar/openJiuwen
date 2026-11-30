/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

/**
 * 路径包含守卫的单一真源（安全防线）。
 *
 * <p>
 * 四个文件工具适配器（{@link ReadFileTool}/{@link WriteFileTool}/{@link ListDirTool}/
 * {@link GrepTool}）的带守卫构造器在委托 FilesystemTool 前统一调用
 * {@link #resolveWithinRoot}——模型不能以任意路径读/写/list/grep 出 work 根
 * （绝对路径、{@code ..} 穿越、symlink 逃逸均拒绝）。生产装配走
 * {@code SmartResearchBridge.registerFileTools} 的直构路径，不经本类工厂。
 *
 * <p><b>来源与收敛</b>：四个工具适配器源自 {@code agent-core-ext-react-rails} 的
 * {@code reactrails.tools} 包；该包尚未进入 {@code common} 基线，故在本模块内自持一份。
 * 待上游包进入后收敛。
 *
 * @since 0.2.0
 */
public final class FileToolFactory {
    private FileToolFactory() {
        // Utility class, no instantiation
    }

    /**
     * 路径包含守卫（安全防线）：解析后的绝对路径必须落在 work 根内。
     * FilesystemTool（agent-core 0.1.16）的 resolve 是 root.resolve(path).normalize()
     * 无包含检查——绝对路径与 {@code ..} 前缀均可逃出根，构成任意文件读/写原语。
     * 四个文件工具适配器在委托前统一调用本方法。
     *
     * @param path 模型提供的原始路径
     * @param root work 根路径
     * @return 解析后的安全路径；越界返回 {@link java.util.Optional#empty()}（调用方返回 error）
     */
    static java.util.Optional<String> resolveWithinRoot(final String path, final String root) {
        if (path == null || root == null) {
            return java.util.Optional.empty();
        }
        java.nio.file.Path rootPath = java.nio.file.Paths.get(root)
                .toAbsolutePath().normalize();
        java.nio.file.Path resolved = rootPath.resolve(path).normalize();
        if (!resolved.startsWith(rootPath)) {
            return java.util.Optional.empty();
        }
        // symlink 包含检查：work 内预埋 symlink 指向根外时词法 normalize 不可见——
        // toRealPath 解引用后复检。文件不存在（首次写）时取父目录 realpath 复检
        // （新建文件穿透预埋 symlink 目录的逃逸面闭合）。
        try {
            java.nio.file.Path realRoot = rootPath.toRealPath();
            java.nio.file.Path real = resolved.toRealPath();
            if (!real.startsWith(realRoot)) {
                return java.util.Optional.empty();
            }
        } catch (java.io.IOException e) {
            // 文件不存在——上溯到最深已存在祖先取其 realpath 复检
            try {
                java.nio.file.Path realRoot = rootPath.toRealPath();
                java.nio.file.Path anc = resolved.getParent();
                while (anc != null) {
                    try {
                        if (!anc.toRealPath().startsWith(realRoot)) {
                            return java.util.Optional.empty();
                        }
                        break;
                    } catch (java.io.IOException e3) {
                        anc = anc.getParent();
                    }
                }
            } catch (java.io.IOException e2) {
                // root 不可达——词法检查已过，放行（守卫从 symlink 解引用级降为词法级，
                // 部署上应保证 work 根存在且可 stat）
            }
        }
        return java.util.Optional.of(resolved.toString());
    }
}