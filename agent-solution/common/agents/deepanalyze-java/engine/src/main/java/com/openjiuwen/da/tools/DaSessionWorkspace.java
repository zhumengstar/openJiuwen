/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 会话级工作区根解析——文件/执行/推送工具的会话隔离单点。
 *
 * <p>根构成律：基础根（配置 {@code deepanalyze.workspace.root}，缺省 agent 工作
 * 目录）+ 会话段（{@code {base}/{sessionId}/}）。会话身份取工具调用窗口的
 * 请求级上下文（Rail 在 beforeToolCall 置入）；窗口外（非 DA 链路或子 Agent
 * 线程）恒无会话，维持基础根——与无会话时的既有行为零偏差。</p>
 *
 * <p>会话段做字符安全化（仅字母数字与 {@code -_.} 原样，其余替换为下划线），
 * 阻断会话 id 携带路径穿越段。{@code .push/} 是推送历史的保留区，文件工具
 * 拒绝访问（{@link #targetsPushArea}）。</p>
 *
 * @since 0.1.3
 */
public final class DaSessionWorkspace {
    /** 推送历史保留目录名（文件工具不可访问）。 */
    public static final String PUSH_AREA = ".push";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaSessionWorkspace.class);

    private DaSessionWorkspace() {
    }

    /**
     * 当前工具调用窗口的会话 id。
     *
     * @return 会话 id（窗口外为空）
     */
    public static Optional<String> currentSessionId() {
        return DaToolContextHolder.get().map(DaToolContext::sessionId);
    }

    /**
     * 解析当前调用的生效工作区根（有会话 → 基础根下挂会话段；无会话 → 基础根）。
     *
     * <p>会话段经 {@link #safeSegment} 安全化并整体规范化，最终路径必须仍在
     * 基础根内（belt-and-braces——"."/".." 形态的会话段在 resolve 后 normalize
     * 会逃出基础根，此处兜底回落基础根）。</p>
     *
     * @param baseRoot 基础根（任意形态，内部规范化）
     * @param sessionSegmentEnabled 会话段开关（false 时不挂段，用于关态基线验证）
     * @return 生效根（绝对规范化路径，恒在基础根内；有会话段时连带创建目录——
     *         权限裁决/输出通道等消费路径同带此副作用）
     */
    public static Path effectiveRoot(final Path baseRoot, final boolean sessionSegmentEnabled) {
        Path normalized = baseRoot.toAbsolutePath().normalize();
        if (!sessionSegmentEnabled) {
            return normalized;
        }
        return effectiveRootWithSession(normalized);
    }

    /**
     * 解析当前调用的生效工作区根（单参重载——会话段开关经系统属性桥接读取，
     * 语义同 {@link #effectiveRoot(Path, boolean)}）。
     *
     * @param baseRoot 基础根（任意形态，内部规范化）
     * @return 生效根（绝对规范化路径，恒在基础根内；有会话段时连带创建目录）
     */
    public static Path effectiveRoot(final Path baseRoot) {
        return effectiveRoot(baseRoot, isSessionSegmentEnabled());
    }

    private static boolean isSessionSegmentEnabled() {
        return Boolean.parseBoolean(System.getProperty(
                "deepanalyze.workspace.session-segment-enabled", "true"));
    }

    /**
     * 在已规范化的基础根上挂会话段（belt-and-braces 越界回落——语义详见
     * {@link #effectiveRoot(Path, boolean)}）。
     *
     * @param normalizedBase 已规范化的基础根
     * @return 生效根（恒在基础根内）
     */
    static Path effectiveRootWithSession(final Path normalizedBase) {
        Path effective = currentSessionId()
                .map(DaSessionWorkspace::safeSegment)
                .map(normalizedBase::resolve)
                .map(Path::normalize)
                .orElse(normalizedBase);
        boolean hasSession = effective.startsWith(normalizedBase) && !effective.equals(normalizedBase);
        Path root = effective.startsWith(normalizedBase) ? effective : normalizedBase;
        // 会话段目录统一创建（#465：此前仅 shell 路径创建——成员不跑 shell 时目录
        // 永不存在）。只对有会话段的形态创建：无会话时保持零偏差（不替调用方
        // 创建它自己给的基础根——glob 对缺失根的 fail-fast 判定依赖根不存在的
        // 原状）。创建失败静默——调用方（glob/grep/list_files）对缺失目录 fail-fast 同口径。
        if (hasSession) {
            try {
                Files.createDirectories(root);
            } catch (IOException ex) {
                LOGGER.warn("session workspace directory creation failed: {}", ex.getMessage());
            }
        }
        return root;
    }

    /**
     * 判定解析后的路径是否落在推送历史保留区。
     *
     * @param root 生效根
     * @param resolved 已解析路径
     * @return 落在 {@code {root}/.push/} 下为 true
     */
    public static boolean targetsPushArea(final Path root, final Path resolved) {
        return resolved.startsWith(root.resolve(PUSH_AREA).normalize());
    }

    /**
     * 会话级命令工作目录：有会话时挂会话段并确保目录存在（首条命令前目录
     * 可能尚未创建，cwd 缺失会让通道执行直接失败）；目录创建失败回落
     * 基础根（命令仍可执行，仅失去会话隔离）。
     *
     * @param baseWorkDir 基础工作目录（构造期注入）
     * @return 生效 cwd（绝对路径）
     */
    public static String effectiveWorkDir(final String baseWorkDir) {
        Path base = Path.of(baseWorkDir).toAbsolutePath().normalize();
        if (currentSessionId().isEmpty()) {
            return base.toString();
        }
        Path sessionRoot = effectiveRoot(base);
        try {
            Files.createDirectories(sessionRoot);
        } catch (IOException ex) {
            LOGGER.warn("session workspace directory creation failed, falling back to base root: {}",
                    ex.getMessage());
            return base.toString();
        }
        return sessionRoot.toString();
    }

    private static String safeSegment(final String sessionId) {
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < sessionId.length(); i++) {
            char current = sessionId.charAt(i);
            safe.append(Character.isLetterOrDigit(current) || current == '-' || current == '_'
                    || current == '.' ? current : '_');
        }
        String segment = safe.toString();
        // "."/".." 是路径语义段（当前层/父层）——替换为惰性段，防 resolve 后
        // normalize 逃出基础根或失去会话隔离
        if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
            return "_";
        }
        return segment;
    }
}
