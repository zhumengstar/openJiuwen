/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { AgentClientError } from './errors.js';

export type EndpointKind = 'GATEWAY' | 'RUNTIME';

/** SDK 发起后端请求的操作类别，用于凭证回调与错误归因。 */
export type OperationKind =
    'CREATE' | 'CONTINUE_INPUT' | 'TOOL_RESULTS' | 'CONFIRMATION' | 'GET_TASK' | 'SUBSCRIBE';

/** 每个请求调用一次；返回 token（SDK 拼为 "Bearer <token>"），返回 undefined 表示不带 Authorization。 */
export type CredentialProvider = (ctx: { operation: OperationKind }) =>
    string | undefined | PromiseLike<string | undefined>;

/** 资源上限，字节数按 UTF-8 计算。 */
export interface ResourceLimits {
    /** 单个 SSE 帧 / JSON 响应上限，默认 1 MiB。 */
    maxFrameBytes: number;
    /** 累积输出上限，默认 8 MiB；同一 Task 的 continueInput 继承已用预算和不完整标记。 */
    maxOutputBytesPerInvocation: number;
    /** 每个 Task 的工具执行记录上限，默认 1024。 */
    maxToolRecordsPerTask: number;
    /** 同一 Task 自动处理 client_tool 批次的上限；默认 0 不限制，续接不重置。 */
    maxToolRoundsPerTask: number;
    /** 单个工具 result / resultRef 序列化上限，默认 1 MiB。超限结构化拒绝，不截断。 */
    maxToolResultBytes: number;
    /** 同一 Task 保留的工具 result / resultRef 累计上限，默认 8 MiB。续接不重置。 */
    maxToolResultBytesPerTask: number;
    /** 保留的历史调用句柄数，默认 64。 */
    maxHistoryInvocations: number;
}

/** 原始报文观察回调收到的一次交换；请求头中的 Authorization 不会出现在这里。 */
export interface RawExchange {
    conversationId: string;
    invocationRef?: string;
    operation: OperationKind;
    method: string;
    url: string;
    requestBody: string;
    /** 'response' 为一次完整响应体；'sse' 为一个 SSE 事件的 data；'error' 为网络层失败。 */
    phase: 'response' | 'sse' | 'error';
    httpStatus?: number;
    contentType?: string;
    body?: string;
    errorMessage?: string;
    at: number;
}

export interface AgentClientOptions {
    endpoint: {
        kind: EndpointKind;
        /** 绝对 http(s) URL；不以 /a2a 结尾时自动补齐。 */
        url: string;
    };
    /** 必填，非空；实例生命周期内不变。 */
    conversationId: string;
    credentials?: CredentialProvider;
    governance?: {
        /** 未配置：全部允许。 */
        policyGuard?: PolicyGuard;
        /** 未配置：视为批准。 */
        approvalProvider?: ApprovalProvider;
    };
    /** 默认 globalThis.fetch。 */
    fetch?: typeof globalThis.fetch;
    timeouts?: {
        /** 默认 60000。 */
        unaryMs?: number;
        /** 默认 120000。 */
        sseIdleMs?: number;
        /** 默认 600000。 */
        blockingObservationMs?: number;
    };
    retry?: {
        /** 默认 200。 */
        initialDelayMs?: number;
        /** 默认 800。 */
        maxDelayMs?: number;
        /** 默认 2。 */
        multiplier?: number;
        /** 默认 0，取值 [0,1)。 */
        jitter?: number;
        /** 默认 3，>= 1。 */
        maxConsecutiveFailures?: number;
        /** 默认 6，>= 1。 */
        maxKnownTaskRecoveryAttempts?: number;
    };
    /** timeoutMs 默认 undefined，表示关闭确认超时。 */
    confirmation?: { timeoutMs?: number };
    limits?: Partial<ResourceLimits>;
    rawObserver?: (exchange: RawExchange) => void;
}

export type InvocationMode = 'BLOCKING' | 'STREAMING' | 'ASYNC';

export interface InvocationRequest {
    mode: InvocationMode;
    /** 非空文本。 */
    input: string;
    /** GATEWAY 必填；RUNTIME 忽略且不上 wire。 */
    agentId?: string;
    /** 默认 'inv-' + uuid。 */
    invocationId?: string;
    /** 默认等于 invocationId；作为 message.messageId。 */
    idempotencyKey?: string;
    traceId?: string;
    correlationId?: string;
    attributes?: Readonly<Record<string, string>>;
    /** 调用级工具暴露；undefined 表示未配置。 */
    toolExposure?: ToolExposurePolicy;
}

