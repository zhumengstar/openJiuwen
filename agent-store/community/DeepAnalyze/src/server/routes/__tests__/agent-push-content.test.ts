// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from "vitest";
import {
  buildPushedContentCard,
  buildPushedContentCardFromEvent,
  buildPushedFileCard,
  parseJsonRecord,
} from "../agent-push-content.js";

describe("agent push content helpers", () => {
  it("parses only JSON object strings", () => {
    expect(parseJsonRecord("{\"pushed\":true}")).toEqual({ pushed: true });
    expect(parseJsonRecord("[1,2]")).toBeNull();
    expect(parseJsonRecord("\"text\"")).toBeNull();
    expect(parseJsonRecord("not-json")).toBeNull();
  });

  it("builds a content card from a JSON string tool result", () => {
    expect(buildPushedContentCard(JSON.stringify({
      pushed: true,
      type: "report",
      title: "报告",
      data: "# 内容",
      dataLength: 4,
      format: "markdown",
      timestamp: "2026-10-22T00:00:00Z",
      filePath: "tmp/report.md",
      autoPushed: true,
    }))).toEqual({
      type: "report",
      title: "报告",
      data: "# 内容",
      dataLength: 4,
      format: "markdown",
      timestamp: "2026-10-22T00:00:00Z",
      filePath: "tmp/report.md",
      autoPushed: true,
    });
  });

  it("keeps download fields on a content card built from a tool result", () => {
    const card = buildPushedContentCard({
      pushed: true,
      type: "file",
      title: "报告",
      data: "# 内容",
      filePath: "report.md",
      fileName: "report.md",
      fileSize: 8,
      mimeType: "text/markdown",
      downloadUrl: "/api/sessions/s1/output/report.md",
    });
    expect(card).toMatchObject({
      type: "file",
      data: "# 内容",
      filePath: "report.md",
      fileName: "report.md",
      fileSize: 8,
      mimeType: "text/markdown",
      downloadUrl: "/api/sessions/s1/output/report.md",
    });
    // 同一次推送的推送事件生成的文件卡与它的下载地址相同，按下载地址去重能认成同一张
    expect(buildPushedContentCardFromEvent({
      type: "push_content",
      pushType: "file",
      title: "报告",
      fileName: "report.md",
      fileSize: 8,
      mimeType: "text/markdown",
      downloadUrl: "/api/sessions/s1/output/report.md",
    })?.downloadUrl).toBe(card?.downloadUrl);
    expect(buildPushedContentCard({ pushed: true, type: "markdown", title: "t", data: "x" })).not.toHaveProperty("downloadUrl");
  });

  it("builds a file card and preserves autoPushed", () => {
    expect(buildPushedFileCard({
      pushed: true,
      title: "下载",
      fileName: "report.md",
      fileSize: 12,
      mimeType: "text/markdown",
      downloadUrl: "/files/report.md",
      autoPushed: true,
    })).toEqual({
      type: "file",
      title: "下载",
      fileName: "report.md",
      fileSize: 12,
      mimeType: "text/markdown",
      downloadUrl: "/files/report.md",
      timestamp: undefined,
      autoPushed: true,
    });
  });

  it("supports Java direct events and local nested push events", () => {
    expect(buildPushedContentCardFromEvent({
      type: "push_content",
      pushType: "file",
      title: "Download",
      fileName: "report.md",
      fileSize: 12,
      mimeType: "text/markdown",
      downloadUrl: "/files/report.md",
      autoPushed: true,
    })).toEqual({
      type: "file",
      title: "Download",
      fileName: "report.md",
      fileSize: 12,
      mimeType: "text/markdown",
      downloadUrl: "/files/report.md",
      timestamp: undefined,
      autoPushed: true,
    });

    expect(buildPushedContentCardFromEvent({
      type: "push_content",
      pushType: "report",
      title: "报告",
      data: "# 内容",
      dataLength: 4,
      autoPushed: true,
    })).toMatchObject({ type: "report", title: "报告", data: "# 内容", autoPushed: true });

    expect(buildPushedContentCardFromEvent({
      type: "push_content",
      push: {
        pushType: "markdown",
        itemId: "item-1",
        title: "本地事件",
        content: "# 本地",
        metadata: { format: "markdown" },
      },
    })).toMatchObject({ type: "markdown", title: "本地事件", data: "# 本地", format: "markdown" });
  });

  it("keeps download fields from a nested push metadata (remote engine push_content)", () => {
    expect(buildPushedContentCardFromEvent({
      type: "push_content",
      push: {
        pushType: "file",
        itemId: "item-2",
        title: "案情分析报告",
        content: "# 报告正文",
        metadata: {
          fileName: "张伟等人组织卖淫案_案情分析报告.md",
          fileSize: 26827,
          mimeType: "text/markdown",
          downloadUrl: "/api/sessions/caf53c95/output/%E5%BC%A0%E4%BC%9F.md",
        },
      },
    })).toMatchObject({
      type: "file",
      title: "案情分析报告",
      data: "# 报告正文",
      fileName: "张伟等人组织卖淫案_案情分析报告.md",
      fileSize: 26827,
      mimeType: "text/markdown",
      downloadUrl: "/api/sessions/caf53c95/output/%E5%BC%A0%E4%BC%9F.md",
    });
  });

  it("falls back to top-level event download fields when push metadata omits them", () => {
    expect(buildPushedContentCardFromEvent({
      type: "push_content",
      push: {
        pushType: "file",
        itemId: "item-3",
        title: "报告",
        content: "# 内容",
        metadata: { format: "markdown" },
      },
      downloadUrl: "/api/sessions/s1/output/report.md",
      fileName: "report.md",
      fileSize: 8,
      mimeType: "text/markdown",
    })).toMatchObject({
      fileName: "report.md",
      fileSize: 8,
      mimeType: "text/markdown",
      downloadUrl: "/api/sessions/s1/output/report.md",
    });
  });
});
