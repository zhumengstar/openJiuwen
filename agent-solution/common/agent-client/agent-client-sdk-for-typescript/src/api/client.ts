/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { EventBody } from '../events/dispatcher.js';
import { Invocation } from '../core/invocation.js';
import { SessionLoop } from '../core/session-loop.js';
import type { Clock } from '../platform/clock.js';
import { systemClock } from '../platform/clock.js';
import { uuid } from '../platform/ids.js';
import { isObject } from '../platform/values.js';
import { buildCreate } from '../protocol/encode.js';
import { computeToolView, effectivePolicy, validatePolicy } from '../tools/exposure.js';
import { ToolLedger } from '../tools/ledger.js';
import { ToolRegistry } from '../tools/registry.js';
import { ToolRunner } from '../tools/tool-runner.js';
import { ControlledTransport } from '../transport/controlled-transport.js';
import { resolveConfig, type ResolvedConfig } from './config.js';
import { agentError } from './errors.js';
import type {
    AgentClient, AgentClientOptions, AnswerReceipt, ConfirmationAnswer, ConfirmationResponse,
    ConfirmationSubmissionReceipt, ContinueInputRequest, InvocationCall,
    InvocationRequest, InvocationSnapshot, LocalToolDescriptor, LocalToolHandler, ToolExecutionRecord,
    LocalToolRegistry, ToolExposurePolicy,
} from './types.js';

/** 内部扩展参数（测试注入时钟）。 */
interface InternalOptions extends AgentClientOptions {
    clock?: Clock;
}

const MODES = new Set(['BLOCKING', 'STREAMING', 'ASYNC']);
const ACTIONS = new Set(['allow', 'reject', 'cancel']);

function optionalText(value: unknown, label: string): string | undefined {
    if (undefined === value) {
        return undefined;
    }
    if (typeof value !== 'string' || '' === value.trim()) {
        throw agentError('INVALID_ARGUMENT', `${label} must be a non-empty string`);
    }
    return value;
}

function attributesOf(request: InvocationRequest): Record<string, string> {
    const attributes: Record<string, string> = {};
    const traceId = optionalText(request.traceId, 'traceId');
    const correlationId = optionalText(request.correlationId, 'correlationId');
    if (undefined !== traceId) {
        attributes.traceId = traceId;
    }
    if (undefined !== correlationId) {
        attributes.correlationId = correlationId;
    }
    if (undefined === request.attributes) {
        return attributes;
    }
    if (!isObject(request.attributes)) {
        throw agentError('INVALID_ARGUMENT', 'attributes must be a record of strings');
    }
    for (const [key, value] of Object.entries(request.attributes)) {
        if (typeof value !== 'string') {
            throw agentError('INVALID_ARGUMENT', `attributes.${key} must be a string`);
        }
        if (!(key in attributes)) {
            attributes[key] = value;
        }
    }
    return attributes;
}

function checkInvocation(request: InvocationRequest, config: ResolvedConfig): void {
    if (!isObject(request) || !MODES.has(request.mode)) {
        throw agentError('INVALID_ARGUMENT', 'mode must be BLOCKING, STREAMING or ASYNC');
    }
    if (typeof request.input !== 'string' || '' === request.input.trim()) {
        throw agentError('INVALID_ARGUMENT', 'input must be a non-empty string');
    }
    const agentId = optionalText(request.agentId, 'agentId');
    if ('GATEWAY' === config.endpointKind && undefined === agentId) {
        throw agentError('INVALID_ARGUMENT', 'agentId is required for GATEWAY endpoints');
    }
    validatePolicy(request.toolExposure, 'toolExposure');
}

function checkAnswer(answer: ConfirmationAnswer): void {
    if (!isObject(answer) || typeof answer.confirmationRef !== 'string' || !Number.isInteger(answer.round)
        || !ACTIONS.has(answer.action)) {
        throw agentError('INVALID_ARGUMENT', 'answer needs confirmationRef, integer round and allow/reject/cancel');
    }
    if (undefined !== answer.feedback && typeof answer.feedback !== 'string') {
        throw agentError('INVALID_ARGUMENT', 'answer.feedback must be a string');
    }
}

