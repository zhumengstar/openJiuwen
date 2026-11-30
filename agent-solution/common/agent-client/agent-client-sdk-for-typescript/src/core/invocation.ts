/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError, type AgentClientError } from '../api/errors.js';
import type {
    CallTreeSnapshot, InvocationHandle, InvocationMode, InvocationSnapshot, ObservationState, PendingView, TaskState,
} from '../api/types.js';
import { ConfirmationDesk, type DeskDeps } from '../confirmation/desk.js';
import { EventDispatcher, type EventBody } from '../events/dispatcher.js';
import { OutputAccumulator } from '../output/accumulator.js';
import type { Clock } from '../platform/clock.js';
import { assignDefined, frozenCopy } from '../platform/values.js';
import type { RpcCall } from '../protocol/encode.js';
import type { ToolView } from '../tools/exposure.js';
import { Deferred } from './deferred.js';

/** 同一 Task 的续接调用共享的状态；调用快照、等待器和订阅仍各自独立。 */
export interface TaskContext {
    outputs: OutputAccumulator;
    toolRounds: number;
}

/** 构造调用状态的参数。 */
export interface InvocationInit {
    ref: string;
    conversationId: string;
    mode: InvocationMode;
    idempotencyKey: string;
    agentId?: string;
    attributes: Readonly<Record<string, string>>;
    toolView: ToolView;
    relatedRef?: string;
    taskId?: string;
    task?: TaskContext;
    maxOutputBytes: number;
    clock: Clock;
    onTimeoutClaim: DeskDeps['onTimeoutClaim'];
    confirmationTimeoutMs?: number;
}

/** 一次调用的可变状态；只由 SessionLoop 修改。 */
export class Invocation {
    readonly ref: string;
    readonly conversationId: string;
    readonly mode: InvocationMode;
    readonly idempotencyKey: string;
    readonly agentId?: string;
    readonly attributes: Readonly<Record<string, string>>;
    readonly toolView: ToolView;
    readonly relatedRef?: string;
    readonly events: EventDispatcher;
    readonly desk: ConfirmationDesk;
    readonly task: TaskContext;
    private readonly resultDeferred = new Deferred<InvocationSnapshot>();
    readonly result = this.resultDeferred.promise;
    readonly accepted = new Deferred<InvocationHandle>();
    readonly completion = new Deferred<InvocationSnapshot>();

    taskId?: string;
    taskState: TaskState = 'SUBMITTED';
    rawTaskState?: string;
    acceptance: InvocationSnapshot['acceptance'] = 'PENDING';
    observation: ObservationState = 'ACTIVE';
    stale = false;
    updatedAt: number;
    pending?: PendingView;
    outputCompleteness: InvocationSnapshot['outputCompleteness'] = 'FULL_OBSERVED';
    finalText?: string;
    error?: AgentClientError;
    lastStatusText?: string;
    failureCode?: string;
    settled = false;
    createCall?: RpcCall;
    createAttempts = 0;
    /** 更早一次创建若已丢失响应，之后到来的明确拒绝不能把它改判成未受理。 */
    createOutcomeUnknown = false;
    consecutiveFailures = 0;
    knownTaskRecoveries = 0;
    blockingStartedAt?: number;

    private readonly clock: Clock;
    private readonly treeSubscriptions = new Set<() => void>();

    constructor(init: InvocationInit) {
        this.ref = init.ref;
        this.conversationId = init.conversationId;
        this.mode = init.mode;
        this.idempotencyKey = init.idempotencyKey;
        this.attributes = init.attributes;
        this.toolView = init.toolView;
        this.clock = init.clock;
        this.updatedAt = init.clock.now();
        if (undefined !== init.agentId) {
            this.agentId = init.agentId;
        }
        if (undefined !== init.relatedRef) {
            this.relatedRef = init.relatedRef;
        }
        if (undefined !== init.taskId) {
            this.taskId = init.taskId;
            this.acceptance = 'ACCEPTED';
        }
        this.events = new EventDispatcher(init.ref, () => init.clock.now());
        const deskDeps: DeskDeps = { clock: init.clock, emit: (body) => this.emit(body),
            onTimeoutClaim: init.onTimeoutClaim };
        if (undefined !== init.confirmationTimeoutMs) {
            deskDeps.timeoutMs = init.confirmationTimeoutMs;
        }
        this.desk = new ConfirmationDesk(deskDeps);
        this.task = init.task ?? { toolRounds: 0,
            outputs: new OutputAccumulator(init.mode, init.maxOutputBytes, () => init.clock.now(), (error) => this.emit({
                type: 'diagnostic', code: 'LISTENER_ERROR', message: String(error) })) };
    }

