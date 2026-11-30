// Copyright 2025-2026 zhonghedong <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type pg from 'pg';
import { transaction } from '../../store/pg';
import { logWarn } from '../../utils/logger';

export interface NormalizedKbScopeEntry {
  kbId: string;
  mode: 'all' | 'selected';
  documentIds: string[];
  docStats?: KbDocStats;
}

export interface NormalizedKbScope {
  knowledgeBases: NormalizedKbScopeEntry[];
  webSearch: boolean;
}

export interface KbDocChange {
  previousCapturedAt: string | null;
  changed: boolean;
  selectionChanged: boolean;
  updatedCount: number;
  netCountDelta: number | null;
  updatedDocuments: Array<{
    docId: string;
    filename: string;
    status: string;
    updatedAt: string;
  }>;
  truncated: boolean;
}

export interface KbDocStats {
  version: 1;
  total: number;
  ready: number;
  notReady: number;
  error: number;
  maxUpdatedAt: string | null;
  capturedAt: string;
  change: KbDocChange;
}

interface SnapshotEntry {
  kbId: string;
  selectionKey: string;
  total: number;
  capturedAt: string;
}

interface Snapshot {
  version: 1;
  knowledgeBases: SnapshotEntry[];
}

const MAX_UPDATED_DOCUMENTS = 20;

/** Normalize legacy and canonical scope forms into one Java-facing shape. */
export function normalizeKbScope(scope: unknown): NormalizedKbScope | undefined {
  if (!scope || typeof scope !== 'object') {
    return undefined;
  }

  const raw = scope as Record<string, unknown>;
  const webSearch = typeof raw.webSearch === 'boolean' ? raw.webSearch : false;
  const entries = new Map<string, NormalizedKbScopeEntry>();

  if (Array.isArray(raw.knowledgeBases) && raw.knowledgeBases.length > 0) {
    for (const item of raw.knowledgeBases) {
      if (!item || typeof item !== 'object') {
        continue;
      }
      const kb = item as Record<string, unknown>;
      const kbId = typeof kb.kbId === 'string' && kb.kbId.trim()
        ? kb.kbId.trim()
        : typeof kb.id === 'string' && kb.id.trim() ? kb.id.trim() : '';
      if (!kbId) {
        continue;
      }
      const mode = kb.mode === 'selected' || kb.type === 'selected' ? 'selected' : 'all';
      const documentIds = normalizeDocumentIds(kb.documentIds, mode);
      entries.set(scopeEntryKey(kbId, mode, documentIds), { kbId, mode, documentIds });
    }
  } else if (Array.isArray(raw.kbIds) && raw.kbIds.length > 0) {
    for (const id of raw.kbIds) {
      if (typeof id === 'string' && id.trim()) {
        const kbId = id.trim();
        entries.set(scopeEntryKey(kbId, 'all', []), { kbId, mode: 'all', documentIds: [] });
      }
    }
  } else if (typeof raw.kbId === 'string' && raw.kbId.trim()) {
    const kbId = raw.kbId.trim();
    entries.set(scopeEntryKey(kbId, 'all', []), { kbId, mode: 'all', documentIds: [] });
  }

  if (entries.size === 0 && !('webSearch' in raw)) {
    return undefined;
  }
  return { knowledgeBases: Array.from(entries.values()), webSearch };
}

function scopeEntryKey(kbId: string, mode: 'all' | 'selected', documentIds: string[]): string {
  return `${kbId}\u0000${mode}\u0000${documentIds.slice().sort((a, b) => a.localeCompare(b)).join(',')}`;
}

function normalizeDocumentIds(value: unknown, mode: 'all' | 'selected'): string[] {
  if (mode !== 'selected' || !Array.isArray(value)) {
    return [];
  }
  return Array.from(new Set(
    value.filter((id): id is string => typeof id === 'string' && id.trim() !== '').map(id => id.trim()),
  ));
}

/**
 * Build scope enriched with per-KB docStats and persist the new baseline.
 * On any failure, return the normalized original scope without docStats; the
 * failed transaction leaves the previous snapshot unchanged.
 */