/**
 * 创建 Agent 客户端；一个实例绑定一个 conversationId。
 *
 * @param options 参数
 * @returns 客户端
 */
export function createAgentClient(options: AgentClientOptions): AgentClient {
    const config = resolveConfig(options);
    return new DefaultAgentClient(config, options as InternalOptions);
}

class DefaultAgentClient implements AgentClient {
    readonly conversationId: string;
    private readonly registry = new ToolRegistry();
    private readonly ledger = new ToolLedger();
    private readonly loop: SessionLoop;
    private readonly clock: Clock;
    private sessionExposure?: ToolExposurePolicy;
    private readonly toolFacade: LocalToolRegistry = Object.freeze({
        register: (descriptor: LocalToolDescriptor, handler: LocalToolHandler) => this.registerTool(descriptor, handler),
        unregister: (toolId: string) => this.unregisterTool(toolId),
    });

    constructor(private readonly config: ResolvedConfig, options: InternalOptions) {
        this.conversationId = config.conversationId;
        const clock = options.clock ?? systemClock;
        this.clock = clock;
        const transport = new ControlledTransport({ url: config.url, conversationId: config.conversationId,
            fetchImpl: config.fetchImpl, credentials: options.credentials, unaryMs: config.unaryMs,
            sseIdleMs: config.sseIdleMs, maxFrameBytes: config.limits.maxFrameBytes,
            rawObserver: options.rawObserver, clock });
        const runner = new ToolRunner({ registry: this.registry, ledger: this.ledger, clock,
            policyGuard: options.governance?.policyGuard, approvalProvider: options.governance?.approvalProvider,
            maxToolRecordsPerTask: config.limits.maxToolRecordsPerTask,
            maxToolResultBytes: config.limits.maxToolResultBytes,
            maxToolResultBytesPerTask: config.limits.maxToolResultBytesPerTask });
        const settings = { conversationId: config.conversationId, endpointKind: config.endpointKind,
            retry: config.retry, blockingObservationMs: config.blockingObservationMs, limits: config.limits,
            confirmationTimeoutMs: config.confirmationTimeoutMs };
        this.loop = new SessionLoop(settings, { transport, clock, ledger: this.ledger, runner });
    }

    invoke(request: InvocationRequest): InvocationCall {
        this.ensureOpen();
        checkInvocation(request, this.config);
        const ref = optionalText(request.invocationId, 'invocationId') ?? `inv-${uuid()}`;
        const idempotencyKey = optionalText(request.idempotencyKey, 'idempotencyKey') ?? ref;
        const agentId = 'GATEWAY' === this.config.endpointKind ? request.agentId : undefined;
        const attributes = Object.freeze(attributesOf(request));
        const policy = effectivePolicy(this.sessionExposure, request.toolExposure);
        const expired = undefined !== policy.expiresAt && this.clock.now() >= policy.expiresAt;
        const toolView = computeToolView(expired ? { ...policy, isExposed: () => false } : policy, this.registry.list());
        const createCall = buildCreate({ mode: request.mode, messageId: idempotencyKey,
            conversationId: this.conversationId, input: request.input, agentId, clientTools: toolView.tools,
            attributes });
        const inv = this.loop.startInvocation({ ref, idempotencyKey, mode: request.mode, agentId, attributes,
            toolView }, createCall);
        return this.handle(inv);
    }

    continueInput(request: ContinueInputRequest): InvocationCall {
        this.ensureOpen();
        if (!isObject(request) || typeof request.relatedInvocationRef !== 'string') {
            throw agentError('INVALID_ARGUMENT', 'relatedInvocationRef must be a string');
        }
        const ref = optionalText(request.invocationId, 'invocationId') ?? `inv-${uuid()}`;
        const idempotencyKey = optionalText(request.idempotencyKey, 'idempotencyKey') ?? ref;
        const hasInput = 'input' in request;
        if (hasInput === ('answers' in request) || (hasInput && typeof request.input !== 'string')) {
            throw agentError('INVALID_ARGUMENT', 'provide exactly one of input (string) or answers');
        }
        const answers = hasInput ? request.input : request.answers;
        const inv = this.loop.startContinuation(request.relatedInvocationRef, answers as
            string | Readonly<Record<string, string>>,
            { ref, idempotencyKey });
        return this.handle(inv);
    }

