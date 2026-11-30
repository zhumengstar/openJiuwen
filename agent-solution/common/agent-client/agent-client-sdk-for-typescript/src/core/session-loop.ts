/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError, isAgentClientError, withAttribution, type AgentClientError } from '../api/errors.js';
import type {
    AnswerReceipt, ConfirmationAnswer, ConfirmationSubmissionReceipt, EndpointKind, InvocationSnapshot,
    OperationKind, ResourceLimits, UserInputView,
} from '../api/types.js';
import type { ClaimedAnswer } from '../confirmation/desk.js';
import type { Frame } from '../protocol/frames.js';
import { parseFrame } from '../protocol/frames.js';
import {
    buildGet, buildResume, buildSubscribe, confirmationParts, targetedParts, type RpcCall,
} from '../protocol/encode.js';
import { isTerminal } from '../protocol/states.js';
import type { Clock, TimerHandle } from '../platform/clock.js';
import { uuid } from '../platform/ids.js';
import { frozenCopy, isObject, thrownMessage } from '../platform/values.js';
import type { ToolLedger } from '../tools/ledger.js';
import type { BatchContext, ToolRequest, ToolRunner } from '../tools/tool-runner.js';
import type { ControlledTransport } from '../transport/controlled-transport.js';
import { Invocation, type InvocationInit } from './invocation.js';
import { Deferred } from './deferred.js';
import { delayForFailure, shouldReconcileSubscriptionFailure, type RetrySettings } from './recovery.js';
import { classifyPending, pendingIds, RoundCollector } from './round.js';

/** 会话循环状态（L2 §3.1）。 */
type LoopState = 'IDLE' | 'IN_FLIGHT' | 'ROUND_END' | 'RUNNING_TOOLS' | 'AWAITING_HOST' | 'BACKOFF';

/** 一轮响应的来源。 */
type Origin = 'CREATE' | 'SUBMISSION' | 'RECOVERY' | 'POLL';

/** 回答与可选的后端回执共同随队列、在途提交流转。 */
interface PendingConfirmation extends ClaimedAnswer {
    receipt?: Deferred<ConfirmationSubmissionReceipt>;
}

type Submission = {
    call: RpcCall;
    ids: string[];
    resent: boolean;
} & (
    | { kind: 'CONFIRMATION'; confirmation: PendingConfirmation }
    | { kind: 'TOOL_RESULTS' | 'CONTINUE_INPUT'; confirmation?: never }
);

interface Exchanged {
    ok: boolean;
    error?: AgentClientError;
    collector: RoundCollector;
    stale: boolean;
}

/** 会话设置（已归一化）。 */
export interface SessionSettings {
    conversationId: string;
    endpointKind: EndpointKind;
    retry: RetrySettings;
    blockingObservationMs: number;
    confirmationTimeoutMs?: number;
    limits: ResourceLimits;
}

/** 会话依赖。 */
export interface SessionDeps {
    transport: ControlledTransport;
    clock: Clock;
    ledger: ToolLedger;
    runner: ToolRunner;
}

/** 新调用参数（不含会话提供的部分）。 */
export type NewInvocation = Omit<InvocationInit, 'clock' | 'onTimeoutClaim' | 'confirmationTimeoutMs'
    | 'conversationId' | 'maxOutputBytes'>;

const SILENT = (): void => undefined;

/**
 * 单名额会话循环：同一时刻最多一个后端请求，所有恢复、工具回填、确认提交都在这里串行推进。
 */
export class SessionLoop {
    private state: LoopState = 'IDLE';
    private generation = 0;
    private active?: Invocation;
    private readonly invocations = new Map<string, Invocation>();
    private abort = new AbortController();
    private timer?: TimerHandle;
    private answers: PendingConfirmation[] = [];
    private inFlightConfirmation?: PendingConfirmation;
    private closed = false;

    constructor(private readonly settings: SessionSettings, private readonly deps: SessionDeps) {
    }

    isClosed(): boolean {
        return this.closed;
    }

    /** 同步完成状态转换后发起创建请求。 */
    startInvocation(init: NewInvocation, createCall: RpcCall): Invocation {
        this.ensureOpen();
        if (undefined !== this.active) {
            throw agentError('CLIENT_BUSY', `invocation ${this.active.ref} is still active; close it first`);
        }
        const inv = this.createInvocation(init);
        inv.createCall = createCall;
        this.active = inv;
        this.pruneHistory();
        void this.runCreate(inv);
        return inv;
    }