    emit(body: EventBody): void {
        this.updatedAt = this.clock.now();
        this.events.emit(body);
    }

    diagnostic(code: string, message: string, detail?: unknown): void {
        const body: EventBody = { type: 'diagnostic', code, message };
        if (undefined !== detail) {
            body.detail = detail;
        }
        this.emit(body);
    }

    observe(observation: ObservationState, error?: AgentClientError): void {
        if (undefined !== error) {
            this.error = error;
        }
        if (this.observation === observation && undefined === error) {
            return;
        }
        this.observation = observation;
        const body: EventBody = { type: 'observation', observation };
        if (undefined !== error) {
            body.error = error;
        }
        this.emit(body);
    }

    /** 兑现旧 result 入口；ASYNC 首轮受理仅结算这个 Promise。 */
    settleResult(): void {
        if (this.settled) {
            return;
        }
        this.settled = true;
        this.resultDeferred.resolve(this.snapshot());
    }

    /** 收到本次调用的业务响应；重复进展不改写受理回执。 */
    accept(): void {
        this.acceptance = 'ACCEPTED';
        this.accepted.resolve(Object.freeze({ invocationRef: this.ref, conversationId: this.conversationId,
            ...(undefined === this.taskId ? {} : { diagnosticTaskRef: this.taskId }) }));
    }

    /** 结算独立 completion，并保留旧 result 契约。 */
    settle(): void {
        this.settleResult();
        if ('CLOSED' === this.observation || 'INTERRUPTED' === this.observation || 'ENDED' === this.observation) {
            const error = 'CLOSED' === this.observation
                ? agentError('CLOSED', 'invocation observation closed', { invocationRef: this.ref })
                : this.error ?? agentError('OBSERVATION_INTERRUPTED', 'invocation observation interrupted',
                    { invocationRef: this.ref });
            this.accepted.reject(error);
            this.completion.reject(error);
        } else {
            this.completion.resolve(this.snapshot());
        }
    }

    /** 订阅共享调用树，但把退订资格归属于当前句柄。 */
    subscribeTree(listener: (tree: CallTreeSnapshot) => void): () => void {
        let active = true;
        let detach = (): void => undefined;
        const stop = (): void => {
            active = false;
            this.treeSubscriptions.delete(stop);
            detach();
        };
        this.treeSubscriptions.add(stop);
        detach = this.task.outputs.callTree?.subscribe((tree) => {
            if (active) {
                listener(tree);
            }
        }) ?? (() => undefined);
        // subscribe 可能同步进入回调，回调里会关掉当前句柄。
        if (!active) {
            detach();
        }
        return stop;
    }

    /** 只清理当前句柄的树订阅，不关闭续接调用共享的 reducer。 */
    clearTreeListeners(): void {
        for (const stop of this.treeSubscriptions) {
            stop();
        }
    }

    /** 释放当前句柄的所有监听器。 */
    clearListeners(): void {
        this.events.clear();
        this.clearTreeListeners();
    }

    snapshot(): InvocationSnapshot {
        const snapshot: InvocationSnapshot = {
            conversationId: this.conversationId,
            invocationRef: this.ref,
            mode: this.mode,
            taskState: this.taskState,
            acceptance: this.acceptance,
            observation: this.observation,
            stale: this.stale,
            updatedAt: this.updatedAt,
            outputCompleteness: this.outputCompleteness,
            callTreeAvailability: this.callTreeAvailability(),
        };
        assignDefined(snapshot, 'relatedInvocationRef', this.relatedRef);
        assignDefined(snapshot, 'taskId', this.taskId);
        assignDefined(snapshot, 'rawTaskState', this.rawTaskState);
        assignDefined(snapshot, 'pending', this.pendingView());
        assignDefined(snapshot, 'finalText', this.finalText);
        const frozen = frozenCopy(snapshot);
        if (undefined !== this.error) {
            return Object.freeze({ ...frozen, error: this.error });
        }
        return frozen;
    }

    private pendingView(): PendingView | undefined {
        if ('confirmation' === this.pending?.kind) {
            return { kind: 'confirmation', items: this.desk.views() };
        }
        return this.pending;
    }

    private callTreeAvailability(): InvocationSnapshot['callTreeAvailability'] {
        if ('STREAMING' !== this.mode) {
            return 'UNAVAILABLE_FOR_MODE';
        }
        return undefined === this.taskId ? 'PENDING_TASK' : 'AVAILABLE';
    }
}
