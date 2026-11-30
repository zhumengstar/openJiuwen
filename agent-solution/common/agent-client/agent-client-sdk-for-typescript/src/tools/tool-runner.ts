/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type {
    ApprovalProvider, PolicyGuard, ToolExecutionContext, ToolExecutionRecord, ToolRequestView,
} from '../api/types.js';
import { untilAborted } from '../platform/abort.js';
import type { Clock } from '../platform/clock.js';
import { assignDefined, frozenCopy, hasOwn, thrownMessage, truncateChars, utf8Bytes } from '../platform/values.js';
import { isFinalRecord, type ToolLedger } from './ledger.js';
import { renderObservation, type ToolOutcome } from './observation-text.js';
import type { RegisteredTool, ToolRegistry } from './registry.js';

/** 一个待执行的工具请求。 */
export interface ToolRequest extends ToolRequestView {
    arguments: Record<string, unknown>;
    deadlineMs?: number;
}

/** 一个批次的执行环境。 */
export interface BatchContext {
    conversationId: string;
    invocationRef: string;
    taskId: string;
    attributes: Readonly<Record<string, string>>;
    visibleNames: ReadonlySet<string>;
    exposureExpiresAt?: number;
    /** 关闭或代际变化后返回 false。 */
    isActive(): boolean;
    /** 关闭时 abort；正在执行的 handler 随之 abort，执行器不再等待其结束。 */
    signal: AbortSignal;
    onRecord(record: ToolExecutionRecord): void;
    onRequest?(request: ToolRequest): void;
    onResult?(result: ToolResultText): void;
}

/** 同一批次只序列化一次，供展示事件和网络回填共用。 */
export interface ToolResultText { toolCallId: string; text: string }

/** 批次结果。 */
export type BatchResult =
    | { kind: 'DONE'; results: ToolResultText[] }
    | { kind: 'STOPPED' };

/** ToolRunner 依赖。 */
export interface ToolRunnerDeps {
    registry: ToolRegistry;
    ledger: ToolLedger;
    clock: Clock;
    policyGuard?: PolicyGuard;
    approvalProvider?: ApprovalProvider;
    maxToolRecordsPerTask: number;
    maxToolResultBytes: number;
    maxToolResultBytesPerTask: number;
}

type Settled = Pick<ToolExecutionRecord, 'status' | 'errorCode' | 'message' | 'resultSummary'> & {
    outcome: ToolOutcome;
    resultBytes?: number;
};

const SUMMARY_CHARS = 256;

/**
 * 本地工具串行执行器（对应 Java ToolDispatcher 的校验管线，按批次串行）。
 */
export class ToolRunner {
    constructor(private readonly deps: ToolRunnerDeps) {
    }

    /** 逐项执行本轮全部工具请求；全部结算后返回回填内容。 */
    async runBatch(items: readonly ToolRequest[], ctx: BatchContext): Promise<BatchResult> {
        const results: ToolResultText[] = [];
        for (const item of items) {
            if (!ctx.isActive()) {
                return { kind: 'STOPPED' };
            }
            ctx.onRequest?.(item);
            const existing = this.deps.ledger.get(ctx.taskId, item.toolCallId);
            const outcome = undefined !== existing && isFinalRecord(existing.record) && undefined !== existing.outcome
                ? existing.outcome : await this.runOne(item, ctx);
            if (undefined === outcome) {
                return { kind: 'STOPPED' };
            }
            const result = { toolCallId: outcome.toolCallId, text: renderObservation(outcome) };
            results.push(result);
            ctx.onResult?.(result);
        }
        return { kind: 'DONE', results };
    }