    /** 回答用户输入等待点，并开始续接调用。 */
    startContinuation(relatedRef: string, answers: string | Readonly<Record<string, string>>,
        ids: { ref: string; idempotencyKey: string }): Invocation {
        this.ensureOpen();
        const old = this.invocations.get(relatedRef);
        if (undefined === old) {
            throw agentError('INVOCATION_NOT_FOUND', `invocation not found: ${relatedRef}`);
        }
        if (old !== this.active) {
            throw agentError('INVALID_CONTINUATION', `invocation ${relatedRef} is historical`);
        }
        if ('user_input' !== old.pending?.kind || undefined === old.taskId) {
            throw agentError('INVALID_CONTINUATION', `invocation ${relatedRef} is not waiting for user input`);
        }
        if ('AWAITING_HOST' !== this.state) {
            throw agentError('CLIENT_BUSY', 'a request is in flight');
        }
        const parts = answerParts(old.pending.items, answers);
        const inv = this.createInvocation({ ref: ids.ref, idempotencyKey: ids.idempotencyKey, mode: old.mode,
            agentId: old.agentId, attributes: old.attributes, toolView: old.toolView, relatedRef: old.ref,
            taskId: old.taskId, task: old.task });
        // 输出预算随 Task 共享；完整性标记按调用保留，避免续接改变历史快照。
        inv.outputCompleteness = old.outputCompleteness;
        this.active = inv;
        this.pruneHistory();
        const call = buildResume({ mode: inv.mode, messageId: inv.idempotencyKey,
            conversationId: this.settings.conversationId, taskId: old.taskId, parts: parts.parts });
        void this.submit(inv, { kind: 'CONTINUE_INPUT', call, ids: parts.ids, resent: false });
        return inv;
    }

    async query(ref: string): Promise<InvocationSnapshot> {
        this.ensureOpen();
        const inv = this.invocations.get(ref);
        if (undefined === inv) {
            throw agentError('INVOCATION_NOT_FOUND', `invocation not found: ${ref}`);
        }
        if (inv === this.active && 'IDLE' !== this.state && 'AWAITING_HOST' !== this.state) {
            throw agentError('CLIENT_BUSY', 'the session is observing or running tools');
        }
        if (undefined === inv.taskId) {
            throw agentError('NO_TASK_ASSOCIATION', 'invocation has no task association',
                { invocationRef: ref, operation: 'GET_TASK' });
        }
        if (inv !== this.active) {
            return inv.snapshot();
        }
        const previous = this.state;
        const ex = await this.getTask(inv);
        if (ex.stale) {
            return inv.snapshot();
        }
        if (!ex.ok) {
            this.state = previous;
            inv.stale = true;
            this.drainAnswers(inv);
            throw ex.error ?? agentError('PROTOCOL_ERROR', 'GetTask returned no valid task', { invocationRef: ref });
        }
        this.onQueried(inv, ex);
        return inv.snapshot();
    }

    /** 客户端级入口：返回实际提交进展的 Promise，不把本地排队当作后端受理。 */
    respondToConfirmation(ref: string, answer: ConfirmationAnswer): Promise<ConfirmationSubmissionReceipt> {
        this.ensureOpen();
        const inv = this.invocations.get(ref);
        if (undefined === inv) {
            throw agentError('INVOCATION_NOT_FOUND', `invocation not found: ${ref}`);
        }
        const pending = new Deferred<ConfirmationSubmissionReceipt>();
        this.answer(inv, answer, pending);
        return pending.promise;
    }

    answer(inv: Invocation, answer: ConfirmationAnswer,
        pending?: Deferred<ConfirmationSubmissionReceipt>): AnswerReceipt {
        if (this.closed || inv !== this.active) {
            throw agentError('CLOSED', `invocation ${inv.ref} is closed or historical`);
        }
        if ('INTERRUPTED' === inv.observation || 'ENDED' === inv.observation) {
            throw inv.error ?? agentError('OBSERVATION_INTERRUPTED', 'query the task before answering again',
                { invocationRef: inv.ref });
        }
        const claimed = inv.desk.claim(answer);
        if (undefined === claimed) {
            pending?.resolve({ outcome: 'NO_LONGER_PENDING' });
            return { outcome: 'NO_LONGER_PENDING' };
        }
        const submission: PendingConfirmation = { ...claimed, receipt: pending };
        this.answers.push(submission);
        return this.drainAnswers(inv) === submission ? { outcome: 'SUBMITTED' } : { outcome: 'QUEUED' };
    }

    private finishConfirmation(answer: PendingConfirmation | undefined,
        outcome: ConfirmationSubmissionReceipt['outcome'], error?: AgentClientError): void {
        if (undefined === answer) {
            return;
        }
        const pending = answer.receipt;
        answer.receipt = undefined;
        if (this.inFlightConfirmation === answer) {
            this.inFlightConfirmation = undefined;
        }
        if (undefined !== error) {
            pending?.reject(error);
        } else {
            pending?.resolve(Object.freeze({ outcome }));
        }
    }

    /** 各结束路径共用回执收尾；确认表、事件顺序和活动名额仍由各路径决定。 */
    private clearAnswers(error?: AgentClientError): void {
        this.finishConfirmation(this.inFlightConfirmation, 'NO_LONGER_PENDING', error);
        for (const answer of this.answers) {
            this.finishConfirmation(answer, 'NO_LONGER_PENDING', error);
        }
        this.answers = [];
    }