export async function attachKbDocStats(params: {
  scope: NormalizedKbScope;
  sessionId: string;
  tenantId: string;
}): Promise<NormalizedKbScope> {
  const { scope, sessionId, tenantId } = params;
  if (scope.knowledgeBases.length === 0) {
    return scope;
  }

  try {
    return await transaction(async (client) => {
      const previous = await readSnapshot(client, sessionId, tenantId);
      const capturedAt = await databaseNow(client);
      const enrichedEntries: NormalizedKbScopeEntry[] = [];
      const nextEntries: SnapshotEntry[] = [];

      for (const kb of scope.knowledgeBases) {
        const exists = await kbExists(client, kb.kbId, tenantId);
        if (!exists) {
          enrichedEntries.push({ ...kb });
          continue;
        }

        const stats = await buildStats(client, kb, tenantId, capturedAt, previous);
        enrichedEntries.push({ ...kb, docStats: stats });
        nextEntries.push({
          kbId: kb.kbId,
          selectionKey: selectionKey(kb),
          total: stats.total,
          capturedAt: stats.capturedAt,
        });
      }

      const nextSnapshot = mergeSnapshot(previous, nextEntries);
      await writeSnapshot(client, sessionId, tenantId, nextSnapshot);
      return { ...scope, knowledgeBases: enrichedEntries };
    });
  } catch (err) {
    logWarn('[KbDocStats] Failed to build knowledge-base document stats:', err);
    return scope;
  }
}

async function databaseNow(client: pg.PoolClient): Promise<string> {
  const { rows } = await client.query<{ now: Date }>('SELECT now()::timestamptz AS now');
  return rows[0].now.toISOString();
}

async function readSnapshot(client: pg.PoolClient, sessionId: string, tenantId: string): Promise<Snapshot> {
  const { rows } = await client.query<{ kb_doc_state_snapshot: unknown }>(
    'SELECT kb_doc_state_snapshot FROM sessions WHERE id = $1 AND tenant_id = $2 FOR UPDATE',
    [sessionId, tenantId],
  );
  return parseSnapshot(rows[0]?.kb_doc_state_snapshot);
}

function parseSnapshot(value: unknown): Snapshot {
  if (!value || typeof value !== 'object') {
    return { version: 1, knowledgeBases: [] };
  }
  const raw = typeof value === 'string' ? JSON.parse(value) : value;
  const record = raw as Record<string, unknown>;
  if (record.version !== 1 || !Array.isArray(record.knowledgeBases)) {
    return { version: 1, knowledgeBases: [] };
  }

  const entries: SnapshotEntry[] = [];
  for (const item of record.knowledgeBases) {
    if (!item || typeof item !== 'object') {
      continue;
    }
    const entry = item as Record<string, unknown>;
    if (
      typeof entry.kbId === 'string' &&
      typeof entry.selectionKey === 'string' &&
      typeof entry.total === 'number' &&
      typeof entry.capturedAt === 'string'
    ) {
      entries.push({
        kbId: entry.kbId,
        selectionKey: entry.selectionKey,
        total: entry.total,
        capturedAt: entry.capturedAt,
      });
    }
  }
  return { version: 1, knowledgeBases: entries };
}

async function kbExists(client: pg.PoolClient, kbId: string, tenantId: string): Promise<boolean> {
  const { rowCount } = await client.query(
    'SELECT 1 FROM knowledge_bases WHERE id = $1 AND tenant_id = $2',
    [kbId, tenantId],
  );
  return (rowCount ?? 0) > 0;
}

