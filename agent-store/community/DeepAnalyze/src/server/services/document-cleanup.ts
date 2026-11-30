// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { readdirSync } from "node:fs";
import { rm } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { getRepos } from "../../store/repos/index.js";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";

export type StoreRepos = Awaited<ReturnType<typeof getRepos>>;

export interface CleanupCandidateInput {
  id: string;
  filename: string;
  status: string;
  created_at: string;
}

export function findCleanupCandidates<T extends CleanupCandidateInput>(
  documents: T[],
  requestedIds?: string[],
  minAgeDays = 30,
): { candidates: T[]; rejected: Array<T & { reason: string }> } {
  const cutoff = Date.now() - minAgeDays * 24 * 60 * 60 * 1000;
  const requestedSet = requestedIds ? new Set(requestedIds) : null;

  const candidates = documents.filter((doc) =>
    doc.status === "error"
    && new Date(doc.created_at).getTime() <= cutoff
    && (!requestedSet || requestedSet.has(doc.id))
  );
  const rejected = documents
    .filter((doc) => requestedSet?.has(doc.id) && !candidates.includes(doc))
    .map((doc) => ({
      ...doc,
      reason: doc.status !== "error"
        ? "only error documents can be deleted"
        : "document is newer than minAgeDays",
    }));

  return { candidates, rejected };
}

/**
 * Delete all DB records and disk files associated with a document.
 * This is shared by the knowledge API and the restricted kb_cleanup agent tool.
 */
export async function deleteDocumentArtifacts(
  docId: string,
  kbId: string,
  repos: StoreRepos,
): Promise<void> {
  // 1. Get all wiki pages for this document to clean up associated data
  const pages = await repos.wikiPage.getByKbAndType(kbId);
  const docPages = pages.filter((page) => page.doc_id === docId);

  // 2. Delete embeddings, vectors, and FTS for each page
  for (const page of docPages) {
    try { await repos.embedding.deleteByPageId(page.id); } catch {}
    try { await repos.vectorSearch.deleteByPageId(page.id); } catch {}
    try { await repos.ftsSearch.deleteByPageId(page.id); } catch {}
  }

  // 3. Delete anchors
  try { await repos.anchor.deleteByDocId(docId); } catch {}

  // 4. Delete wiki pages
  try { await repos.wikiPage.deleteByDocId(docId); } catch {}

  // 5. Delete disk files (wiki data + original uploads)
  const dataDir = DEEPANALYZE_CONFIG.dataDir;
  const wikiDocDir = join(dataDir, "wiki", kbId, "documents", docId);
  await rm(wikiDocDir, { recursive: true, force: true }).catch(() => {});

  const doc = await repos.document.getById(docId);
  if (doc?.file_path) {
    await rm(doc.file_path, { force: true }).catch(() => {});
    const kbOriginalDir = resolve(dataDir, "original", kbId);
    let dir = resolve(dirname(doc.file_path));
    while (dir !== kbOriginalDir && dir.startsWith(kbOriginalDir)) {
      try {
        const entries = readdirSync(dir);
        if (entries.length === 0) {
          await rm(dir, { recursive: true, force: true }).catch(() => {});
          dir = dirname(dir);
        } else {
          break;
        }
      } catch {
        break;
      }
    }
  }

  const legacyOriginalDir = join(dataDir, "original", kbId, docId);
  await rm(legacyOriginalDir, { recursive: true, force: true }).catch(() => {});

  // 6. Delete document record
  await repos.document.deleteById(docId);
}
