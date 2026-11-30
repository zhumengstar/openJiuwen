/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { partsText, type ProtocolArtifact } from '../protocol/frames.js';

/** 按 Artifact identity 物化根 Agent 业务输出（移植 Java RootOutputReducer）。 */
export class RootOutputReducer {
    private readonly artifacts = new Map<string, string>();

    /** 调用树事件与 controller_output 不计入根输出。 */
    accept(artifact: ProtocolArtifact): void {
        if (artifact.agentEventDeclared || artifact.controllerOutput) {
            return;
        }
        const previous = artifact.append ? this.artifacts.get(artifact.artifactId) ?? '' : '';
        // 只保留根答案文本；即使没有文本也保留键，区分空答案与未观测到业务产物。
        this.artifacts.set(artifact.artifactId, previous + partsText(artifact.parts));
    }

    replaceWithTaskSnapshot(snapshot: readonly ProtocolArtifact[]): void {
        this.artifacts.clear();
        for (const artifact of snapshot) {
            this.accept(artifact);
        }
    }

    /** 未观测到根业务产物时返回 undefined。 */
    currentText(): string | undefined {
        return 0 === this.artifacts.size ? undefined : [...this.artifacts.values()].join('');
    }
}
