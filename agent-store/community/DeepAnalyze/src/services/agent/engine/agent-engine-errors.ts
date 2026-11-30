// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 联调对齐：错误码从 ENGINE_001~012 对齐为 Java 侧 DaErrorCodes；Java API v2.0 补充 ENGINE_BUSY

/**
 * Error contract shared by the TS backend and the Java AgentEngine service.
 *
 * The Java side owns the ENGINE_xxx values (see DaErrorCodes.java). TS only
 * normalizes those values into its HTTP/SSE response handling; it must not
 * invent replacement codes.
 *
 * Java-side error codes (DaErrorCodes):
 *   ENGINE_MODEL_ERROR  — model call failed (connection refused, auth, 5xx)
 *   ENGINE_TIMEOUT       — timeout (model/tool/total; phase split TBD in core)
 *   ENGINE_TOOL_ERROR   — tool execution failed
 *   ENGINE_VALIDATION   — input validation failed
 *   ENGINE_INTERNAL     — catch-all: unclassified internal error
 *   ENGINE_BUSY         — engine saturated
 */
export const AGENT_ENGINE_ERROR_CODES = {
  modelError: "ENGINE_MODEL_ERROR",
  modelUnreachable: "ENGINE_MODEL_UNREACHABLE",
  modelEndpointInvalid: "ENGINE_MODEL_ENDPOINT_INVALID",
  authFailed: "ENGINE_AUTH_FAILED",
  timeout: "ENGINE_TIMEOUT",
  toolError: "ENGINE_TOOL_ERROR",
  validation: "ENGINE_VALIDATION",
  internal: "ENGINE_INTERNAL",
  busy: "ENGINE_BUSY",
  resumeConflict: "ENGINE_RESUME_CONFLICT",
  resumeInFlight: "ENGINE_RESUME_IN_FLIGHT",
  taskNotResumable: "ENGINE_TASK_NOT_RESUMABLE",
  toolCallTargetRequired: "ENGINE_TOOL_CALL_TARGET_REQUIRED",
} as const;

export type AgentEngineErrorCode =
  (typeof AGENT_ENGINE_ERROR_CODES)[keyof typeof AGENT_ENGINE_ERROR_CODES];

export type AgentEngineHttpStatusCode =
  | 400
  | 401
  | 403
  | 404
  | 408
  | 409
  | 413
  | 500
  | 503;

interface AgentEngineErrorDefinition {
  httpStatus: AgentEngineHttpStatusCode;
  userMessage: string;
  /** When true, the engine's detailed error message is forwarded verbatim. */
  passThroughMessage: boolean;
}

const ERROR_DEFINITIONS: Record<AgentEngineErrorCode, AgentEngineErrorDefinition> = {
  [AGENT_ENGINE_ERROR_CODES.modelError]: {
    httpStatus: 500,
    userMessage: "Model call failed.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.modelUnreachable]: {
    httpStatus: 500,
    userMessage: "The model is unreachable. Check the model service address, port, and network connectivity.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.modelEndpointInvalid]: {
    httpStatus: 500,
    userMessage: "The model endpoint is invalid. Check the configured model base URL and API path.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.authFailed]: {
    httpStatus: 500,
    userMessage: "Model authentication failed. Check the configured API key and provider permissions.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.timeout]: {
    httpStatus: 408,
    userMessage: "Agent task timed out.",
    passThroughMessage: false,
  },
  [AGENT_ENGINE_ERROR_CODES.toolError]: {
    httpStatus: 500,
    userMessage: "Tool execution failed.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.validation]: {
    httpStatus: 400,
    userMessage: "Validation error.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.internal]: {
    httpStatus: 500,
    userMessage: "Agent engine internal error.",
    passThroughMessage: false,
  },
  [AGENT_ENGINE_ERROR_CODES.busy]: {
    httpStatus: 503,
    userMessage: "Agent engine is busy.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.resumeConflict]: {
    httpStatus: 409,
    userMessage: "The resume request conflicts with an earlier request.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.resumeInFlight]: {
    httpStatus: 409,
    userMessage: "Another resume request is already in flight.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.taskNotResumable]: {
    httpStatus: 409,
    userMessage: "The task is not resumable.",
    passThroughMessage: true,
  },
  [AGENT_ENGINE_ERROR_CODES.toolCallTargetRequired]: {
    httpStatus: 409,
    userMessage: "A toolCallId is required to select the pending confirmation.",
    passThroughMessage: true,
  },
};