    private async runOne(item: ToolRequest, ctx: BatchContext): Promise<ToolOutcome | undefined> {
        if (this.deps.ledger.countFor(ctx.taskId) >= this.deps.maxToolRecordsPerTask) {
            const settled = rejected(item, 'resource_limit', 'tool record limit reached for this task');
            // 账本不再收录这条记录，但仍把拒绝结果交给宿主。
            ctx.onRecord(Object.freeze({ ...baseRecord(item, ctx), status: settled.status,
                errorCode: settled.errorCode, message: settled.message, settledAt: this.deps.clock.now() }));
            return settled.outcome;
        }
        const startedAt = this.deps.clock.now();
        let record = this.write(ctx, { ...baseRecord(item, ctx), status: 'PENDING', startedAt });
        const early = this.precheck(item, ctx);
        if ('rejected' in early) {
            return this.settle(ctx, record, early.rejected);
        }
        const reg = early.reg;
        const toolCtx = this.context(item, ctx, ctx.signal);
        const guard = this.guard(item, reg, toolCtx);
        if (!ctx.isActive()) {
            return undefined;
        }
        if (undefined !== guard) {
            return this.settle(ctx, record, guard);
        }
        const approval = await this.approve(item, reg, toolCtx, ctx, record);
        if (!ctx.isActive()) {
            return undefined;
        }
        record = approval.record;
        if (undefined !== approval.rejected) {
            return this.settle(ctx, record, approval.rejected);
        }
        record = this.write(ctx, { ...record, status: 'RUNNING' });
        const settled = await this.execute(item, reg, ctx);
        if (!ctx.isActive()) {
            return undefined;
        }
        return this.settle(ctx, record, settled);
    }

    private precheck(item: ToolRequest, ctx: BatchContext): { reg: RegisteredTool } | { rejected: Settled } {
        if (undefined !== ctx.exposureExpiresAt && this.deps.clock.now() >= ctx.exposureExpiresAt) {
            return { rejected: rejected(item, 'context_expired',
                `tool exposure window closed at ${new Date(ctx.exposureExpiresAt).toISOString()}`) };
        }
        if (!ctx.visibleNames.has(item.toolName)) {
            return { rejected: rejected(item, 'tool_not_declared',
                `tool not in the ToolView declared for this invocation: ${item.toolName}`) };
        }
        const reg = this.deps.registry.get(item.toolName);
        if (undefined === reg) {
            return { rejected: rejected(item, 'tool_not_found',
                `no local tool registered for name: ${item.toolName}`) };
        }
        for (const key of reg.descriptor.required) {
            if (!hasOwn(item.arguments, key) || undefined === item.arguments[key]) {
                return { rejected: rejected(item, 'invalid_tool_arguments', `missing required argument: ${key}`) };
            }
        }
        return { reg };
    }

    private guard(item: ToolRequest, reg: RegisteredTool, toolCtx: ToolExecutionContext): Settled | undefined {
        const policyGuard = this.deps.policyGuard;
        if (undefined === policyGuard) {
            return undefined;
        }
        try {
            const decision = policyGuard(view(item), reg.descriptor, toolCtx);
            if (false === decision.allowed) {
                return rejected(item, decision.errorCode ?? 'permission_denied', decision.reason ?? 'denied by policy');
            }
            return undefined;
        } catch (thrown) {
            return rejected(item, 'permission_denied', `policy guard failed: ${thrownMessage(thrown)}`);
        }
    }

    private async approve(item: ToolRequest, reg: RegisteredTool, toolCtx: ToolExecutionContext, ctx: BatchContext,
        record: ToolExecutionRecord): Promise<{ record: ToolExecutionRecord; rejected?: Settled }> {
        const provider = this.deps.approvalProvider;
        if (!reg.descriptor.requiresApproval || undefined === provider) {
            return { record: { ...record, approval: 'NOT_REQUIRED' } };
        }
        const approving = this.write(ctx, { ...record, status: 'APPROVING' });
        try {
            const decision = await untilAborted(Promise.resolve(provider(view(item), reg.descriptor, toolCtx)),
                ctx.signal, () => new Error('invocation closed'));
            if (true === decision?.approved) {
                return { record: { ...approving, approval: 'APPROVED' } };
            }
            return { record: { ...approving, approval: 'REJECTED' },
                rejected: rejected(item, 'rejected', decision?.reason ?? 'approval rejected') };
        } catch (thrown) {
            return { record: { ...approving, approval: 'REJECTED' },
                rejected: rejected(item, 'rejected', `approval failed: ${thrownMessage(thrown)}`) };
        }
    }

