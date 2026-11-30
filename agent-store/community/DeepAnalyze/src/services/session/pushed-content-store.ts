// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { createHash, randomBytes } from "node:crypto";
import {
  closeSync,
  fsyncSync,
  linkSync,
  lstatSync,
  mkdirSync,
  openSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { extname, join } from "node:path";
import { logWarn } from "../../utils/logger.js";
import { getSessionOutputDir } from "./session-paths.js";

export interface MaterializablePushedContent {
  type: string;
  title: string;
  data?: string;
  dataLength?: number;
  fileName?: string;
  fileSize?: number;
  mimeType?: string;
  downloadUrl?: string;
}

const TEXT_MIME_TYPES = new Set([
  "application/json",
  "application/ld+json",
  "application/xml",
  "application/javascript",
  "application/x-javascript",
  "application/csv",
  "application/yaml",
  "application/x-yaml",
]);
const TEXT_TYPES = new Set(["text", "markdown", "json", "html", "csv", "xml", "yaml"]);
const TEXT_EXTENSIONS = new Set([
  ".txt", ".md", ".markdown", ".json", ".jsonl", ".csv", ".tsv",
  ".html", ".htm", ".xml", ".yaml", ".yml", ".js", ".ts", ".css", ".log",
]);
const WINDOWS_RESERVED_NAME = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i;

function truncateUtf8Bytes(value: string, maximum: number): string {
  if (Buffer.byteLength(value, "utf8") <= maximum) { return value; }
  let result = "";
  let bytes = 0;
  for (const character of value) {
    const size = Buffer.byteLength(character, "utf8");
    if (bytes + size > maximum) { break; }
    result += character;
    bytes += size;
  }
  return result;
}

/** Keep a single, portable file name; never trust a remote path as a local path. */
export function sanitizePushedContentFileName(value: string): string {
  let name = value
    .replace(/[/\\]/g, "_")
    .replace(/[<>:"|?*\x00-\x1f\x7f]/g, "_")
    .trim()
    .replace(/[. ]+$/g, "");
  if (!name || name === "." || name === "..") { name = "pushed-content.txt"; }
  if (WINDOWS_RESERVED_NAME.test(name)) { name = `_${name}`; }

  const rawExtension = extname(name);
  const extension = truncateUtf8Bytes(rawExtension, 32);
  const stem = name.slice(0, name.length - rawExtension.length);
  const safeStem = truncateUtf8Bytes(stem, 160 - Buffer.byteLength(extension, "utf8"));
  return `${safeStem}${extension}` || "pushed-content.txt";
}

function nameFromDownloadUrl(downloadUrl: string): string {
  const withoutQuery = downloadUrl.split(/[?#]/, 1)[0];
  const segment = withoutQuery.slice(withoutQuery.lastIndexOf("/") + 1);
  try { return decodeURIComponent(segment); } catch { return segment; }
}

function isTextCard(card: MaterializablePushedContent): boolean {
  if (typeof card.data !== "string" || !card.data || !card.downloadUrl || card.data.includes("\0")) {
    return false;
  }
  const mimeType = card.mimeType?.split(";", 1)[0].trim().toLowerCase();
  if (mimeType) {
    return mimeType.startsWith("text/") || TEXT_MIME_TYPES.has(mimeType) || mimeType.endsWith("+json") || mimeType.endsWith("+xml");
  }
  if (TEXT_TYPES.has(card.type.toLowerCase())) { return true; }
  const name = card.fileName || nameFromDownloadUrl(card.downloadUrl);
  return TEXT_EXTENSIONS.has(extname(name).toLowerCase());
}

function withoutDownload<T extends MaterializablePushedContent>(card: T): T {
  const next = { ...card };
  delete next.downloadUrl;
  delete next.fileSize;
  return next;
}

function hasSameContents(filePath: string, expected: Buffer): boolean {
  try {
    return lstatSync(filePath).isFile() && readFileSync(filePath).equals(expected);
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") { return false; }
    throw error;
  }
}

function nameWithHash(name: string, digest: string, length: number): string {
  const extension = extname(name);
  return `${name.slice(0, name.length - extension.length)}.${digest.slice(0, length)}${extension}`;
}

/** Publish through a same-directory hard link, which is atomic and never replaces a winner. */
function publishWithoutOverwrite(outputDir: string, safeName: string, contents: Buffer): string {
  const digest = createHash("sha256").update(contents).digest("hex");
  const candidates = [safeName, nameWithHash(safeName, digest, 12), nameWithHash(safeName, digest, 64)];

  for (const candidate of candidates) {
    const target = join(outputDir, candidate);
    if (hasSameContents(target, contents)) { return candidate; }

    const temporary = join(outputDir, `.${candidate}.${process.pid}.${randomBytes(8).toString("hex")}.tmp`);
    let descriptor: number | undefined;
    try {
      descriptor = openSync(temporary, "wx", 0o600);
      writeFileSync(descriptor, contents);
      fsyncSync(descriptor);
      closeSync(descriptor);
      descriptor = undefined;
      try {
        linkSync(temporary, target);
        return candidate;
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code !== "EEXIST") { throw error; }
        if (hasSameContents(target, contents)) { return candidate; }
        // Another content won this name. Retry with the next hash variant.
      }
    } finally {
      if (descriptor !== undefined) { closeSync(descriptor); }
      rmSync(temporary, { force: true });
    }
  }
  throw new Error(`Unable to allocate a unique output name for ${safeName}`);
}

/**
 * Remote Java returns the complete text in push_content, but its download URL
 * refers to storage owned by Java. Materialize that text in this TS session
 * before exposing a download card to the browser.
 */
export function materializePushedContentCard<T extends MaterializablePushedContent>(
  card: T,
  sessionId: string | undefined,
  dataDir: string,
): T {
  if (!isTextCard(card)) { return card; }
  if (!sessionId || !/^[A-Za-z0-9_-]+$/.test(sessionId)) {
    logWarn(`[Session] Refusing to materialize push_content "${card.title}": invalid session ID`);
    return withoutDownload(card);
  }
  if (card.dataLength !== undefined && (!Number.isFinite(card.dataLength) || card.dataLength !== card.data!.length)) {
    logWarn(`[Session] Refusing truncated push_content "${card.title}": dataLength does not match data`);
    return withoutDownload(card);
  }

  try {
    const contents = Buffer.from(card.data!, "utf8");
    const outputDir = getSessionOutputDir(dataDir, sessionId);
    mkdirSync(outputDir, { recursive: true });
    const requestedName = card.fileName || nameFromDownloadUrl(card.downloadUrl!);
    const fileName = publishWithoutOverwrite(outputDir, sanitizePushedContentFileName(requestedName), contents);
    return {
      ...card,
      fileName,
      fileSize: contents.byteLength,
      downloadUrl: `/api/sessions/${sessionId}/output/${encodeURIComponent(fileName)}`,
    };
  } catch (error) {
    logWarn(`[Session] Failed to materialize push_content "${card.title}":`, error instanceof Error ? error.message : String(error));
    return withoutDownload(card);
  }
}