export type ContinueInputRequest = {
    relatedInvocationRef: string;
    invocationId?: string;
    idempotencyKey?: string;
} & (
    /** 单个等待点可传字符串；多个时按 pendingId 全部给出。 */
    | { answers: string | Readonly<Record<string, string>>; input?: never }
    /** Java 风格单等待点入口，与 answers 互斥。 */
    | { input: string; answers?: never }
);

/** 对应 Java Handle；Task 引用仅用于诊断，后续操作仍使用 invocationRef。 */
export interface InvocationHandle {
    invocationRef: string;
    conversationId: string;
    diagnosticTaskRef?: string;
}

export type TaskState = 'SUBMITTED' | 'WORKING' | 'INPUT_REQUIRED' | 'AUTH_REQUIRED'
    | 'COMPLETED' | 'FAILED' | 'CANCELED' | 'REJECTED' | 'UNKNOWN';

export type ObservationState = 'ACTIVE' | 'RECOVERING' | 'IDLE' | 'ENDED' | 'INTERRUPTED' | 'CLOSED';

/** 调用快照（只读副本）。 */
export interface InvocationSnapshot {
    conversationId: string;
    invocationRef: string;
    relatedInvocationRef?: string;
    mode: InvocationMode;
    /** 只读诊断用。 */
    taskId?: string;
    taskState: TaskState;
    /** 未识别的 wire 状态原值。 */
    rawTaskState?: string;
    acceptance: 'PENDING' | 'ACCEPTED' | 'UNKNOWN';
    observation: ObservationState;
    /** 最后状态可能过时。 */
    stale: boolean;
    /** epoch ms。 */
    updatedAt: number;
    pending?: PendingView;
    outputCompleteness: 'FULL_OBSERVED' | 'PARTIAL';
    /** 根节点输出文本（终态时为最终输出）。 */
    finalText?: string;
    callTreeAvailability: 'PENDING_TASK' | 'AVAILABLE' | 'UNAVAILABLE_FOR_MODE';
    error?: AgentClientError;
}

export type PendingView =
    | { kind: 'client_tool'; items: readonly ToolRequestView[] }
    | { kind: 'user_input'; items: readonly UserInputView[] }
    | { kind: 'confirmation'; items: readonly ConfirmationView[] };

/** 服务端请求执行的本地工具。 */
export interface ToolRequestView {
    toolCallId: string;
    toolName: string;
    arguments: unknown;
}

/** 用户输入等待点；缺 toolCallId 时无 pendingId，只允许单等待点。 */
export interface UserInputView {
    pendingId?: string;
    prompt?: string;
    context?: unknown;
}

interface EventBase {
    invocationRef: string;
    seq: number;
    at: number;
}

export interface ProducerKey {
    agentId?: string;
    taskId?: string;
}

/** 远端工具输出归集结果。 */
export interface ToolOutputView {
    producer?: ProducerKey;
    toolCallId: string;
    toolName?: string;
    /** 参数文本按到达顺序拼接，不解析半成品。 */
    argumentsText: string;
    /** END / RESULT 后若参数文本是合法 JSON 则给出解析结果。 */
    arguments?: unknown;
    phase: 'STARTED' | 'ARGUMENTS' | 'ENDED' | 'COMPLETED' | 'FAILED';
    /** 结果片段按到达顺序保存。 */
    outputs: readonly unknown[];
    result?: unknown;
    error?: string;
    source: 'A2A_OUTPUT_SCHEMA' | 'OPENAI_TOOL_CALL';
}

/** 工具输出的本次追加；offset 为变更前长度，消费方不匹配时应使用完整 view 对账。 */
export interface ToolOutputChange {
    /** JS 字符串长度，与 argumentsText.length 同口径。 */
    argumentsOffset: number;
    argumentsDelta: string;
    outputsOffset: number;
    outputs: readonly unknown[];
}

export type ClientEvent = EventBase & (
    | { type: 'snapshot'; snapshot: InvocationSnapshot }
    | { type: 'accepted'; taskId?: string }
    | { type: 'status'; taskState: TaskState; message?: string; producer?: ProducerKey }
    | {
        type: 'output'; producer?: ProducerKey; artifactId?: string; index?: number;
        text?: string; data?: unknown; append: boolean; lastChunk: boolean;
    }
    | { type: 'tool.output'; view: ToolOutputView; change?: ToolOutputChange }
    | { type: 'tool.execution'; record: ToolExecutionRecord }
    | { type: 'tool.request'; request: ToolRequestView }
    /** 完整、已校验的本地工具回填 JSON；不是 resultSummary。 */
    | { type: 'tool.result'; toolCallId: string; content: string }
    | { type: 'agent.delegation'; source: ProducerKey; target: ProducerKey; intent?: string }
    /** 查询恢复得到的根输出快照，不是新的文本增量。 */
    | { type: 'output.snapshot'; text?: string }
    | { type: 'input.required'; items: readonly UserInputView[] }
    | { type: 'confirmation.required'; confirmation: ConfirmationView }
    | { type: 'confirmation.timeout'; confirmationRef: string; autoRejected: boolean }
    | {
        type: 'confirmation.resolved'; confirmationRef: string;
        reason: 'SUBMITTED' | 'NO_LONGER_PENDING' | 'TERMINAL' | 'CLOSED' | 'OBSERVATION_ENDED';
    }
    | { type: 'observation'; observation: ObservationState; error?: AgentClientError }
    | { type: 'terminal'; snapshot: InvocationSnapshot }
    | { type: 'diagnostic'; code: string; message: string; detail?: unknown }
);