    closeInvocation(inv: Invocation): void {
        if (inv !== this.active) {
            inv.clearListeners();
            return;
        }
        if (undefined !== inv.taskId) {
            for (const record of this.deps.ledger.stopTask(inv.taskId, this.deps.clock.now())) {
                inv.emit({ type: 'tool.execution', record });
            }
            this.deps.ledger.releaseResults(inv.taskId);
        }
        this.generation++;
        this.abort.abort();
        this.abort = new AbortController();
        this.deps.clock.clear(this.timer);
        this.timer = undefined;
        this.clearAnswers(agentError('CLOSED', 'invocation closed', { invocationRef: inv.ref }));
        if (undefined !== inv.pending) {
            inv.diagnostic('RESIDUAL_PENDING', `invocation closed with pending ${inv.pending.kind}`);
        }
        inv.desk.clearAll('CLOSED');
        inv.observe('CLOSED', inv.settled ? undefined : agentError('CLOSED', 'invocation closed',
            { invocationRef: inv.ref }));
        inv.settle();
        inv.clearTreeListeners();
        inv.task.outputs.callTree?.close();
        this.active = undefined;
        this.state = 'IDLE';
    }

    closeAll(): void {
        if (undefined !== this.active) {
            this.closeInvocation(this.active);
        }
        this.closed = true;
        for (const inv of this.invocations.values()) {
            inv.clearListeners();
        }
        this.deps.ledger.clear();
    }

    private ensureOpen(): void {
        if (this.closed) {
            throw agentError('CLOSED', 'client is closed');
        }
    }

    private createInvocation(init: NewInvocation): Invocation {
        if (this.invocations.has(init.ref)) {
            throw agentError('INVALID_ARGUMENT', `invocationId already used: ${init.ref}`);
        }
        let inv: Invocation | undefined;
        const full: InvocationInit = { ...init, maxOutputBytes: this.settings.limits.maxOutputBytesPerInvocation,
            conversationId: this.settings.conversationId, clock: this.deps.clock,
            onTimeoutClaim: (claimed) => this.onTimeoutClaim(inv as Invocation, claimed) };
        if (undefined !== this.settings.confirmationTimeoutMs) {
            full.confirmationTimeoutMs = this.settings.confirmationTimeoutMs;
        }
        inv = new Invocation(full);
        this.invocations.set(inv.ref, inv);
        return inv;
    }

    /** 在 active 切换到新调用之后调用；只释放最早的非活动句柄。 */
    private pruneHistory(): void {
        const max = this.settings.limits.maxHistoryInvocations;
        for (const [ref, inv] of this.invocations) {
            if (this.invocations.size <= max) {
                break;
            }
            if (inv !== this.active) {
                inv.clearListeners();
                this.invocations.delete(ref);
            }
        }
        this.deps.ledger.retainTasks(new Set([...this.invocations.values()]
            .flatMap(inv => undefined === inv.taskId ? [] : [inv.taskId])));
    }

    private async exchange(inv: Invocation, operation: OperationKind, call: RpcCall,
        streaming: boolean, onProgress?: () => void): Promise<Exchanged> {
        const gen = ++this.generation;
        this.state = 'IN_FLIGHT';
        const collector = new RoundCollector();
        const request = { call, operation, invocationRef: inv.ref, signal: this.abort.signal };
        const onResult = (result: unknown): void => {
            if (gen === this.generation) {
                const before = collector.businessFrames;
                this.applyResult(inv, result, collector);
                if (collector.businessFrames > before) {
                    onProgress?.();
                }
            }
        };
        let error: AgentClientError | undefined;
        try {
            if (streaming) {
                await this.deps.transport.stream(request, { onResult, onDiagnostic: (code, message) => {
                    if (gen === this.generation) {
                        inv.diagnostic(code, message);
                    }
                } });
            } else {
                onResult(await this.deps.transport.unary(request));
            }
        } catch (thrown) {
            error = isAgentClientError(thrown) ? withAttribution(thrown, inv.ref, operation)
                : agentError('PROTOCOL_ERROR', thrownMessage(thrown), { invocationRef: inv.ref, operation });
        }
        const stale = gen !== this.generation;
        if (!stale) {
            this.state = 'ROUND_END';
        }
        const exchanged: Exchanged = { ok: undefined === error, collector, stale };
        if (undefined !== error) {
            exchanged.error = error;
        }
        return exchanged;
    }

    /** 统一 GetTask 的有效性判断；错误归因与恢复策略仍由调用点决定。 */
    private async getTask(inv: Invocation): Promise<Exchanged> {
        const ex = await this.exchange(inv, 'GET_TASK', buildGet(inv.taskId as string), false);
        const frame = ex.collector.lastTaskFrame;
        ex.ok = ex.ok && undefined !== frame && undefined !== frame.state && 'UNKNOWN' !== frame.state
            && frame.taskId === inv.taskId;
        return ex;
    }

