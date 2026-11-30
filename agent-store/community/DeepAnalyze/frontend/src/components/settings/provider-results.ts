// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0

import type { ProviderRuntimeActivation, ProviderTestResult } from "../../types/index.js";

export function providerActivationError(result: ProviderRuntimeActivation): string | null {
  const legacyReload = result.engineReload;
  const legacyFailed = legacyReload?.attempted && !legacyReload.success;
  const activationPending = result.applied === false ||
    (result.activation !== undefined && result.activation !== "applied");
  if (!legacyFailed && !activationPending) { return null; }

  const reason = result.reason ?? legacyReload?.reason;
  return `配置已保存，但执行引擎尚未应用新配置${reason ? `: ${reason}` : "。"}`;
}

export function formatProviderTestResult(result: ProviderTestResult): {
  success: boolean;
  warning?: boolean;
  message: string;
} {
  if (!result.success) {
    return { success: false, message: result.error ?? "连接失败" };
  }
  if (result.warning) {
    return {
      success: true,
      warning: true,
      message: `端点可连接，但目标模型未验证：${result.warning}`,
    };
  }
  const actualCallVerified = result.verification === "chat_completion" || result.verification === "messages";
  if (!actualCallVerified || !result.testedModel) {
    return {
      success: true,
      warning: true,
      message: "端点可连接，但当前模型未完成实际调用验证，不能确认配置可用。",
    };
  }
  return {
    success: true,
    message: `连接成功，当前模型 "${result.testedModel}" 调用验证通过`,
  };
}
