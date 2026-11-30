/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.api.calltree;

/**
 * 调用树解析/归并的非致命诊断；不代表业务调用失败。
 *
 * @since 2026-07-27
 */
public record CallTreeDiagnostic(String code, String message, String artifactId) {
    /** 无效的代理事件。 */
    public static final String AGENT_EVENT_INVALID = "AGENT_EVENT_INVALID";

    /** 父节点暂未观测到。 */
    public static final String PARENT_NOT_FOUND = "PARENT_NOT_FOUND";

    /** orphan buffer 超限。 */
    public static final String ORPHAN_LIMIT_EXCEEDED = "ORPHAN_LIMIT_EXCEEDED";

    /** delegation 会形成环。 */
    public static final String CYCLE_DETECTED = "CYCLE_DETECTED";

    /** 多父节点。 */
    public static final String MULTIPLE_PARENTS = "MULTIPLE_PARENTS";

    /** Artifact 归属冲突。 */
    public static final String ARTIFACT_OWNER_CONFLICT = "ARTIFACT_OWNER_CONFLICT";

    /** 单 Artifact 超限。 */
    public static final String ARTIFACT_LIMIT_EXCEEDED = "ARTIFACT_LIMIT_EXCEEDED";

    /** 调用树节点数或总字节超限。 */
    public static final String TREE_LIMIT_EXCEEDED = "TREE_LIMIT_EXCEEDED";

    /** 祖先与后代同时输出。 */
    public static final String SPEAKING_HIERARCHY_VIOLATION = "SPEAKING_HIERARCHY_VIOLATION";

    /** 恢复路径可能存在断线窗口。 */
    public static final String RECOVERY_GAP_POSSIBLE = "RECOVERY_GAP_POSSIBLE";

    /** 未解决的孤儿节点。 */
    public static final String UNRESOLVED_ORPHAN = "UNRESOLVED_ORPHAN";

    /** @deprecated use {@link #ARTIFACT_OWNER_CONFLICT}. */
    @Deprecated(since = "2026-08-29", forRemoval = false)
    public static final String ARTIFACT_ID_CONFLICT = ARTIFACT_OWNER_CONFLICT;

    /** @deprecated use {@link #CYCLE_DETECTED}. */
    @Deprecated(since = "2026-08-29", forRemoval = false)
    public static final String ILLEGAL_CYCLE = CYCLE_DETECTED;

    /** @deprecated use {@link #TREE_LIMIT_EXCEEDED} or a more specific limit code. */
    @Deprecated(since = "2026-08-29", forRemoval = false)
    public static final String RESOURCE_LIMIT = TREE_LIMIT_EXCEEDED;
}