    private applyResult(inv: Invocation, result: unknown, collector: RoundCollector): void {
        const frame = parseFrame(result);
        if (undefined === frame) {
            inv.diagnostic('EMPTY_RESULT', 'response result is empty');
            return;
        }
        if (!this.bindTask(inv, frame)) {
            return;
        }
        if ('message' === frame.kind && undefined === frame.state) {
            frame.state = 'COMPLETED';
        }
        if ('artifact' === frame.kind && undefined !== frame.artifact) {
            inv.task.outputs.applyArtifact(inv, frame.artifact);
        } else if ('message' === frame.kind) {
            inv.accept();
            inv.taskState = 'COMPLETED';
            inv.task.outputs.applyMessage(inv, frame.text);
        } else {
            this.applyStatus(inv, frame);
        }
        collector.observe(frame);
    }

    private bindTask(inv: Invocation, frame: Frame): boolean {
        if (undefined === frame.taskId) {
            return true;
        }
        if (undefined === inv.taskId) {
            inv.taskId = frame.taskId;
            inv.accept();
            inv.task.outputs.callTree?.bindRoot(frame.taskId);
            if ('BLOCKING' === inv.mode) {
                inv.blockingStartedAt = this.deps.clock.now();
            }
            inv.emit({ type: 'accepted', taskId: frame.taskId });
            return true;
        }
        if (inv.taskId !== frame.taskId) {
            inv.diagnostic('TASK_ID_MISMATCH', `ignored frame of task ${frame.taskId}`, { expected: inv.taskId });
            return false;
        }
        inv.accept();
        return true;
    }

    private applyStatus(inv: Invocation, frame: Frame): void {
        if (undefined !== frame.state) {
            inv.taskState = frame.state;
            inv.rawTaskState = frame.rawState;
            inv.stale = false;
            inv.task.outputs.callTree?.updateRootState(frame.rawState ?? frame.state);
        }
        const retainedText = undefined !== frame.text && inv.task.outputs.retainStatusText(inv, frame.text);
        if (undefined !== frame.errorCode) {
            inv.failureCode = frame.errorCode;
        }
        if ('task' === frame.kind) {
            inv.task.outputs.applyTaskSnapshot(inv, frame.taskArtifacts);
        }
        if (undefined !== frame.state) {
            const body: { type: 'status'; taskState: typeof inv.taskState; message?: string } =
                { type: 'status', taskState: frame.state };
            if (retainedText) {
                body.message = frame.text;
            }
            inv.emit(body);
        }
    }

    private async runCreate(inv: Invocation): Promise<void> {
        inv.createAttempts++;
        inv.observe('ACTIVE');
        const ex = await this.exchange(inv, 'CREATE', inv.createCall as RpcCall, 'STREAMING' === inv.mode);
        if (ex.stale) {
            return;
        }
        if (undefined === inv.taskId && 0 === ex.collector.businessFrames) {
            this.onCreateFailure(inv, ex.error ?? agentError('PROTOCOL_ERROR', 'create returned no business frame',
                { retryable: true, invocationRef: inv.ref, operation: 'CREATE' }));
            return;
        }
        this.roundEnd(inv, ex, 'CREATE');
    }

    private onCreateFailure(inv: Invocation, error: AgentClientError): void {
        // 限流是对这一次尝试的明确拒绝。其余可重试失败可能是服务端已受理、响应却丢失。
        if (error.retryable && 'RATE_LIMITED' !== error.code) {
            inv.createOutcomeUnknown = true;
        }
        if (inv.createOutcomeUnknown) {
            inv.acceptance = 'UNKNOWN';
        }
        if (!error.retryable) {
            this.stop(inv, 'INTERRUPTED', error);
            return;
        }
        const canResend = inv.createAttempts <= this.settings.retry.maxConsecutiveFailures;
        if ('GATEWAY' === this.settings.endpointKind && canResend) {
            inv.diagnostic('CREATE_RESEND', `resending create with the same idempotency key: ${error.message}`,
                { attempt: inv.createAttempts });
            this.backoff(inv, delayForFailure(this.settings.retry, inv.createAttempts), () => this.runCreate(inv));
            return;
        }
        if ('RATE_LIMITED' === error.code) {
            this.stop(inv, 'ENDED', error);
            return;
        }
        inv.acceptance = 'UNKNOWN';
        this.stop(inv, 'ENDED', agentError('ACCEPTANCE_UNKNOWN',
            `create outcome unknown: ${error.message}`, { cause: error, invocationRef: inv.ref, operation: 'CREATE' }));
    }

    private roundEnd(inv: Invocation, ex: Exchanged, origin: Origin): void {
        this.dispatchRound(inv, ex, origin);
        if ('ASYNC' === inv.mode && undefined !== inv.taskId) {
            inv.settleResult();
        }
    }

    private dispatchRound(inv: Invocation, ex: Exchanged, origin: Origin): void {
        const collector = ex.collector;
        if (0 < collector.businessFrames && isTerminal(inv.taskState)) {
            this.completeTerminal(inv);
        } else if (collector.endsWithPending()) {
            this.handlePending(inv, collector);
        } else if ('AUTH_REQUIRED' === collector.lastState) {
            inv.diagnostic('AUTH_REQUIRED_UNSUPPORTED', 'task requires authentication; the SDK cannot continue it');
            this.idle(inv);
        } else {
            this.continueUnsettled(inv, ex, origin);
        }
    }

