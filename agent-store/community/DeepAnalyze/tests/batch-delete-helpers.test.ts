// tests/batch-delete-helpers.test.ts
//
// Pure-logic tests for the batch-delete selection helpers extracted from
// KnowledgePanel.tsx. These lock in the fix for the "selectedDocs stays at
// 8 after partial batch-delete failure" regression.
//
// Why extracted: the React component itself is hard to unit-test without
// React Testing Library (not yet configured for this repo). The decision
// logic — given N attempted deletes and their settle results, which IDs
// should remain selected? — is pure and belongs in a helper. Wiring into
// the component is verified separately via screenshots / e2e.

import { describe, it, expect } from "vitest";
import {
  filterFailedSelection,
  pruneSelectionToDocuments,
} from "../frontend/src/components/knowledge/batch-delete-helpers.js";

describe("filterFailedSelection", () => {
  // ─── Scenario A: all succeed → empty selection (clean state) ─────────────
  it("returns empty set when all deletes succeed", () => {
    const ids = ["a", "b", "c"];
    const results: PromiseSettledResult<unknown>[] = [
      { status: "fulfilled", value: undefined },
      { status: "fulfilled", value: undefined },
      { status: "fulfilled", value: undefined },
    ];
    expect(filterFailedSelection(ids, results)).toEqual(new Set<string>());
  });

  // ─── Scenario B: all fail → keep all selected (user can retry) ───────────
  it("keeps all IDs selected when all deletes fail", () => {
    const ids = ["a", "b", "c"];
    const results: PromiseSettledResult<unknown>[] = [
      { status: "rejected", reason: new Error("500") },
      { status: "rejected", reason: new Error("500") },
      { status: "rejected", reason: new Error("500") },
    ];
    expect(filterFailedSelection(ids, results)).toEqual(new Set(["a", "b", "c"]));
  });

  // ─── Scenario C: partial failure → keep only failed IDs ─────────────────
  // THE bug: previously catch path aborted loop AND didn't clear selectedDocs,
  // so user saw "8 selected" with no idea which 8. Now we keep only the
  // actually-failed ones so the user can see exactly what still needs attention.
  it("keeps only failed IDs on partial failure (THE bug scenario)", () => {
    const ids = ["d1", "d2", "d3", "d4", "d5", "d6", "d7", "d8"];
    const results: PromiseSettledResult<unknown>[] = [
      { status: "fulfilled", value: undefined },           // d1 ok
      { status: "fulfilled", value: undefined },           // d2 ok
      { status: "fulfilled", value: undefined },           // d3 ok
      { status: "rejected", reason: new Error("fk") },     // d4 fail
      { status: "fulfilled", value: undefined },           // d5 ok
      { status: "rejected", reason: new Error("fk") },     // d6 fail
      { status: "fulfilled", value: undefined },           // d7 ok
      { status: "fulfilled", value: undefined },           // d8 ok
    ];
    expect(filterFailedSelection(ids, results)).toEqual(new Set(["d4", "d6"]));
  });

  // ─── Scenario D: empty input → empty output ─────────────────────────────
  it("returns empty set for empty input", () => {
    expect(filterFailedSelection([], [])).toEqual(new Set<string>());
  });

  // ─── Scenario E: mismatched lengths (defensive) ─────────────────────────
  // If results array is shorter than ids (shouldn't happen but be defensive),
  // treat missing results as failures so the user sees those IDs still
  // selected rather than silently dropping them.
  it("treats missing results as failures (mismatched lengths)", () => {
    const ids = ["a", "b", "c"];
    const results: PromiseSettledResult<unknown>[] = [
      { status: "fulfilled", value: undefined },
    ];
    // Only 1 result for 3 IDs — b and c have no result entry
    expect(filterFailedSelection(ids, results)).toEqual(new Set(["b", "c"]));
  });
});

describe("pruneSelectionToDocuments", () => {
  // ─── Scenario F: stale IDs pruned ───────────────────────────────────────
  // After delete + new upload, selectedDocs may contain IDs that no longer
  // exist in documents. This helper prunes them so the UI count matches reality.
  it("drops IDs not present in current documents list", () => {
    const selected = new Set(["old1", "old2", "keep1", "keep2"]);
    const currentDocIds = new Set(["keep1", "keep2", "new1", "new2"]);
    expect(pruneSelectionToDocuments(selected, currentDocIds)).toEqual(
      new Set(["keep1", "keep2"]),
    );
  });

  // ─── Scenario G: all selected still exist → no-op ───────────────────────
  it("returns same set (no-op) when all selected IDs still exist", () => {
    const selected = new Set(["a", "b"]);
    const currentDocIds = new Set(["a", "b", "c"]);
    const result = pruneSelectionToDocuments(selected, currentDocIds);
    expect(result).toEqual(new Set(["a", "b"]));
    // Reference optimization: if nothing changed, can return same set
    // (component uses Object.is to skip re-render)
    expect(result).toBe(selected);
  });

  // ─── Scenario H: empty input → empty output ────────────────────────────
  it("returns empty set for empty inputs", () => {
    expect(pruneSelectionToDocuments(new Set(), new Set())).toEqual(new Set<string>());
  });

  // ─── Scenario I: all selected stale → empty result ─────────────────────
  it("returns empty set when none of selected IDs exist in documents", () => {
    const selected = new Set(["gone1", "gone2"]);
    const currentDocIds = new Set(["other1", "other2"]);
    expect(pruneSelectionToDocuments(selected, currentDocIds)).toEqual(new Set<string>());
  });
});