export function isAgentEngineErrorCode(value: unknown): value is AgentEngineErrorCode {
  return typeof value === "string" && value in ERROR_DEFINITIONS;
}

/**
 * Infer a contract code when the Java response omits its error-code field.
 *
 * Maps Java HTTP status codes to the closest matching ENGINE_xxx code.
 * Java's DaCompatController returns:
 *   400 (DaCompatValidationException), 404 (DaTaskNotFoundException),
 *   500 (internal), 503 (DaDataPlaneUnavailable / DaServerBusy),
 *   401 (DaServiceAuthFilter when auth.enabled=true)
 */
export function inferAgentEngineErrorCode(httpStatus: number): AgentEngineErrorCode | undefined {
  if (httpStatus === 400 || httpStatus === 404 || httpStatus === 409 || httpStatus === 413) {
    return AGENT_ENGINE_ERROR_CODES.validation;
  }
  if (httpStatus === 408) {
    return AGENT_ENGINE_ERROR_CODES.timeout;
  }
  if (httpStatus === 401 || httpStatus === 403) {
    return AGENT_ENGINE_ERROR_CODES.internal;
  }
  if (httpStatus === 500) {
    return AGENT_ENGINE_ERROR_CODES.internal;
  }
  if (httpStatus === 502) {
    return AGENT_ENGINE_ERROR_CODES.internal;
  }
  if (httpStatus === 503) {
    return AGENT_ENGINE_ERROR_CODES.busy;
  }
  return undefined;
}

export class AgentEngineError extends Error {
  readonly code?: AgentEngineErrorCode;
  readonly engineCode?: string;
  readonly engineMessage: string;
  readonly httpStatus: AgentEngineHttpStatusCode;
  readonly userMessage: string;
  readonly responseStatus?: number;

  constructor(
    code: AgentEngineErrorCode | undefined,
    engineMessage: string,
    options?: {
      context?: string;
      responseStatus?: number;
      /** Preserve a Java domain code without widening the shared ENGINE_* contract. */
      engineCode?: string;
      /** Override the httpStatus derived from the error-code definition. */
      httpStatusOverride?: AgentEngineHttpStatusCode;
    },
  ) {
    super(options?.context ? `${options.context}: ${engineMessage}` : engineMessage);
    this.name = "AgentEngineError";
    this.code = code;
    this.engineCode = options?.engineCode;
    this.engineMessage = engineMessage;
    this.responseStatus = options?.responseStatus;

    const definition = code ? ERROR_DEFINITIONS[code] : undefined;
    this.httpStatus = options?.httpStatusOverride ?? definition?.httpStatus ?? 500;
    this.userMessage =
      definition?.passThroughMessage && engineMessage
        ? engineMessage
        : definition?.userMessage ?? engineMessage;
  }
}

export interface AgentEngineErrorInfo {
  code?: AgentEngineErrorCode;
  engineCode?: string;
  message: string;
  httpStatus: AgentEngineHttpStatusCode;
}

export function getAgentEngineErrorInfo(error: unknown): AgentEngineErrorInfo {
  if (error instanceof AgentEngineError) {
    return {
      ...(error.code ? { code: error.code } : {}),
      ...(error.engineCode ? { engineCode: error.engineCode } : {}),
      message: error.userMessage,
      httpStatus: error.httpStatus,
    };
  }

  const message = error instanceof Error ? error.message : String(error);
  return { message, httpStatus: 500 };
}

export function createConnectionError(cause: unknown): AgentEngineError {
  const message = cause instanceof Error ? cause.message : String(cause);
  return new AgentEngineError(
    AGENT_ENGINE_ERROR_CODES.internal,
    message,
    { context: "AgentEngine connection failed", httpStatusOverride: 503 },
  );
}