    private continueUnsettled(inv: Invocation, ex: Exchanged, origin: Origin): void {
        if (undefined === inv.taskId) {
            this.onCreateFailure(inv, ex.error ?? agentError('PROTOCOL_ERROR', 'response carried no task',
                { retryable: true, invocationRef: inv.ref }));
        } else if (undefined !== ex.error && !ex.error.retryable && !shouldReconcileSubscriptionFailure(ex.error)) {
            this.stop(inv, 'INTERRUPTED', ex.error);
        } else if ('ASYNC' === inv.mode) {
            this.idle(inv);
        } else if ('STREAMING' === inv.mode) {
            if ('RECOVERY' === origin) {
                this.recoverKnownStream(inv);
            } else {
                this.beginStreamRecovery(inv);
            }
        } else {
            this.schedulePoll(inv, this.settings.retry.initialDelayMs);
        }
    }

    private handlePending(inv: Invocation, collector: RoundCollector): void {
        const frame = collector.pendingFrame as Frame;
        if (1 < collector.pendingFrames) {
            inv.diagnostic('DUPLICATE_PENDING_FRAME', 'multiple INPUT_REQUIRED frames in one response; using the last');
        }
        const pending = classifyPending(frame, (d) => inv.diagnostic(d.code, d.message, d.detail));
        inv.blockingStartedAt = undefined;
        inv.consecutiveFailures = 0;
        inv.knownTaskRecoveries = 0;
        inv.stale = false;
        if ('mixed' === pending.kind) {
            inv.diagnostic('MIXED_PENDING_KINDS', 'client_tool mixed with user_input in one round');
            this.stop(inv, 'INTERRUPTED', agentError('MIXED_PENDING_KINDS',
                'client_tool mixed with user_input in one round', { invocationRef: inv.ref }));
        } else if ('invalid_confirmation' === pending.kind) {
            this.stop(inv, 'INTERRUPTED', agentError('INVALID_CONFIRMATION', 'no valid confirmation in this round',
                { invocationRef: inv.ref }));
        } else if ('client_tool' === pending.kind) {
            inv.pending = frozenCopy({ kind: 'client_tool', items: pending.items.map(toolView) });
            this.dropConfirmations(inv);
            const limit = this.settings.limits.maxToolRoundsPerTask;
            if (0 < limit) {
                if (inv.task.toolRounds >= limit) {
                    inv.diagnostic('TOOL_ROUND_LIMIT', `automatic client_tool rounds reached the Task limit ${limit}`);
                    this.stop(inv, 'ENDED', agentError('RESOURCE_LIMIT',
                        `automatic client_tool rounds reached the Task limit ${limit}`, { invocationRef: inv.ref }));
                    return;
                }
                inv.task.toolRounds++;
            }
            void this.runTools(inv, pending.items);
        } else if ('user_input' === pending.kind) {
            inv.pending = frozenCopy({ kind: 'user_input', items: pending.items });
            this.dropConfirmations(inv);
            this.awaitHost(inv);
            inv.emit({ type: 'input.required', items: inv.pending.items as readonly UserInputView[] });
            inv.settle();
        } else {
            inv.pending = { kind: 'confirmation', items: [] };
            const removed = inv.desk.openRound(pending.items);
            this.answers = this.answers.filter((answer) => {
                if (removed.includes(answer.toolCallId)) {
                    this.finishConfirmation(answer, 'NO_LONGER_PENDING');
                    return false;
                }
                return true;
            });
            this.awaitHost(inv);
            this.drainAnswers(inv);
        }
    }

    private dropConfirmations(inv: Invocation): void {
        inv.desk.openRound([]);
        this.clearAnswers();
    }

    private awaitHost(inv: Invocation): void {
        this.state = 'AWAITING_HOST';
        inv.observe('IDLE');
    }

    private idle(inv: Invocation): void {
        this.state = 'IDLE';
        inv.observe('IDLE');
    }

    private completeTerminal(inv: Invocation): void {
        if (undefined !== inv.taskId) {
            this.deps.ledger.releaseResults(inv.taskId);
        }
        inv.finalText = inv.task.outputs.rootOutput.currentText() ?? inv.lastStatusText;
        if ('FAILED' === inv.taskState) {
            inv.error = agentError('SERVER_ERROR', inv.lastStatusText ?? 'task failed',
                { serverCode: inv.failureCode ?? 'TASK_FAILED', invocationRef: inv.ref });
        }
        inv.pending = undefined;
        inv.stale = false;
        this.clearAnswers();
        inv.desk.clearAll('TERMINAL');
        inv.task.outputs.callTree?.close();
        inv.clearTreeListeners();
        inv.observe('IDLE');
        inv.emit({ type: 'terminal', snapshot: inv.snapshot() });
        inv.settle();
        this.active = undefined;
        this.state = 'IDLE';
    }

