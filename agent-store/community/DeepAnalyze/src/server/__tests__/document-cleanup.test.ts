import { describe, expect, it } from "vitest";
import { findCleanupCandidates } from "../services/document-cleanup.js";

const now = Date.now();
const old = new Date(now - 31 * 24 * 60 * 60 * 1000).toISOString();
const recent = new Date(now - 24 * 60 * 60 * 1000).toISOString();

describe("findCleanupCandidates", () => {
  it("selects only expired error documents and reports unsafe requests", () => {
    const documents = [
      { id: "error-old", filename: "bad.pdf", status: "error", created_at: old },
      { id: "ready-old", filename: "good.pdf", status: "ready", created_at: old },
      { id: "error-new", filename: "recent.pdf", status: "error", created_at: recent },
    ];

    const result = findCleanupCandidates(documents, ["error-old", "ready-old", "error-new"]);

    expect(result.candidates.map((doc) => doc.id)).toEqual(["error-old"]);
    expect(result.rejected.map((doc) => [doc.id, doc.reason])).toEqual([
      ["ready-old", "only error documents can be deleted"],
      ["error-new", "document is newer than minAgeDays"],
    ]);
  });

  it("uses a zero-day minimum only when explicitly requested", () => {
    const documents = [
      { id: "error-new", filename: "recent.pdf", status: "error", created_at: recent },
    ];

    expect(findCleanupCandidates(documents, undefined, 0).candidates).toHaveLength(1);
    expect(findCleanupCandidates(documents, undefined, 30).candidates).toHaveLength(0);
  });
});