export interface LocalToolDescriptor {
    /** 上 wire 的工具名，也是执行匹配键。 */
    toolId: string;
    kind: 'OBSERVATION' | 'ACTION';
    displayName?: string;
    description?: string;
    /** 默认 { type: 'object' }。 */
    inputSchema?: Readonly<Record<string, unknown>>;
    required?: readonly string[];
    /** 默认 30000；0 表示不限时。 */
    timeoutMs?: number;
    /** 默认 kind === 'ACTION'。 */
    requiresApproval?: boolean;
}

/** 本地工具 handler，可同步或异步。 */
export type LocalToolHandler = (
    args: Readonly<Record<string, unknown>>,
    ctx: ToolExecutionContext,
) => LocalToolResult | PromiseLike<LocalToolResult>;

export interface ToolExecutionContext {
    conversationId: string;
    invocationRef: string;
    toolCallId: string;
    toolId: string;
    /** 超时或关闭时 abort；协作式。 */
    signal: AbortSignal;
    attributes: Readonly<Record<string, string>>;
    /** 待办中的 deadlineMs 原样透传；SDK 不据此计时。 */
    serverDeadlineMs?: number;
}

export type LocalToolResult =
    | { result: unknown }
    | { resultRef: string };

/** 工具暴露策略；expiresAt 为 epoch ms。 */
export type ToolExposurePolicy =
    | { type: 'none' }
    | { type: 'all'; expiresAt?: number }
    | { type: 'allow'; toolIds: readonly string[]; expiresAt?: number }
    | { type: 'allExcept'; toolIds: readonly string[]; expiresAt?: number };

export interface ToolExecutionRecord {
    invocationRef: string;
    toolCallId: string;
    toolName: string;
    status: 'PENDING' | 'APPROVING' | 'RUNNING' | 'OK' | 'ERROR' | 'REJECTED' | 'TIMEOUT';
    errorCode?: ToolErrorCode;
    message?: string;
    approval?: 'NOT_REQUIRED' | 'APPROVED' | 'REJECTED';
    /** 截断到 256 字符。 */
    resultSummary?: string;
    delivery: 'NOT_SENT' | 'SENT' | 'UNKNOWN' | 'STOPPED';
    startedAt?: number;
    settledAt?: number;
    /** 超时后 handler 才结束时记录。 */
    lateCompletion?: 'OK' | 'ERROR';
}

/** 工具错误码；policyGuard 可给自定义码。 */
export type ToolErrorCode =
    | 'tool_not_declared' | 'context_expired' | 'tool_not_found' | 'invalid_tool_arguments'
    | 'permission_denied' | 'rejected' | 'timeout' | 'tool_execution_error' | 'resource_limit'
    | (string & {});

/** 权限回调（同步）。 */
export type PolicyGuard = (req: ToolRequestView, descriptor: LocalToolDescriptor, ctx: ToolExecutionContext)
    => { allowed: true } | { allowed: false; errorCode?: string; reason?: string };

/** 审批回调（异步，不计入工具超时）。 */
export type ApprovalProvider = (req: ToolRequestView, descriptor: LocalToolDescriptor, ctx: ToolExecutionContext)
    => PromiseLike<{ approved: boolean; reason?: string }>;

export type ConfirmAction = 'allow' | 'reject' | 'cancel';

/** 护栏确认。 */
export interface ConfirmationView {
    /** 等于 toolCallId。 */
    confirmationRef: string;
    /** 本地回答机会序号，从 1 开始，重开时 +1。 */
    round: number;
    toolCallId: string;
    toolName: string;
    commandSummary: string;
    matchedRules: readonly { id: string; source?: string; raw?: string }[];
    fileGuardHits: readonly { path: string; match?: string; raw?: string }[];
    /** 原样透出。 */
    decision: string;
    risk: 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL' | 'UNKNOWN';
    rawRisk?: string;
    allowedActions: readonly ConfirmAction[];
    openedAt: number;
    /** 启用超时时给出。 */
    deadline?: number;
}

