// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// Pure helpers extracted from KnowledgePanel.tsx for batch-delete selection
// state management. Extracted so they can be unit-tested without React
// Testing Library.
//
// Two concerns:
//   1. filterFailedSelection — given N attempted deletes and their settle
//      results, return the Set of IDs that should REMAIN selected (those
//      that failed). Successfully deleted IDs are dropped from selection.
//   2. pruneSelectionToDocuments — given the current selection and the
//      current documents list, drop any selected IDs that no longer exist.
//      Defensive against any code path that lets selection go stale.
// =============================================================================

/**
 * Decide which document IDs should remain selected after a batch delete
 * attempt. Used by KnowledgePanel's batchDelete() to update selectedDocs.
 *
 * Behavior:
 *   - All succeed → empty Set (clean slate for next interaction)
 *   - All fail    → keep all IDs selected (user can see + retry)
 *   - Partial     → keep only the failed IDs (silent drop of succeeded ones)
 *   - Mismatched lengths → treat missing results as failures (defensive)
 *
 * @param ids      The IDs that were attempted (order preserved)
 * @param results  Promise.allSettled results, parallel to ids
 */
export function filterFailedSelection(
  ids: readonly string[],
  results: readonly PromiseSettledResult<unknown>[],
): Set<string> {
  const failed = new Set<string>();
  ids.forEach((id, i) => {
    const r = results[i];
    // Missing result entry (shouldn't happen with Promise.allSettled, but
    // defensive) → treat as failure so user sees the ID still selected
    // rather than silently dropping it.
    if (!r || r.status === "rejected") {
      failed.add(id);
    }
  });
  return failed;
}

/**
 * Prune a selection Set against the current documents list. Returns a new
 * Set containing only IDs that exist in currentDocIds.
 *
 * Reference optimization: if no IDs would be pruned, returns the SAME Set
 * reference (so React's setState with Object.is comparison skips re-render).
 *
 * @param selected     Current selectedDocs state
 * @param currentDocIds Set of IDs currently in the documents list
 */
export function pruneSelectionToDocuments(
  selected: Set<string>,
  currentDocIds: Set<string>,
): Set<string> {
  let changed = false;
  const pruned = new Set<string>();
  for (const id of selected) {
    if (currentDocIds.has(id)) {
      pruned.add(id);
    } else {
      changed = true;
    }
  }
  // No-op: return same reference so React skips re-render
  return changed ? pruned : selected;
}
