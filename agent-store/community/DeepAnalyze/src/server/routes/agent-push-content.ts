// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { AgentPushContentEvent } from "../../services/agent/types.js";

export interface PushedContentRecord {
  type: string;
  title: string;
  data?: string;
  dataLength?: number;
  format?: string;
  timestamp?: string;
  filePath?: string;
  fileName?: string;
  fileSize?: number;
  mimeType?: string;
  downloadUrl?: string;
  autoPushed?: boolean;
}

type PushSource = Record<string, unknown>;

export function pushedContentPairKey(push: Partial<PushedContentRecord>): string {
  return JSON.stringify([
    push.type || "text",
    push.title || "",
    push.data || "",
    push.fileName || "",
    push.downloadUrl || "",
  ]);
}

/** Pair only the adjacent tool-result/native representations emitted for one Java push. */
export class PushedContentPairer {
  private frame = -1;
  private pendingSynthetic = new Map<string, number[]>();
  private pendingNative = new Map<string, number[]>();

  beginFrame(): void {
    this.frame += 1;
    this.discardExpired(this.pendingSynthetic);
    this.discardExpired(this.pendingNative);
  }

  shouldEmitSynthetic(card: PushedContentRecord): boolean {
    const key = pushedContentPairKey(card);
    if (this.takePending(this.pendingNative, key)) { return false; }
    this.addPending(this.pendingSynthetic, key);
    return true;
  }

  shouldEmitNative(card: PushedContentRecord): boolean {
    const key = pushedContentPairKey(card);
    if (this.takePending(this.pendingSynthetic, key)) { return false; }
    this.addPending(this.pendingNative, key);
    return true;
  }

  private takePending(pending: Map<string, number[]>, key: string): boolean {
    const frames = pending.get(key);
    const index = frames?.indexOf(this.frame - 1) ?? -1;
    if (index < 0 || !frames) { return false; }
    frames.splice(index, 1);
    if (frames.length === 0) { pending.delete(key); }
    return true;
  }

  private addPending(pending: Map<string, number[]>, key: string): void {
    pending.set(key, [...(pending.get(key) ?? []), this.frame]);
  }

  private discardExpired(pending: Map<string, number[]>): void {
    for (const [key, frames] of pending) {
      const adjacent = frames.filter(frame => frame >= this.frame - 1);
      if (adjacent.length === 0) { pending.delete(key); }
      else { pending.set(key, adjacent); }
    }
  }
}

export function parseJsonRecord(value: unknown): Record<string, unknown> | null {
  if (typeof value === "object" && value !== null && !Array.isArray(value)) {
    return value as Record<string, unknown>;
  }
  if (typeof value !== "string" || !value.trim()) {
    return null;
  }
  try {
    const parsed = JSON.parse(value) as unknown;
    if (typeof parsed === "object" && parsed !== null && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
  } catch {
    // Non-object JSON strings keep the original tool-result behavior.
  }
  return null;
}

function optionalString(value: unknown): string | undefined {
  return value === undefined || value === null ? undefined : String(value);
}

function successfulPush(result: Record<string, unknown>): boolean {
  return result.pushed === true && result.error === undefined;
}

export function buildPushedContentCard(result: unknown): PushedContentRecord | null {
  const parsed = parseJsonRecord(result);
  if (!parsed || !successfulPush(parsed)) {
    return null;
  }

  const data = typeof parsed.data === "string" ? parsed.data : "";
  return {
    type: String(parsed.type || "text"),
    title: String(parsed.title || ""),
    data,
    dataLength: typeof parsed.dataLength === "number" ? parsed.dataLength : data.length,
    format: optionalString(parsed.format),
    timestamp: optionalString(parsed.timestamp),
    filePath: optionalString(parsed.filePath),
    ...downloadFields(parsed),
    ...(parsed.autoPushed === true ? { autoPushed: true } : {}),
  };
}

/**
 * 推送结果带下载地址时（引擎对以文件形式推送的内容会暂存一份供下载），卡片一并带上下载字段：
 * 同一次推送另有推送事件生成的文件卡，两张卡都按下载地址认，才能去重成一张。
 */
function downloadFields(parsed: Record<string, unknown>): Partial<PushedContentRecord> {
  if (typeof parsed.downloadUrl !== "string" || !parsed.downloadUrl) {
    return {};
  }
  return {
    fileName: optionalString(parsed.fileName),
    fileSize: typeof parsed.fileSize === "number" ? parsed.fileSize : undefined,
    mimeType: optionalString(parsed.mimeType),
    downloadUrl: parsed.downloadUrl,
  };
}

export function buildPushedFileCard(result: unknown): PushedContentRecord | null {
  const parsed = parseJsonRecord(result);
  if (!parsed || !successfulPush(parsed)) {
    return null;
  }

  return {
    type: "file",
    title: String(parsed.title || ""),
    fileName: String(parsed.fileName || ""),
    fileSize: typeof parsed.fileSize === "number" ? parsed.fileSize : 0,
    mimeType: String(parsed.mimeType || "application/octet-stream"),
    downloadUrl: String(parsed.downloadUrl || ""),
    timestamp: optionalString(parsed.timestamp),
    ...(parsed.autoPushed === true ? { autoPushed: true } : {}),
  };
}

export function buildPushedContentCardFromEvent(
  event: AgentPushContentEvent,
): PushedContentRecord | null {
  if (!event.push) {
    const directEvent = {
      ...event,
      pushed: true,
    };
    if (event.pushType === "file") {
      return buildPushedFileCard(directEvent);
    }
    return buildPushedContentCard({
      ...directEvent,
      type: event.pushType ?? "text",
    });
  }

  const metadata = event.push.metadata ?? {};
  return buildPushedContentCard({
    pushed: true,
    type: event.push.pushType,
    title: event.push.title,
    data: event.push.content,
    dataLength: event.push.content?.length,
    format: metadata.format,
    timestamp: event.push.timestamp,
    filePath: metadata.filePath,
    // 引擎把下载字段挂在 push.metadata 上（远程 Java 引擎的 push_content
    // 事件走的就是这个分支）；不透传的话 push_content 卡片没有 downloadUrl，
    // 前端 PushContentCard 渲染不出下载入口，重开会话重建的卡同样丢失。
    downloadUrl: metadata.downloadUrl ?? event.downloadUrl,
    fileName: metadata.fileName ?? event.fileName,
    fileSize: typeof metadata.fileSize === "number" ? metadata.fileSize : event.fileSize,
    mimeType: metadata.mimeType ?? event.mimeType,
    autoPushed: event.autoPushed,
  });
}