async function buildStats(
  client: pg.PoolClient,
  kb: NormalizedKbScopeEntry,
  tenantId: string,
  capturedAt: string,
  previous: Snapshot,
): Promise<KbDocStats> {
  const { rows } = await client.query<{
    total: number;
    ready: number;
    error: number;
    max_updated_at: Date | null;
  }>(
    `SELECT count(*)::int AS total,
            count(*) FILTER (WHERE d.status = 'ready')::int AS ready,
            count(*) FILTER (WHERE d.status = 'error')::int AS error,
            max(d.updated_at) AS max_updated_at
     FROM documents d
     JOIN knowledge_bases k ON k.id = d.kb_id AND k.tenant_id = $1
     WHERE d.kb_id = $2 AND ($4 OR d.id = ANY($3))`,
    [tenantId, kb.kbId, kb.documentIds, kb.mode === 'all'],
  );

  const total = Number(rows[0]?.total ?? 0);
  const ready = Number(rows[0]?.ready ?? 0);
  const error = Number(rows[0]?.error ?? 0);
  const maxUpdatedAt = rows[0]?.max_updated_at ? rows[0].max_updated_at.toISOString() : null;
  const previousEntry = findSnapshotEntry(previous, kb);
  const previousCapturedAt = previousEntry?.capturedAt ?? null;

  const updatedRows = await client.query<{
    matched: number;
    id: string;
    filename: string | null;
    status: string;
    updated_at: Date;
  }>(
    `SELECT count(*) OVER()::int AS matched, d.id, d.filename, d.status, d.updated_at
     FROM documents d
     JOIN knowledge_bases k ON k.id = d.kb_id AND k.tenant_id = $1
     WHERE d.kb_id = $2
       AND ($4 OR d.id = ANY($3))
       AND ($5::timestamptz IS NULL OR d.updated_at > $5::timestamptz)
     ORDER BY d.updated_at DESC
     LIMIT ${MAX_UPDATED_DOCUMENTS + 1}`,
    [tenantId, kb.kbId, kb.documentIds, kb.mode === 'all', previousCapturedAt],
  );

  const detailedRows = updatedRows.rows.slice(0, MAX_UPDATED_DOCUMENTS);
  const matched = updatedRows.rows.length > 0 ? Number(updatedRows.rows[0].matched) : 0;
  const truncated = matched > MAX_UPDATED_DOCUMENTS;
  const netCountDelta = previousEntry ? total - previousEntry.total : null;
  const selectionChanged = previousEntry ? previousEntry.selectionKey !== selectionKey(kb) : false;
  const updatedCount = matched;
  const changed = selectionChanged || updatedCount > 0 || netCountDelta !== 0;

  return {
    version: 1,
    total,
    ready,
    notReady: total - ready - error,
    error,
    maxUpdatedAt,
    capturedAt,
    change: {
      previousCapturedAt,
      changed,
      selectionChanged,
      updatedCount,
      netCountDelta,
      updatedDocuments: detailedRows.map(row => ({
        docId: row.id,
        filename: sanitizeFilename(row.filename ?? row.id),
        status: row.status,
        updatedAt: row.updated_at.toISOString(),
      })),
      truncated,
    },
  };
}

async function writeSnapshot(client: pg.PoolClient, sessionId: string, tenantId: string, snapshot: Snapshot): Promise<void> {
  await client.query(
    'UPDATE sessions SET kb_doc_state_snapshot = $1, updated_at = now() WHERE id = $2 AND tenant_id = $3',
    [JSON.stringify(snapshot), sessionId, tenantId],
  );
}

function findSnapshotEntry(snapshot: Snapshot, kb: NormalizedKbScopeEntry): SnapshotEntry | undefined {
  const key = selectionKey(kb);
  return snapshot.knowledgeBases.find(entry => entry.kbId === kb.kbId && entry.selectionKey === key);
}

function mergeSnapshot(previous: Snapshot, current: SnapshotEntry[]): Snapshot {
  const map = new Map<string, SnapshotEntry>();
  for (const entry of previous.knowledgeBases) {
    map.set(`${entry.kbId}\u0000${entry.selectionKey}`, entry);
  }
  for (const entry of current) {
    map.set(`${entry.kbId}\u0000${entry.selectionKey}`, entry);
  }
  return { version: 1, knowledgeBases: Array.from(map.values()) };
}

function selectionKey(kb: NormalizedKbScopeEntry): string {
  if (kb.mode === 'all') {
    return 'all';
  }
  return `selected:${kb.documentIds.slice().sort((a, b) => a.localeCompare(b)).join(',')}`;
}

function sanitizeFilename(value: string): string {
  return value.replace(/[\r\n\t]+/g, ' ');
}