    private async execute(item: ToolRequest, reg: RegisteredTool, ctx: BatchContext): Promise<Settled> {
        const timeoutMs = reg.descriptor.timeoutMs;
        const abort = new AbortController();
        const clock = this.deps.clock;
        const startedAt = clock.now();
        let timer;
        let onClose = (): void => undefined;
        const timed = new Promise<Settled>((resolve) => {
            if (0 < timeoutMs) {
                timer = clock.after(timeoutMs, () => resolve(timedOut(item, timeoutMs)));
            }
            onClose = () => {
                abort.abort();
                resolve(errored(item, 'invocation closed'));
            };
            ctx.signal.addEventListener('abort', onClose);
        });
        let run: Promise<Settled>;
        const maxBytes = Math.min(this.deps.maxToolResultBytes, Math.max(0,
            this.deps.maxToolResultBytesPerTask - this.deps.ledger.resultBytesFor(ctx.taskId)));
        try {
            const value = reg.handler(frozenCopy(item.arguments), this.context(item, ctx, abort.signal));
            run = Promise.resolve(value).then((v) => !ctx.signal.aborted
                ? normalizeResult(item, v, maxBytes) : errored(item, 'invocation closed'),
            (e) => thrownOutcome(item, e));
        } catch (thrown) {
            run = Promise.resolve(thrownOutcome(item, thrown));
        }
        let settled: Settled;
        if (0 < timeoutMs && clock.now() - startedAt >= timeoutMs) {
            settled = timedOut(item, timeoutMs);
        } else {
            settled = await Promise.race([run, timed]);
        }
        clock.clear(timer);
        ctx.signal.removeEventListener('abort', onClose);
        if ('TIMEOUT' === settled.status) {
            abort.abort();
            const ledger = this.deps.ledger;
            run.then((late) => ledger.markLate(ctx.taskId, item.toolCallId, 'OK' === late.status ? 'OK' : 'ERROR'),
                () => ledger.markLate(ctx.taskId, item.toolCallId, 'ERROR'));
        }
        return settled;
    }

    private context(item: ToolRequest, ctx: BatchContext, signal: AbortSignal): ToolExecutionContext {
        const toolCtx: ToolExecutionContext = {
            conversationId: ctx.conversationId,
            invocationRef: ctx.invocationRef,
            toolCallId: item.toolCallId,
            toolId: item.toolName,
            signal,
            attributes: ctx.attributes,
        };
        if (undefined !== item.deadlineMs) {
            toolCtx.serverDeadlineMs = item.deadlineMs;
        }
        return toolCtx;
    }

    private write(ctx: BatchContext, record: ToolExecutionRecord): ToolExecutionRecord {
        const frozen = Object.freeze({ ...record });
        this.deps.ledger.put(ctx.taskId, { record: frozen });
        ctx.onRecord(frozen);
        return frozen;
    }

    private settle(ctx: BatchContext, record: ToolExecutionRecord, settled: Settled): ToolOutcome {
        const next: ToolExecutionRecord = { ...record, status: settled.status, settledAt: this.deps.clock.now() };
        assignDefined(next, 'errorCode', settled.errorCode);
        assignDefined(next, 'message', settled.message);
        assignDefined(next, 'resultSummary', settled.resultSummary);
        const frozen = Object.freeze(next);
        this.deps.ledger.put(ctx.taskId, { record: frozen, outcome: settled.outcome,
            resultBytes: settled.resultBytes });
        ctx.onRecord(frozen);
        return settled.outcome;
    }
}

function baseRecord(item: ToolRequest, ctx: BatchContext): ToolExecutionRecord {
    return {
        invocationRef: ctx.invocationRef,
        toolCallId: item.toolCallId,
        toolName: item.toolName,
        status: 'PENDING',
        delivery: 'NOT_SENT',
    };
}

function view(item: ToolRequest): ToolRequestView {
    return frozenCopy({ toolCallId: item.toolCallId, toolName: item.toolName, arguments: item.arguments });
}

function rejected(item: ToolRequest, errorCode: string, message: string): Settled {
    return failed(item, 'rejected', errorCode, message);
}

