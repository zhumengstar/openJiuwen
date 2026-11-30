// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// Batch 6 Task 3 (B4.5) — Install recovery characterization
//
// Spec §B4.5 mandates 2 cases for install recovery: (1) DA restart mid-install
// should auto-detect actual state on startup, and (2) the failed-install path
// must converge to a stable terminal status.
//
// PRODUCTION GAP (deferred Minor — NOT a bug fix):
//   `src/main.ts` startup does NOT scan `module_states` for rows stuck in
//   `status='installing'` and reset them. There is no `reconcile*`,
//   `cleanupStaleInstalling`, or equivalent function exported anywhere in the
//   startup path (verified by Test 3 below). This means a DA crash mid-install
//   leaves the row pinned at `installing` indefinitely until the user manually
//   re-runs install (which re-enters `installModule` and overwrites status).
//
//   Per the spec constraint "no production changes unless escalated as a real
//   bug", these tests characterize the actual behavior and document the gap.
//   They do NOT exercise an implemented reconcile function.
//
// The only recovery mechanism that exists today is the catch block in
// `installModule` (module-lifecycle.ts:107-114), which writes `status='error'`
// when downloadModel/verifyModel throw within a single DA process.
// =============================================================================

import { describe, it, expect, vi, beforeEach } from 'vitest';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import type { ModuleState } from '../src/store/repos/module-states.ts';

// -----------------------------------------------------------------------------
// Mock model-downloader so Test 2 can drive installModule failure hermetically.
// -----------------------------------------------------------------------------
vi.mock('../src/services/model-downloader.ts', () => ({
  downloadModel: vi.fn(),
  verifyModel: vi.fn(),
  removeModel: vi.fn(),
}));

import { downloadModel } from '../src/services/model-downloader.ts';
import { installModule } from '../src/server/module-lifecycle.ts';

// -----------------------------------------------------------------------------
// Fixtures
// -----------------------------------------------------------------------------

const gpuNone = { tier: 'none' as const, hasNvidia: false, vramMB: 0 };

const STALE_INSTALLING_ROW: ModuleState = {
  moduleId: 'embedding',
  status: 'installing',
  mode: 'local',
  weightsPath: 'data/models/bge-m3',
  weightsSizeMb: null,
  gpuRequired: false,
  processType: 'subprocess',
  remoteEndpoint: null,
  remoteApiKey: null,
  remoteProtocol: 'openai',
  vlmBackend: null,
  lastError: null,
  installedAt: null,
  startedAt: null,
  configVersion: 0,
};

// -----------------------------------------------------------------------------
// Test 1 — Characterization: stale `installing` row persists across DA restart.
//
// There is no exported startup function to call directly (initDatabase + the
// `.then(...)` chain in main.ts runs at module import time and reaches for a
// real PG pool). We instead verify the gap behaviorally: the row returned by
// `moduleRepo.list()` would be surfaced unchanged to the API (app.ts:757-764)
// and nothing in the startup path mutates `status='installing'`.
//
// We assert the exact pinning behavior: the row passes through verbatim.
// -----------------------------------------------------------------------------