    private stop(inv: Invocation, observation: 'INTERRUPTED' | 'ENDED', error: AgentClientError): void {
        this.clearAnswers(error);
        inv.desk.clearAll('OBSERVATION_ENDED');
        if ('confirmation' === inv.pending?.kind) {
            inv.pending = undefined;
        }
        inv.stale = true;
        this.state = 'IDLE';
        inv.observe(observation, error);
        inv.settle();
        if (undefined === inv.taskId) {
            this.active = undefined;
        }
    }

    private backoff(inv: Invocation, delayMs: number, task: () => Promise<void> | void): void {
        this.state = 'BACKOFF';
        const gen = this.generation;
        this.timer = this.deps.clock.after(delayMs, () => {
            this.timer = undefined;
            if (gen === this.generation && this.active === inv) {
                void task();
            }
        });
    }

    private beginStreamRecovery(inv: Invocation): void {
        inv.observe('RECOVERING');
        inv.outputCompleteness = 'PARTIAL';
        inv.task.outputs.callTree?.markPartialRecovery();
        this.recoverKnownStream(inv);
    }

    private recoverKnownStream(inv: Invocation): void {
        inv.knownTaskRecoveries++;
        if (inv.knownTaskRecoveries > this.settings.retry.maxKnownTaskRecoveryAttempts) {
            this.stop(inv, 'ENDED', agentError('RECOVERY_EXHAUSTED', 'known task recovery attempts exhausted',
                { invocationRef: inv.ref }));
            return;
        }
        void this.subscribe(inv);
    }

    private async subscribe(inv: Invocation): Promise<void> {
        const ex = await this.exchange(inv, 'SUBSCRIBE', buildSubscribe(inv.taskId as string), true);
        if (ex.stale) {
            return;
        }
        const collector = ex.collector;
        if (0 < collector.businessFrames) {
            if (undefined !== collector.lastState && 'UNKNOWN' !== collector.lastState) {
                inv.consecutiveFailures = 0;
            }
            this.roundEnd(inv, ex, 'RECOVERY');
            return;
        }
        const error = ex.error ?? agentError('PROTOCOL_ERROR', 'subscription ended without frames',
            { retryable: true, invocationRef: inv.ref, operation: 'SUBSCRIBE' });
        if (shouldReconcileSubscriptionFailure(error)) {
            void this.reconcileByGet(inv);
        } else {
            this.onObservationFailure(inv, error);
        }
    }

    private async reconcileByGet(inv: Invocation): Promise<void> {
        const ex = await this.getTask(inv);
        if (ex.stale) {
            return;
        }
        if (!ex.ok) {
            this.onObservationFailure(inv, ex.error ?? invalidSnapshot(inv));
            return;
        }
        inv.consecutiveFailures = 0;
        if (isTerminal(inv.taskState) || ex.collector.endsWithPending()) {
            this.roundEnd(inv, ex, 'RECOVERY');
            return;
        }
        this.backoff(inv, delayForFailure(this.settings.retry, 1), () => this.recoverKnownStream(inv));
    }

    private onObservationFailure(inv: Invocation, error: AgentClientError): void {
        if (!error.retryable) {
            this.stop(inv, 'INTERRUPTED', error);
            return;
        }
        const streaming = 'STREAMING' === inv.mode;
        inv.consecutiveFailures++;
        if (inv.consecutiveFailures >= this.settings.retry.maxConsecutiveFailures) {
            const message = streaming ? 'observation recovery exhausted' : 'blocking observation failed';
            this.stop(inv, 'ENDED', agentError('RECOVERY_EXHAUSTED', `${message}: ${error.message}`,
                { cause: error, invocationRef: inv.ref }));
            return;
        }
        const delay = delayForFailure(this.settings.retry, inv.consecutiveFailures);
        if (streaming) {
            inv.observe('RECOVERING');
            this.backoff(inv, delay, () => this.recoverKnownStream(inv));
        } else {
            this.schedulePoll(inv, delay);
        }
    }

    private schedulePoll(inv: Invocation, delayMs: number): void {
        if (undefined === inv.blockingStartedAt) {
            inv.blockingStartedAt = this.deps.clock.now();
        }
        this.backoff(inv, delayMs, () => this.pollBlocking(inv));
    }

    private async pollBlocking(inv: Invocation): Promise<void> {
        const startedAt = inv.blockingStartedAt ?? this.deps.clock.now();
        if (this.deps.clock.now() - startedAt >= this.settings.blockingObservationMs) {
            this.stop(inv, 'ENDED', agentError('BLOCKING_WINDOW_ENDED', 'blocking observation window ended',
                { invocationRef: inv.ref }));
            return;
        }
        const ex = await this.getTask(inv);
        if (ex.stale) {
            return;
        }
        if (!ex.ok) {
            this.onObservationFailure(inv, ex.error ?? invalidSnapshot(inv));
            return;
        }
        inv.consecutiveFailures = 0;
        this.roundEnd(inv, ex, 'POLL');
    }