function timedOut(item: ToolRequest, timeoutMs: number): Settled {
    return failed(item, 'timeout', 'timeout', `tool timed out after ${timeoutMs}ms`);
}

function errored(item: ToolRequest, message: string): Settled {
    return failed(item, 'error', 'tool_execution_error', message);
}

const FAILURE_STATUSES = { rejected: 'REJECTED', timeout: 'TIMEOUT', error: 'ERROR' } as const;

/** 执行记录与回填内容从同一个失败结果生成，保持两种状态命名及 wire 字段顺序。 */
function failed(item: ToolRequest, status: keyof typeof FAILURE_STATUSES, errorCode: string, message: string): Settled {
    return { status: FAILURE_STATUSES[status], errorCode, message,
        outcome: { toolCallId: item.toolCallId, status, errorCode, message } };
}

function thrownOutcome(item: ToolRequest, thrown: unknown): Settled {
    return errored(item, thrownMessage(thrown));
}

function normalizeResult(item: ToolRequest, value: unknown, maxBytes: number): Settled {
    try {
        return normalizeBoundedResult(item, value, maxBytes);
    } catch (error) {
        return error === RESULT_TOO_LARGE
            ? rejected(item, 'resource_limit', 'tool result exceeds the individual or remaining Task byte budget; return a resultRef')
            : errored(item, 'result not serializable');
    }
}

function normalizeBoundedResult(item: ToolRequest, value: unknown, maxBytes: number): Settled {
    if (typeof value !== 'object' || null === value) {
        return errored(item, 'tool returned neither {result} nor {resultRef}');
    }
    if (hasOwn(value, 'resultRef') && typeof (value as { resultRef: unknown }).resultRef === 'string') {
        const ref = (value as { resultRef: string }).resultRef;
        const serialized = boundedStringify(ref, maxBytes) as string;
        return { status: 'OK', resultSummary: truncateChars(ref, SUMMARY_CHARS), resultBytes: utf8Bytes(serialized),
            outcome: { toolCallId: item.toolCallId, status: 'ok', resultRef: ref } };
    }
    if (!hasOwn(value, 'result')) {
        return errored(item, 'tool returned neither {result} nor {resultRef}');
    }
    const result = (value as { result: unknown }).result;
    const serialized = boundedStringify(result, maxBytes);
    const outcome: ToolOutcome = { toolCallId: item.toolCallId, status: 'ok' };
    if (undefined !== serialized) {
        outcome.result = JSON.parse(serialized);
    }
    return { status: 'OK', resultSummary: truncateChars(serialized ?? '', SUMMARY_CHARS), outcome,
        resultBytes: undefined === serialized ? 0 : utf8Bytes(serialized) };
}

const RESULT_TOO_LARGE = Symbol('RESULT_TOO_LARGE');

/** 序列化过程中就拒绝超限结果，避免先拷进账本。 */
function boundedStringify(value: unknown, maxBytes: number): string | undefined {
    let lowerBound = 0;
    let root = true;
    const chargeString = (text: string): void => {
        if (text.length > maxBytes - lowerBound) {
            throw RESULT_TOO_LARGE;
        }
        lowerBound += utf8Bytes(JSON.stringify(text));
    };
    const serialized = JSON.stringify(value, function (key, nested: unknown): unknown {
        const serializable = undefined !== nested && typeof nested !== 'function' && typeof nested !== 'symbol';
        if (!root && !Array.isArray(this) && serializable) {
            chargeString(key);
        }
        root = false;
        if (typeof nested === 'string') {
            chargeString(nested);
        } else if (null === nested || typeof nested === 'number' || typeof nested === 'boolean') {
            lowerBound += JSON.stringify(nested).length;
        } else if (typeof nested === 'object') {
            lowerBound += 2;
        } else if (Array.isArray(this) && !serializable) {
            lowerBound += 4;
        }
        if (lowerBound > maxBytes) {
            throw RESULT_TOO_LARGE;
        }
        return nested;
    });
    // 下界不含分隔符，最后再按完整序列化结果核对字节数。
    if (undefined !== serialized && utf8Bytes(serialized) > maxBytes) {
        throw RESULT_TOO_LARGE;
    }
    return serialized;
}
