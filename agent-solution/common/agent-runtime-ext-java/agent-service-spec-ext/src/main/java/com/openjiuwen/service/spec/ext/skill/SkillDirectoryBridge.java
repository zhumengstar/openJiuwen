/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skill;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Skill 目录静态桥：加载 skill 的一方（EDP 引擎增强器、SkillHub 安装器等）发布 skill
 * 根目录，可观测装配侧（otel handler 的 skill 归属解析）经本桥读取。两侧无直接依赖
 * （引擎不依赖 otel 装配、装配侧不依赖引擎配置对象），未发布时快照为空——可观测侧
 * 自然降级为不携带 skill 属性，零行为变化。
 *
 * <p>作用域语义：本桥是部署级（JVM 级）目录集合，不带 agent 维度。消费侧只做
 * 路径归属解析（ needle 携带完整根路径），多实例（EdpaMultiInstanceAssembler
 * 多 root）下归属依然正确——实例 A 的执行引用 A 的根路径即命中 A 的 skill；
 * 同名 skill 视为同一逻辑 skill。装载清单（某实例装了哪些 skill）不提供——
 * tracer 上下文无可靠 agent 身份，若未来需要须演进为按 agentId 作用域发布。
 *
 * @since 2026-09-23
 */
public final class SkillDirectoryBridge {
    private static final Set<String> SKILL_DIRS = ConcurrentHashMap.newKeySet();

    private SkillDirectoryBridge() {
    }

    /**
     * Publishes a skill root directory (idempotent).
     *
     * @param dir skill root directory (null-safe); may be a container of skill
     *            subdirectories or a single skill directory
     */
    public static void register(Path dir) {
        if (dir != null) {
            SKILL_DIRS.add(dir.toAbsolutePath().normalize().toString());
        }
    }

    /**
     * Clears all published directories (shutdown / tests).
     */
    public static void clear() {
        SKILL_DIRS.clear();
    }

    /**
     * Returns an immutable snapshot of published skill root directories.
     *
     * @return absolute normalized directory strings (empty when nothing published)
     */
    public static Set<String> snapshot() {
        return Set.copyOf(SKILL_DIRS);
    }
}
