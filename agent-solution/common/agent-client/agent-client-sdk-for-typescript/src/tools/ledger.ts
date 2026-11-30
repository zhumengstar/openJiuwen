/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ToolExecutionRecord } from '../api/types.js';
import type { ToolOutcome } from './observation-text.js';

/** 一条账目：执行记录 + 回填内容。 */
export interface LedgerEntry {
    record: ToolExecutionRecord;
    /** 结算后才有。 */
    outcome?: ToolOutcome;
    resultBytes?: number;
}

const FINAL_STATUSES = new Set<ToolExecutionRecord['status']>(['OK', 'ERROR', 'REJECTED', 'TIMEOUT']);

export function isFinalRecord(record: ToolExecutionRecord): boolean {
    return FINAL_STATUSES.has(record.status);
}

/** 按 (taskId, toolCallId) 的工具执行账本。 */
export class ToolLedger {
    private readonly byTask = new Map<string, Map<string, LedgerEntry>>();
    private readonly order = new Set<LedgerEntry>();

    get(taskId: string, toolCallId: string): LedgerEntry | undefined {
        return this.byTask.get(taskId)?.get(toolCallId);
    }

    countFor(taskId: string): number {
        return this.byTask.get(taskId)?.size ?? 0;
    }

    /** 当前 Task 为去重保留的完整结果总字节数。 */
    resultBytesFor(taskId: string): number {
        let bytes = 0;
        for (const entry of this.byTask.get(taskId)?.values() ?? []) {
            bytes += entry.resultBytes ?? 0;
        }
        return bytes;
    }

    /** Task 不再可由本客户端推进时，仅保留用于诊断的记录摘要。 */
    releaseResults(taskId: string): void {
        for (const entry of this.byTask.get(taskId)?.values() ?? []) {
            delete entry.outcome;
            delete entry.resultBytes;
        }
    }

    /** 关闭时同步收尾未结算的执行记录；不声称已中止宿主的外部副作用。 */
    stopTask(taskId: string, at: number): readonly ToolExecutionRecord[] {
        const changed: ToolExecutionRecord[] = [];
        for (const entry of this.byTask.get(taskId)?.values() ?? []) {
            if (isFinalRecord(entry.record)) {
                if ('NOT_SENT' === entry.record.delivery) {
                    this.markDelivery(taskId, [entry.record.toolCallId], 'STOPPED');
                }
                continue;
            }
            const record: ToolExecutionRecord = Object.freeze({ ...entry.record, status: 'ERROR',
                errorCode: 'execution_stopped', message: 'local execution observation stopped; external effects may have occurred',
                settledAt: at, delivery: 'STOPPED' });
            this.put(taskId, { record });
            changed.push(record);
        }
        return changed;
    }

    /** 最后一个关联句柄被淘汰后，释放其 Task 账本。 */
    retainTasks(taskIds: ReadonlySet<string>): void {
        for (const [taskId, entries] of this.byTask) {
            if (!taskIds.has(taskId)) {
                for (const entry of entries.values()) {
                    this.order.delete(entry);
                }
                this.byTask.delete(taskId);
            }
        }
    }

    put(taskId: string, entry: LedgerEntry): void {
        let forTask = this.byTask.get(taskId);
        if (undefined === forTask) {
            forTask = new Map();
            this.byTask.set(taskId, forTask);
        }
        const existing = forTask.get(entry.record.toolCallId);
        if (undefined === existing) {
            // 内部槽位保持稳定，对外仍返回不可变快照。
            const slot = { ...entry };
            this.order.add(slot);
            forTask.set(entry.record.toolCallId, slot);
        } else {
            existing.record = entry.record;
            existing.outcome = entry.outcome;
            existing.resultBytes = entry.resultBytes;
        }
    }

    markDelivery(taskId: string, toolCallIds: readonly string[], delivery: ToolExecutionRecord['delivery']): void {
        for (const id of toolCallIds) {
            const entry = this.get(taskId, id);
            if (undefined !== entry) {
                this.put(taskId, { ...entry, record: Object.freeze({ ...entry.record, delivery }) });
            }
        }
    }

    /** 超时项迟到完成时只补记，不改写已结算的结果。 */
    markLate(taskId: string, toolCallId: string, late: 'OK' | 'ERROR'): void {
        const entry = this.get(taskId, toolCallId);
        if (undefined !== entry) {
            this.put(taskId, { ...entry, record: Object.freeze({ ...entry.record, lateCompletion: late }) });
        }
    }

    /** 按首次写入顺序；省略 invocationRef 时返回全部。 */
    records(invocationRef?: string): readonly ToolExecutionRecord[] {
        const all = [...this.order].map((entry) => entry.record);
        return Object.freeze(undefined === invocationRef ? all : all.filter((r) => r.invocationRef === invocationRef));
    }

    clear(): void {
        this.byTask.clear();
        this.order.clear();
    }
}