    private onQueried(inv: Invocation, ex: Exchanged): void {
        inv.stale = false;
        inv.consecutiveFailures = 0;
        if (isTerminal(inv.taskState)) {
            this.completeTerminal(inv);
        } else if (ex.collector.endsWithPending()) {
            this.handlePending(inv, ex.collector);
        } else {
            inv.pending = undefined;
            this.dropConfirmations(inv);
            this.idle(inv);
        }
    }

    private async runTools(inv: Invocation, items: readonly ToolRequest[]): Promise<void> {
        this.state = 'RUNNING_TOOLS';
        inv.observe('ACTIVE');
        const gen = this.generation;
        const taskId = inv.taskId as string;
        const isActive = (): boolean => gen === this.generation && this.active === inv;
        const ctx: BatchContext = {
            conversationId: this.settings.conversationId,
            invocationRef: inv.ref,
            taskId,
            attributes: inv.attributes,
            visibleNames: inv.toolView.names,
            isActive,
            signal: this.abort.signal,
            onRecord: (record) => inv.emit({ type: 'tool.execution', record }),
            onRequest: (request) => inv.emit({ type: 'tool.request', request: frozenCopy(toolView(request)) }),
            onResult: (result) => inv.emit({ type: 'tool.result', toolCallId: result.toolCallId, content: result.text }),
        };
        if (undefined !== inv.toolView.expiresAt) {
            ctx.exposureExpiresAt = inv.toolView.expiresAt;
        }
        const result = await this.deps.runner.runBatch(items, ctx);
        if ('STOPPED' === result.kind || !isActive()) {
            return;
        }
        const parts = targetedParts(result.results);
        const call = buildResume({ mode: inv.mode, messageId: `msg-${uuid()}`,
            conversationId: this.settings.conversationId, taskId, parts });
        void this.submit(inv, { kind: 'TOOL_RESULTS', call, ids: result.results.map(item => item.toolCallId), resent: false });
    }

    private async submit(inv: Invocation, sub: Submission): Promise<void> {
        if ('CONFIRMATION' === sub.kind) {
            inv.desk.markSubmitted(sub.confirmation.toolCallId);
        } else {
            inv.pending = undefined;
        }
        inv.observe('ACTIVE');
        const ex = await this.exchange(inv, sub.kind, sub.call, 'STREAMING' === inv.mode, () => {
            // 确认已有进展，但不释放 HTTP 名额，也不在流结束前处理待办。
            this.finishConfirmation(sub.confirmation, 'ACCEPTED');
        });
        if (ex.stale) {
            return;
        }
        if (0 === ex.collector.businessFrames) {
            this.onSubmissionFailure(inv, sub, ex.error ?? agentError('PROTOCOL_ERROR',
                'submission returned no business frame', { retryable: true, invocationRef: inv.ref,
                    operation: sub.kind }));
            return;
        }
        this.onSubmissionAccepted(inv, sub);
        this.roundEnd(inv, ex, 'SUBMISSION');
    }

    private onSubmissionAccepted(inv: Invocation, sub: Submission): void {
        if ('TOOL_RESULTS' === sub.kind) {
            this.deps.ledger.markDelivery(inv.taskId as string, sub.ids, 'SENT');
        } else if ('CONFIRMATION' === sub.kind) {
            this.finishConfirmation(sub.confirmation, 'ACCEPTED');
            inv.emit({ type: 'confirmation.resolved', confirmationRef: sub.confirmation.toolCallId,
                reason: 'SUBMITTED' });
        } else {
            return;
        }
    }

    private onSubmissionFailure(inv: Invocation, sub: Submission, error: AgentClientError): void {
        if ('CONTINUATION_REJECTED' === error.code) {
            this.finishConfirmation(sub.confirmation, 'NO_LONGER_PENDING', error);
            void this.afterRejection(inv, sub, error);
        } else if (error.retryable) {
            void this.verifySubmission(inv, sub, error);
        } else {
            this.finishConfirmation(sub.confirmation, 'NO_LONGER_PENDING', error);
            this.stop(inv, 'INTERRUPTED', error);
        }
    }

    private async verifySubmission(inv: Invocation, sub: Submission, cause: AgentClientError): Promise<void> {
        const taskId = inv.taskId as string;
        if ('TOOL_RESULTS' === sub.kind) {
            this.deps.ledger.markDelivery(taskId, sub.ids, 'UNKNOWN');
        }
        const ex = await this.getTask(inv);
        if (ex.stale) {
            return;
        }
        if (!ex.ok) {
            this.stop(inv, 'ENDED', agentError('SUBMISSION_UNKNOWN', `submission outcome unknown: ${cause.message}`,
                { cause: ex.error ?? cause, invocationRef: inv.ref, operation: sub.kind }));
            return;
        }
        inv.consecutiveFailures = 0;
        if (!this.stillPending(ex.collector, sub)) {
            this.onSubmissionAccepted(inv, sub);
            this.roundEnd(inv, ex, 'SUBMISSION');
        } else if ('TOOL_RESULTS' === sub.kind && !sub.resent) {
            void this.submit(inv, { ...sub, resent: true });
        } else if ('TOOL_RESULTS' === sub.kind) {
            this.stop(inv, 'ENDED', agentError('SUBMISSION_UNKNOWN', 'tool results still pending after resend',
                { cause, invocationRef: inv.ref, operation: sub.kind }));
        } else {
            this.finishConfirmation(sub.confirmation, 'NO_LONGER_PENDING', agentError('SUBMISSION_UNKNOWN',
                'confirmation is still pending after an uncertain submission',
                { cause, invocationRef: inv.ref, operation: sub.kind }));
            this.handlePending(inv, ex.collector);
        }
    }

