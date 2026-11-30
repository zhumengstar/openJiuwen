/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.exec;

import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.state.State;
import com.openjiuwen.core.session.state.WorkflowCommitState;
import com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession;
import com.openjiuwen.core.workflow.internal.WorkflowRuntimeState;

import java.util.Optional;

/**
 * core 0.1.17 会话桥：向 core 传递 session 前，把非 runtime 的普通会话包装成
 * {@link WorkflowRuntimeSession}，其 {@link WorkflowRuntimeState} 与 caller state
 * <b>活共享</b>同一组 io/global/comp/workflow bucket（同 core {@code createNodeState}
 * 的共享方式，非 {@code WorkflowRuntimeState.from()} 的快照拷贝）。
 *
 * <p>core 0.1.17 的 {@code Workflow.createWorkflowSession} / {@code createSubWorkflowSession}
 * / {@code WorkflowRuntimeSession.nodeSession} 只对 runtime 形态复用 state：普通 session
 * 一律新建空 state，caller state 完全不参与执行（agent-core-java issue #203 分叉一/二）。
 * 桥接后执行期 global 写（{@code ${_request}}、{@code message_outputs} 等）commit 进共享
 * bucket，caller 立即可见，无需写回。</p>
 *
 * <p>issue #203 出结论后本桥可退化为纯穿透。</p>
 *
 * @since 2026-10-10
 */
public final class RuntimeSessionBridge {
    private RuntimeSessionBridge() {}

    /**
     * 保留 {@link NodeSession} 身份元数据（workflowId/parentId/executableId/nodeId/
     * workflowNestingDepth）的桥接，子工作流路径使用：core {@code createSubWorkflowSession}
     * 从 runtime inner 抄 executableId 作为子图 executable 前缀（node_sub → node_sub.msg，
     * 与 0.1.16 / Python oracle 语义一致）。
     *
     * <p>非 {@link NodeSession} 形态（含 runtime 穿透、mock、state 不可解析）原样返回，
     * 维持既有行为。</p>
     *
     * @param base caller 侧普通 session（可为 null）
     * @return runtime 包装或原 session
     * @since 0.1.0
     */
    public static BaseSession of(BaseSession base) {
        if (base instanceof WorkflowRuntimeSession || !(base instanceof NodeSession node)) {
            return base;
        }
        WorkflowCommitState source = commitStateOf(base).orElse(null);
        if (source == null) {
            return base;
        }
        return new WorkflowRuntimeSession(
                node.workflowId(),
                base,
                node.sessionId(),
                liveState(source),
                node.callbackManager(),
                node.parentId(),
                node.executableId(),
                node.nodeId(),
                node.nodeType(),
                node.workflowNestingDepth(),
                false);
    }

    /**
     * 匿名桥接，loop 路径使用：与 core {@code WorkflowRuntimeSession.nodeSession} 对普通
     * base 的匿名包装同款空 executable 前缀（{@code nodeSession(bridge, id)} 产出 {@code id}
     * 而非 {@code id.id}），但 state 与 caller 活共享。
     *
     * @param base caller 侧普通 session（可为 null）
     * @return runtime 包装或原 session
     * @since 0.1.0
     */
    public static BaseSession anonymous(BaseSession base) {
        if (base instanceof WorkflowRuntimeSession) {
            return base;
        }
        WorkflowCommitState source = commitStateOf(base).orElse(null);
        if (source == null) {
            return base;
        }
        return new WorkflowRuntimeSession("", base, null, liveState(source), null);
    }

    private static Optional<WorkflowCommitState> commitStateOf(BaseSession base) {
        if (base == null) {
            return Optional.empty();
        }
        try {
            State state = base.state();
            return state instanceof WorkflowCommitState commitState ? Optional.of(commitState) : Optional.empty();
        } catch (RuntimeException | Error ignored) {
            // mock / incomplete session —— 维持现状，交 core 自行新建空 state
            return Optional.empty();
        }
    }

    private static WorkflowRuntimeState liveState(WorkflowCommitState source) {
        return new WorkflowRuntimeState(
                source.getIoState(),
                source.getGlobalState(),
                source.getCompState(),
                source.getWorkflowState(),
                source.getTraceState(),
                "",
                "");
    }
}
