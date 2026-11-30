// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：日志输出统一收口到 logger

/**
 * Whisper client – thin convenience wrapper around SubprocessManager
 * for communicating with the Python Whisper ASR service.
 *
 * Usage:
 *   const mgr = new SubprocessManager();
 *   await startWhisper(baseDir, mgr);
 *   const result = await transcribeWithWhisper(mgr, "/path/to/audio.wav");
 *   await mgr.stopAll();
 */

import { SubprocessManager } from "./manager.js";
import { logInfo, logWarn } from '../utils/logger.js';


// ---------------------------------------------------------------------------
// Types
// ---------------------------------------------------------------------------

export interface WhisperTranscriptionResult {
  text: string;
  language?: string;
}

export interface WhisperOptions {
  /** Language hint (e.g. "zh"). null / undefined = auto-detect. */
  language?: string | null;
  /** Whisper model size: tiny | base | small | medium | large. Default: base */
  model_size?: string;
}

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

/**
 * Start the Whisper Python subprocess.
 *
 * @param baseDir  Project root directory (whisper-service/ is expected
 *                 to live directly under this directory).
 * @param mgr      SubprocessManager instance.
 */
export async function startWhisper(baseDir: string, mgr: SubprocessManager): Promise<void> {
  const separator = baseDir.endsWith("/") ? "" : "/";
  const servicePath = `${baseDir}${separator}whisper-service`;

  await mgr.start("whisper", ["python3", "main.py"], servicePath);
}

/**
 * Send an audio file to the Whisper subprocess for transcription.
 *
 * @param mgr      SubprocessManager with a running "whisper" process.
 * @param filePath Absolute path to the audio file to transcribe.
 * @param options  Optional transcription options (language, model_size).
 * @returns        Transcription result with text and detected language.
 * @throws         Error if the Python service returns a non-ok status.
 */
export async function transcribeWithWhisper(
  mgr: SubprocessManager,
  filePath: string,
  options?: WhisperOptions,
): Promise<WhisperTranscriptionResult> {
  const result = await mgr.send("whisper", {
    file_path: filePath,
    language: options?.language ?? null,
    model_size: options?.model_size ?? "base",
  });

  if (result.status === "error") {
    throw new Error(result.error ?? "Unknown Whisper error");
  }

  return result.data as WhisperTranscriptionResult;
}

// ---------------------------------------------------------------------------
// Shared singleton manager for the Whisper subprocess.
// ---------------------------------------------------------------------------

let _sharedMgr: SubprocessManager | null = null;
let _sharedMgrStarting = false;
let _whisperAvailable: boolean | null = null;

/**
 * Get the shared Whisper subprocess manager singleton.
 *
 * Returns a cached SubprocessManager if the "whisper" process is already
 * running.  Otherwise creates a new SubprocessManager, starts the whisper
 * subprocess, and returns it.
 *
 * Uses project root derived from DEEPANALYZE_CONFIG.dataDir (or process.cwd()
 * as a fallback).
 *
 * Returns null if Whisper is not available (e.g. openai-whisper not installed).
 */
export async function getWhisperManager(): Promise<SubprocessManager | null> {
  // If we already have a running manager, check it's still alive
  if (_sharedMgr) {
    if (_sharedMgr.isRunning("whisper")) {
      return _sharedMgr;
    }
    // Process died - discard without recursive stop (stop may re-enter
    // getWhisperManager via internal logic, causing stack overflow — Issue #96).
    logWarn("[WhisperClient] Shared process died, will restart");
    try { _sharedMgr.stopAll(); } catch { /* ignore */ }
    _sharedMgr = null;
    _whisperAvailable = null;
  }

  // Prevent concurrent initialization (cap at 10s to avoid infinite loop)
  if (_sharedMgrStarting) {
    for (let i = 0; i < 50; i++) {
      await new Promise((r) => setTimeout(r, 200));
      if (_sharedMgr && _sharedMgr.isRunning("whisper")) { return _sharedMgr; }
      if (!_sharedMgrStarting) { break; }
    }
    return null;
  }

  _sharedMgrStarting = true;
  try {
    // Use centralized PROJECT_ROOT (resolves via DA_PROJECT_ROOT env or cwd).
    // Avoid resolve(DEEPANALYZE_CONFIG.dataDir, "..") — DATA_DIR may be outside
    // the project tree (e.g. /mnt/big/data while project is /opt/DeepAnalyze),
    // which would resolve to the wrong directory and cause Bun.spawn to fail
    // with ENOENT when cwd doesn't exist.
    let projectRoot: string;
    try {
      const { PROJECT_ROOT } = await import("../core/paths.js");
      projectRoot = PROJECT_ROOT;
    } catch {
      projectRoot = process.cwd();
    }

    const mgr = new SubprocessManager();
    await startWhisper(projectRoot, mgr);

    // Wait for the process to stabilize
    await new Promise((r) => setTimeout(r, 3000));

    if (mgr.isRunning("whisper")) {
      _sharedMgr = mgr;
      _whisperAvailable = true;
      logInfo("[WhisperClient] Shared Whisper process started");
      return _sharedMgr;
    }

    // Process exited during startup
    logWarn("[WhisperClient] Whisper process exited during startup");
    _whisperAvailable = false;
    return null;
  } catch (err) {
    logWarn(
      `[WhisperClient] Failed to start shared process: ${err instanceof Error ? err.message : String(err)}`,
    );
    _whisperAvailable = false;
    return null;
  } finally {
    _sharedMgrStarting = false;
  }
}