    private stillPending(collector: RoundCollector, sub: Submission): boolean {
        if (!collector.endsWithPending()) {
            return false;
        }
        const ids = pendingIds(classifyPending(collector.pendingFrame as Frame, SILENT));
        return sub.ids.every((id) => ids.has(id));
    }

    private async afterRejection(inv: Invocation, sub: Submission, error: AgentClientError): Promise<void> {
        inv.diagnostic('CONTINUATION_REJECTED', error.message, { operation: sub.kind });
        const ex = await this.getTask(inv);
        if (ex.stale) {
            return;
        }
        if (!ex.ok) {
            this.stop(inv, 'INTERRUPTED', error);
            return;
        }
        if (ex.collector.endsWithPending()) {
            const pending = classifyPending(ex.collector.pendingFrame as Frame, SILENT);
            if ('client_tool' === pending.kind && pending.items.some((item) => sub.ids.includes(item.toolCallId))) {
                this.stop(inv, 'INTERRUPTED', error);
                return;
            }
        }
        this.roundEnd(inv, ex, 'SUBMISSION');
    }

    private onTimeoutClaim(inv: Invocation, claimed: ClaimedAnswer): void {
        if (inv !== this.active) {
            return;
        }
        this.answers.push(claimed);
        this.drainAnswers(inv);
    }

    private drainAnswers(inv: Invocation): PendingConfirmation | undefined {
        while ('AWAITING_HOST' === this.state && inv === this.active && 0 < this.answers.length) {
            const next = this.answers.shift() as PendingConfirmation;
            if (!inv.desk.isClaimed(next)) {
                this.finishConfirmation(next, 'NO_LONGER_PENDING');
                continue;
            }
            const prefix = 'TIMEOUT' === next.claimant ? 'confirm-timeout-' : 'confirm-';
            const call = buildResume({ mode: inv.mode, messageId: `${prefix}${uuid()}`,
                conversationId: this.settings.conversationId, taskId: inv.taskId as string,
                parts: confirmationParts(next.action, next.toolCallId, next.feedback) });
            // 出队后仍保留未结算回执；请求或对账期间关闭也必须能够拒绝它。
            this.inFlightConfirmation = next;
            void this.submit(inv, { kind: 'CONFIRMATION', call, ids: [next.toolCallId], resent: false,
                confirmation: next });
            return next;
        }
        return undefined;
    }
}

function invalidSnapshot(inv: Invocation): AgentClientError {
    return agentError('PROTOCOL_ERROR', 'GetTask returned no valid task snapshot',
        { retryable: true, serverCode: 'INVALID_TASK_SNAPSHOT', invocationRef: inv.ref, operation: 'GET_TASK' });
}

function toolView(item: ToolRequest): { toolCallId: string; toolName: string; arguments: unknown } {
    return { toolCallId: item.toolCallId, toolName: item.toolName, arguments: item.arguments };
}

function answerParts(items: readonly UserInputView[], answers: string | Readonly<Record<string, string>>):
    { parts: ReturnType<typeof targetedParts>; ids: string[] } {
    if (typeof answers === 'string') {
        if (1 !== items.length) {
            throw agentError('INVALID_ARGUMENT', `${items.length} input points are pending; answer each by pendingId`);
        }
        const id = items[0]?.pendingId;
        return undefined === id ? { parts: [{ text: answers }], ids: [''] }
            : { parts: targetedParts([{ toolCallId: id, text: answers }]), ids: [id] };
    }
    if (!isObject(answers)) {
        throw agentError('INVALID_ARGUMENT', 'answers must be a string or a record of pendingId to text');
    }
    const ids = items.map((item) => item.pendingId);
    if (ids.some((id) => undefined === id)) {
        throw agentError('INVALID_ARGUMENT', 'pending input has no pendingId; answer with a single string');
    }
    const keys = Object.keys(answers);
    const expected = new Set(ids as string[]);
    if (keys.length !== expected.size || keys.some((key) => !expected.has(key))
        || keys.some((key) => typeof answers[key] !== 'string')) {
        throw agentError('INVALID_ARGUMENT', `answers must cover exactly pendingIds [${[...expected].join(', ')}]`);
    }
    const targeted = (ids as string[]).map((id) => ({ toolCallId: id, text: answers[id] as string }));
    return { parts: targetedParts(targeted), ids: ids as string[] };
}