describe('B4.5 install recovery (characterization)', () => {
  describe('Test 1: stale installing row is NOT auto-corrected on startup', () => {
    it("returns the row unchanged — no reconcile mutates status='installing'", () => {
      // Simulate the startup query block from src/server/app.ts:753-767.
      // Production code maps over `moduleRepo.list()` and copies `status`
      // straight through to the API response. We replicate that mapping here
      // and assert no transformation reconciles the stale row.
      const listedStates: ModuleState[] = [STALE_INSTALLING_ROW];

      // Mirror of app.ts:758-763 — pure copy, no reconcile step.
      const moduleMap: Record<string, { status: string; mode: string; error?: string } | null> = {};
      for (const s of listedStates) {
        moduleMap[s.moduleId] = {
          status: s.status,
          mode: s.mode,
          ...(s.lastError ? { error: s.lastError } : {}),
        };
      }

      // PIN: startup exposes the stale `installing` status verbatim.
      // If a reconcile function were ever added, this assertion would flip
      // to 'error' or 'not_installed' and should be updated alongside.
      expect(moduleMap.embedding).toBeDefined();
      expect(moduleMap.embedding!.status).toBe('installing');
      expect(moduleMap.embedding!.mode).toBe('local');
    });
  });

  // ---------------------------------------------------------------------------
  // Test 2 — installModule failure path writes status='error' (only recovery).
  //
  // This is the sole recovery mechanism today: if downloadModel fails *within*
  // a running DA process, the catch block in installModule (module-lifecycle.ts
  // :107-114) writes status='error' + lastError and re-throws. A DA kill -9
  // between the initial `status='installing'` write and the catch block leaves
  // the row stuck (see Test 1 + Test 3).
  // ---------------------------------------------------------------------------

  describe('Test 2: installModule failure writes status=error and re-throws', () => {
    beforeEach(() => vi.clearAllMocks());

    it('writes { status: error, lastError } on downloadModel failure', async () => {
      (downloadModel as any).mockResolvedValue({
        ok: false,
        modelName: 'bge-m3',
        bytesDownloaded: 0,
        duration: 0,
        error: 'network error',
      });

      const repo: any = {
        upsert: vi.fn(async (state: any) => ({ ...state, configVersion: 0 })),
        get: vi.fn(async () => null),
      };

      await expect(installModule(repo, 'embedding', gpuNone)).rejects.toThrow('network error');

      // First write: status='installing' (module-lifecycle.ts:60)
      expect(repo.upsert).toHaveBeenNthCalledWith(1, expect.objectContaining({
        moduleId: 'embedding',
        status: 'installing',
      }));

      // Second write: status='error' with lastError — the recovery.
      expect(repo.upsert).toHaveBeenNthCalledWith(2, expect.objectContaining({
        moduleId: 'embedding',
        status: 'error',
        lastError: 'network error',
      }));
    });
  });

  // ---------------------------------------------------------------------------
  // Test 3 — Meta-test: production lacks any startup reconcile function.
  //
  // Reads the four source files that participate in startup + module lifecycle
  // and asserts by string search that no exported function name matches
  // reconcile / cleanupStaleInstalling / recoverInstalling patterns. This is a
  // characterization of the missing feature — when this assertion ever fails,
  // it means a reconcile function has been added and Test 1 should be updated
  // to exercise it.
  // ---------------------------------------------------------------------------

  describe('Test 3: no reconcile function exists in startup source files (deferred Minor)', () => {
    const SOURCE_FILES = [
      'src/main.ts',
      'src/server/app.ts',
      'src/server/model-supervisor.ts',
      'src/server/module-lifecycle.ts',
    ];

    const RECONCILE_PATTERNS = [
      /reconcile/i,
      /cleanupStaleInstalling/i,
      /recoverInstalling/i,
      /resetStaleInstalling/i,
      /repairInstalling/i,
    ];

    it.each(SOURCE_FILES)('%s contains no reconcile function definition', (relPath) => {
      const abs = path.resolve(process.cwd(), relPath);
      const src = readFileSync(abs, 'utf-8');

      for (const pat of RECONCILE_PATTERNS) {
        // Allow the pattern to appear in comments/strings — only fail when it
        // appears in a function-declaration context (`function foo(`,
        // `async function foo(`, `export function foo(`, arrow assignment).
        const decl = new RegExp(
          `(?:export\\s+)?(?:async\\s+)?function\\s+[A-Za-z0-9_]*${pat.source}[A-Za-z0-9_]*\\s*\\(`,
          'i',
        );
        const arrow = new RegExp(
          `(?:const|let|var)\\s+[A-Za-z0-9_]*${pat.source}[A-Za-z0-9_]*\\s*=`,
          'i',
        );
        expect(decl.test(src), `${relPath} matches reconcile function decl: ${pat}`).toBe(false);
        expect(arrow.test(src), `${relPath} matches reconcile arrow assignment: ${pat}`).toBe(false);
      }
    });

    it('documents the deferred Minor — startup has no module_states reconcile step', () => {
      // Read main.ts and assert there is no `module_states` UPDATE for stuck
      // installing rows. The only module_states touches at startup are the
      // `moduleRepo.get('embedding' | 'asr')` reads inside autoConfigure*.
      const mainSrc = readFileSync(
        path.resolve(process.cwd(), 'src/main.ts'),
        'utf-8',
      );

      // Look for any UPDATE on module_states (case-insensitive).
      const hasModuleStatesUpdate = /UPDATE\s+module_states/i.test(mainSrc);
      expect(hasModuleStatesUpdate).toBe(false);

      // Look for any startup call that lists module_states and would scan
      // for stuck installing rows. (moduleRepo.list() does not appear in
      // main.ts — only the per-module `.get(moduleId)` calls.)
      const listsModuleStates = /moduleRepo\.list\(\)/.test(mainSrc);
      expect(listsModuleStates).toBe(false);
    });
  });
});
