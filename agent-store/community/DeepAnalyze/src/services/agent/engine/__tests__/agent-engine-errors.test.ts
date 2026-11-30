// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 联调对齐：错误码从 ENGINE_001~012 对齐为 Java DaErrorCodes 5 个码

import { describe, expect, it } from "vitest";
import {
  AGENT_ENGINE_ERROR_CODES,
  type AgentEngineErrorCode,
  AgentEngineError,
  createConnectionError,
  getAgentEngineErrorInfo,
  inferAgentEngineErrorCode,
  isAgentEngineErrorCode,
} from "../agent-engine-errors.js";

describe("AgentEngineError contract", () => {
  it("maps every Java-owned error code to the agreed HTTP status", () => {
    const expected: Record<AgentEngineErrorCode, number> = {
      [AGENT_ENGINE_ERROR_CODES.modelError]: 500,
      [AGENT_ENGINE_ERROR_CODES.modelUnreachable]: 500,
      [AGENT_ENGINE_ERROR_CODES.modelEndpointInvalid]: 500,
      [AGENT_ENGINE_ERROR_CODES.authFailed]: 500,
      [AGENT_ENGINE_ERROR_CODES.timeout]: 408,
      [AGENT_ENGINE_ERROR_CODES.toolError]: 500,
      [AGENT_ENGINE_ERROR_CODES.validation]: 400,
      [AGENT_ENGINE_ERROR_CODES.internal]: 500,
      [AGENT_ENGINE_ERROR_CODES.busy]: 503,
      [AGENT_ENGINE_ERROR_CODES.resumeConflict]: 409,
      [AGENT_ENGINE_ERROR_CODES.resumeInFlight]: 409,
      [AGENT_ENGINE_ERROR_CODES.taskNotResumable]: 409,
      [AGENT_ENGINE_ERROR_CODES.toolCallTargetRequired]: 409,
    };

    for (const [code, httpStatus] of Object.entries(expected)) {
      const error = new AgentEngineError(code as AgentEngineErrorCode, "engine detail");
      expect(error.httpStatus).toBe(httpStatus);
      expect(error.code).toBe(code);
    }
  });

  it("recognizes Java model diagnostic codes and preserves engine detail", () => {
    const cases = [
      {
        rawCode: "ENGINE_MODEL_UNREACHABLE",
        engineDetail: "model host connection refused",
        fallback: "The model is unreachable. Check the model service address, port, and network connectivity.",
      },
      {
        rawCode: "ENGINE_MODEL_ENDPOINT_INVALID",
        engineDetail: "configured model endpoint is invalid",
        fallback: "The model endpoint is invalid. Check the configured model base URL and API path.",
      },
      {
        rawCode: "ENGINE_AUTH_FAILED",
        engineDetail: "model provider rejected the API key",
        fallback: "Model authentication failed. Check the configured API key and provider permissions.",
      },
    ];

    for (const { rawCode, engineDetail, fallback } of cases) {
      expect(isAgentEngineErrorCode(rawCode)).toBe(true);
      const error = new AgentEngineError(rawCode as AgentEngineErrorCode, engineDetail);
      expect(error).toMatchObject({
        code: rawCode,
        httpStatus: 500,
        userMessage: engineDetail,
      });
      expect(getAgentEngineErrorInfo(error)).toEqual({
        code: rawCode,
        message: engineDetail,
        httpStatus: 500,
      });
      expect(new AgentEngineError(rawCode as AgentEngineErrorCode, "").userMessage).toBe(fallback);
    }
  });

  it("passes through messages for codes that require engine detail", () => {
    const passThroughCodes = [
      AGENT_ENGINE_ERROR_CODES.modelError,
      AGENT_ENGINE_ERROR_CODES.modelUnreachable,
      AGENT_ENGINE_ERROR_CODES.modelEndpointInvalid,
      AGENT_ENGINE_ERROR_CODES.authFailed,
      AGENT_ENGINE_ERROR_CODES.toolError,
      AGENT_ENGINE_ERROR_CODES.validation,
      AGENT_ENGINE_ERROR_CODES.busy,
      AGENT_ENGINE_ERROR_CODES.resumeConflict,
      AGENT_ENGINE_ERROR_CODES.resumeInFlight,
      AGENT_ENGINE_ERROR_CODES.taskNotResumable,
      AGENT_ENGINE_ERROR_CODES.toolCallTargetRequired,
    ];

    for (const code of passThroughCodes) {
      expect(new AgentEngineError(code, "provider 502").userMessage).toBe("provider 502");
    }
  });

  it("infers 502 and 503 without a Java code consistently", () => {
    expect(inferAgentEngineErrorCode(502)).toBe(AGENT_ENGINE_ERROR_CODES.internal);
    expect(inferAgentEngineErrorCode(503)).toBe(AGENT_ENGINE_ERROR_CODES.busy);
    expect(new AgentEngineError(AGENT_ENGINE_ERROR_CODES.busy, "queue saturated").userMessage)
      .toBe("queue saturated");
  });

  it("uses stable user messages for non-pass-through codes", () => {
    const error = new AgentEngineError(
      AGENT_ENGINE_ERROR_CODES.internal,
      "internal token count: 999999",
    );
    expect(error.userMessage).not.toContain("999999");
    expect(getAgentEngineErrorInfo(error)).toEqual({
      code: AGENT_ENGINE_ERROR_CODES.internal,
      message: error.userMessage,
      httpStatus: 500,
    });
  });

  it("normalizes connection failures to ENGINE_INTERNAL with HTTP 503 override", () => {
    const error = createConnectionError(new Error("ECONNREFUSED"));
    expect(error.code).toBe(AGENT_ENGINE_ERROR_CODES.internal);
    expect(error.httpStatus).toBe(503);
    expect(getAgentEngineErrorInfo(error).httpStatus).toBe(503);
  });

  it("keeps unknown local errors at HTTP 500 without inventing a code", () => {
    expect(getAgentEngineErrorInfo(new Error("local failure"))).toEqual({
      message: "local failure",
      httpStatus: 500,
    });
  });
});
