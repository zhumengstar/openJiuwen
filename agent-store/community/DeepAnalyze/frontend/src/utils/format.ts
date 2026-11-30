// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

/**
 * Format a byte count to a human-readable file size string.
 * Examples: 0 → "0 B", 1024 → "1 KB", 1536000 → "1.46 MB"
 */
export function formatFileSize(bytes: number): string {
  if (bytes <= 0) { return "0 B"; }
  const units = ["B", "KB", "MB", "GB", "TB"];
  const i = Math.floor(Math.log(bytes) / Math.log(1024));
  const size = bytes / Math.pow(1024, i);
  return `${size.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
}

/**
 * Format an ISO date string to a localized display string.
 * "2026-04-10T15:30:00.000Z" → "2026-04-10 15:30"
 */
export function formatDate(iso: string): string {
  const d = new Date(iso);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

/**
 * Format a duration in milliseconds to a human-readable string.
 * 90000 → "1m 30s", 3661000 → "1h 1m 1s"
 */
export function formatDuration(ms: number): string {
  if (ms < 1000) { return `${ms}ms`; }
  const s = Math.floor(ms / 1000);
  const m = Math.floor(s / 60);
  const h = Math.floor(m / 60);
  if (h > 0) { return `${h}h ${m % 60}m ${s % 60}s`; }
  if (m > 0) { return `${m}m ${s % 60}s`; }
  return `${s}s`;
}

/**
 * Truncate a string to maxLength, adding "..." if truncated.
 */
export function truncate(str: string, maxLength: number): string {
  if (str.length <= maxLength) { return str; }
  return str.slice(0, maxLength - 3) + "...";
}
