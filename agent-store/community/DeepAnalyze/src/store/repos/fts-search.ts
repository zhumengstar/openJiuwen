// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范整改

// =============================================================================
// DeepAnalyze - Full-Text Search Repository (PostgreSQL + zhparser)
// Implements FTSSearchRepo using PostgreSQL's tsvector/tsquery with the
// chinese text search configuration (zhparser for Chinese word segmentation).
// =============================================================================

import pg from 'pg';
import type { FTSSearchRepo, FTSSearchResult } from './interfaces';

export class PgFTSSearchRepo implements FTSSearchRepo {
  constructor(private pool: pg.Pool) {}

  async upsertFTSEntry(pageId: string, title: string, content: string): Promise<void> {
    // fts_vector is owned exclusively by the trg_wiki_pages_fts trigger
    // (migrations 001/008): weight A on title + weight B on content truncated
    // to 500000 chars. A previous explicit assignment here computed
    // to_tsvector($3) WITHOUT truncation — PostgreSQL evaluates the SET
    // expression before the BEFORE-trigger runs, so any page whose content
    // exceeded the 1MB tsvector limit aborted the whole UPDATE with
    // "string is too long for tsvector" (silent FTS loss on large docs).
    // Setting title/content is enough: the trigger recomputes the vector.
    await this.pool.query(
      `UPDATE wiki_pages SET
         title = $2,
         content = $3
       WHERE id = $1`,
      [pageId, title, content],
    );
  }

  async searchByText(
    query: string,
    kbIds: string[],
    options: { topK: number },
  ): Promise<FTSSearchResult[]> {
    // Use plainto_tsquery for user-friendly query parsing.
    // zhparser handles Chinese word segmentation via the 'chinese' configuration.
    const sql = `
      SELECT wp.id, wp.kb_id, wp.doc_id, wp.page_type, wp.title, wp.file_path,
             ts_rank(wp.fts_vector, q.query) as rank
      FROM wiki_pages wp, plainto_tsquery('chinese', $1) q(query)
      WHERE wp.fts_vector @@ q.query
        AND wp.kb_id = ANY($2)
      ORDER BY rank DESC
      LIMIT $3`;

    const { rows } = await this.pool.query(sql, [query, kbIds, options.topK]);
    return rows as FTSSearchResult[];
  }

  async deleteByPageId(pageId: string): Promise<void> {
    // FTS entries are part of wiki_pages, so we just clear the fts_vector.
    await this.pool.query(
      'UPDATE wiki_pages SET fts_vector = NULL WHERE id = $1',
      [pageId],
    );
  }
}
