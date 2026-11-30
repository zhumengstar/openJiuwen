// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 更新测试以匹配仓储层实现

import { beforeEach, describe, expect, it, vi } from "vitest";

const repos = vi.hoisted(() => ({
  document: { getById: vi.fn() },
  knowledgeBase: { get: vi.fn() },
}));

vi.mock("../src/store/repos/index.js", () => ({
  getRepos: vi.fn(async () => repos),
}));

import { DisplayResolver } from "../src/services/display-resolver.js";

interface DocumentRow {
  id: string;
  filename: string;
  kb_id: string | null;
  file_type: string | null;
}

beforeEach(() => {
  repos.document.getById.mockReset();
  repos.knowledgeBase.get.mockReset();
});

describe("DisplayResolver", () => {
  it("returns display info for a known document", async () => {
    const document: DocumentRow = {
      id: "doc_123",
      filename: "技术方案.pdf",
      kb_id: "kb_123",
      file_type: "pdf",
    };
    repos.document.getById.mockResolvedValue(document);
    repos.knowledgeBase.get.mockResolvedValue({ name: "项目知识库" });

    const result = await new DisplayResolver().resolve("doc_123");

    expect(result.originalName).toBe("技术方案.pdf");
    expect(result.kbName).toBe("项目知识库");
    expect(result.fileType).toBe("pdf");
  });

  it("returns fallback for an unknown document", async () => {
    repos.document.getById.mockResolvedValue(null);

    const result = await new DisplayResolver().resolve("unknown_doc");

    expect(result.originalName).toBe("unknown_doc");
    expect(result.kbName).toBe("");
  });

  it("returns a map for multiple documents", async () => {
    const documents: DocumentRow[] = [
      { id: "doc1", filename: "文件A.pdf", kb_id: "kb1", file_type: "pdf" },
      { id: "doc2", filename: "数据.xlsx", kb_id: "kb1", file_type: "xlsx" },
    ];
    repos.document.getById.mockImplementation(async (id: string) =>
      documents.find((document) => document.id === id) ?? null,
    );
    repos.knowledgeBase.get.mockResolvedValue({ name: "KB1" });

    const result = await new DisplayResolver().resolveBatch(["doc1", "doc2"]);

    expect(result.doc1?.originalName).toBe("文件A.pdf");
    expect(result.doc2?.originalName).toBe("数据.xlsx");
  });

  it("uses cache for already-resolved documents", async () => {
    const document: DocumentRow = {
      id: "doc1",
      filename: "A.pdf",
      kb_id: "kb1",
      file_type: "pdf",
    };
    repos.document.getById.mockResolvedValue(document);
    repos.knowledgeBase.get.mockResolvedValue({ name: "KB" });
    const resolver = new DisplayResolver();

    await resolver.resolve("doc1");
    await resolver.resolve("doc1");

    expect(repos.document.getById).toHaveBeenCalledTimes(1);
  });
});