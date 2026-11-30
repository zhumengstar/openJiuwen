/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

export { createAgentClient } from './api/client.js';
export { createAgUiAdapter } from './ag-ui/adapter.js';
export type { AgUiAdapter, AgUiAdapterOptions, AgUiEvent, AgUiInvocationRequest, AgUiListener } from './ag-ui/types.js';
export { isAgentClientError } from './api/errors.js';
export type { AgentClientError, ErrorCategory, ErrorCode } from './api/errors.js';
export type {
    AgentClient, AgentClientOptions, AnswerReceipt, ApprovalProvider, ArtifactSnapshot, CallTreeDiagnostic,
    CallTreeNode, CallTreeSnapshot, ClientEvent, ConfirmAction, ConfirmationAnswer, ConfirmationResponse,
    ConfirmationSubmissionReceipt, ConfirmationView,
    ContinueInputRequest, CredentialProvider, EndpointKind, InvocationCall, InvocationHandle, InvocationMode, InvocationRequest,
    InvocationSnapshot, LocalToolDescriptor, LocalToolHandler, LocalToolRegistry, LocalToolResult, NodeKey, ObservationState,
    OperationKind, PartSnapshot, PendingView, PolicyGuard, ProducerKey, RawExchange, ResourceLimits, TaskState,
    ToolErrorCode, ToolExecutionContext, ToolExecutionRecord, ToolExposurePolicy, ToolOutputChange, ToolOutputView, ToolRequestView,
    UserInputView,
} from './api/types.js';