    getInvocation(invocationRef: string): Promise<InvocationSnapshot> {
        return this.loop.query(invocationRef);
    }

    respondToConfirmation(response: ConfirmationResponse): Promise<ConfirmationSubmissionReceipt> {
        try {
            this.ensureOpen();
            checkAnswer(response);
            const ref = optionalText(response.invocationRef, 'invocationRef');
            if (undefined === ref) {
                throw agentError('INVALID_ARGUMENT', 'invocationRef is required');
            }
            return this.loop.respondToConfirmation(ref, response);
        } catch (thrown) {
            return Promise.reject(thrown);
        }
    }

    registerTool(descriptor: LocalToolDescriptor, handler: LocalToolHandler): void {
        this.ensureOpen();
        this.registry.register(descriptor, handler);
    }

    unregisterTool(toolId: string): boolean {
        this.ensureOpen();
        return this.registry.unregister(toolId);
    }

    tools(): LocalToolRegistry {
        this.ensureOpen();
        return this.toolFacade;
    }

    exposeInConversation(conversationId: string, policy: ToolExposurePolicy | undefined): void {
        this.ensureOpen();
        if (conversationId !== this.conversationId) {
            throw agentError('INVALID_ARGUMENT', 'conversationId must match this client instance');
        }
        this.setToolExposure(policy);
    }

    setToolExposure(policy: ToolExposurePolicy | undefined): void {
        this.ensureOpen();
        validatePolicy(policy, 'policy');
        this.sessionExposure = undefined === policy ? undefined : Object.freeze({ ...policy }) as ToolExposurePolicy;
    }

    toolRecords(invocationRef?: string): readonly ToolExecutionRecord[] {
        return this.ledger.records(invocationRef);
    }

    close(): void {
        if (this.loop.isClosed()) {
            return;
        }
        this.loop.closeAll();
        this.registry.clear();
        this.sessionExposure = undefined;
    }

    private ensureOpen(): void {
        if (this.loop.isClosed()) {
            throw agentError('CLOSED', 'client is closed');
        }
    }

    private handle(inv: Invocation): InvocationCall {
        const loop = this.loop;
        return Object.freeze({
            invocationRef: inv.ref,
            conversationId: inv.conversationId,
            result: inv.result,
            accepted: () => inv.accepted.promise,
            completion: () => inv.completion.promise,
            snapshot: () => inv.snapshot(),
            events: (listener: Parameters<InvocationCall['events']>[0]) => {
                if (typeof listener !== 'function') {
                    throw agentError('INVALID_ARGUMENT', 'listener must be a function');
                }
                return inv.events.subscribe(listener, initialEvents(inv));
            },
            callTree: (listener: Parameters<InvocationCall['callTree']>[0]) => {
                if (typeof listener !== 'function') {
                    throw agentError('INVALID_ARGUMENT', 'listener must be a function');
                }
                return inv.subscribeTree(listener);
            },
            answerConfirmation: (answer: ConfirmationAnswer): Promise<AnswerReceipt> => {
                try {
                    checkAnswer(answer);
                    return Promise.resolve(loop.answer(inv, answer));
                } catch (thrown) {
                    return Promise.reject(thrown);
                }
            },
            close: () => loop.closeInvocation(inv),
        });
    }
}

function initialEvents(inv: Invocation): EventBody[] {
    const events: EventBody[] = [{ type: 'snapshot', snapshot: inv.snapshot() }];
    for (const confirmation of inv.desk.openViews()) {
        events.push({ type: 'confirmation.required', confirmation });
    }
    return events;
}