export interface ConfirmationAnswer {
    confirmationRef: string;
    round: number;
    action: ConfirmAction;
    feedback?: string;
}

/** 客户端级确认提交请求，round 仍必填以防止旧 UI 回答新一轮确认。 */
export interface ConfirmationResponse extends ConfirmationAnswer {
    invocationRef: string;
}

/** ACCEPTED 表示已收到续发进展或查询对账确认；不表示 allow 已生效或 Task 已完成。 */
export interface ConfirmationSubmissionReceipt {
    outcome: 'ACCEPTED' | 'NO_LONGER_PENDING';
}

/** 本地入队回执。SUBMITTED / QUEUED 只表示回答已收下，不表示服务端已受理。 */
export interface AnswerReceipt {
    outcome: 'SUBMITTED' | 'QUEUED' | 'SUBMIT_FAILED' | 'NO_LONGER_PENDING';
    error?: AgentClientError;
}

export interface NodeKey {
    agentId?: string;
    taskId: string;
}

export type PartSnapshot =
    | { kind: 'text'; text: string }
    | { kind: 'data'; data: unknown };

export interface ArtifactSnapshot {
    artifactId: string;
    parts: readonly PartSnapshot[];
    complete: boolean;
    firstSeenOrder: number;
}

export interface CallTreeNode {
    key: NodeKey;
    delegationIntent?: string;
    state?: string;
    artifacts: readonly ArtifactSnapshot[];
    children: readonly CallTreeNode[];
}

export interface CallTreeDiagnostic {
    code: string;
    message: string;
    artifactId?: string;
}

/** 调用树快照，字段与 Java CallTreeSnapshot 对应。 */
export interface CallTreeSnapshot {
    root: CallTreeNode;
    revision: number;
    completeness: 'LIVE' | 'PARTIAL' | 'DEGRADED';
    speakingPhase: 'ROOT_SPEAKING' | 'DESCENDANT_SPEAKING' | 'WAITING_DESCENDANTS' | 'UNKNOWN';
    currentSpeaker?: NodeKey;
    activeSpeakers: readonly NodeKey[];
    lastObservedSpeaker?: NodeKey;
    observedAt: number;
    diagnostics: readonly CallTreeDiagnostic[];
}

/** Java 风格工具注册表入口，与客户端直接注册共享状态。 */
export interface LocalToolRegistry {
    register(descriptor: LocalToolDescriptor, handler: LocalToolHandler): void;
    unregister(toolId: string): boolean;
}

/** Agent 客户端；一个实例绑定一个 conversationId。 */
export interface AgentClient {
    readonly conversationId: string;
    invoke(request: InvocationRequest): InvocationCall;
    continueInput(request: ContinueInputRequest): InvocationCall;
    getInvocation(invocationRef: string): Promise<InvocationSnapshot>;
    /** 等待确认续发的后端进展；提交失败、不明或关闭时 reject。 */
    respondToConfirmation(response: ConfirmationResponse): Promise<ConfirmationSubmissionReceipt>;
    registerTool(descriptor: LocalToolDescriptor, handler: LocalToolHandler): void;
    unregisterTool(toolId: string): boolean;
    /** Java 风格工具注册入口，与 registerTool/unregisterTool 使用同一注册表。 */
    tools(): LocalToolRegistry;
    /** 会话级；undefined 表示未配置。 */
    setToolExposure(policy: ToolExposurePolicy | undefined): void;
    /** conversationId 必须等于本实例绑定会话；不创建新会话。 */
    exposeInConversation(conversationId: string, policy: ToolExposurePolicy | undefined): void;
    toolRecords(invocationRef?: string): readonly ToolExecutionRecord[];
    close(): void;
}

export interface InvocationCall {
    readonly invocationRef: string;
    readonly conversationId: string;
    /** 原有按模式结算的快照 Promise，始终 resolve。 */
    readonly result: Promise<InvocationSnapshot>;
    /** 首次收到服务端业务响应时返回受理句柄；受理前失败或关闭时 reject。 */
    accepted(): Promise<InvocationHandle>;
    /** 终态或用户输入交接时 resolve；观察结束/中断/关闭时 reject。ASYNC 不自动轮询。 */
    completion(): Promise<InvocationSnapshot>;
    snapshot(): InvocationSnapshot;
    /** 返回退订函数。 */
    events(listener: (event: ClientEvent) => void): () => void;
    callTree(listener: (tree: CallTreeSnapshot) => void): () => void;
    answerConfirmation(answer: ConfirmationAnswer): Promise<AnswerReceipt>;
    close(): void;
}
