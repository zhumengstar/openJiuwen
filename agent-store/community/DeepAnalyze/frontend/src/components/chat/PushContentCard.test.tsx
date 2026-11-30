// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { PushContentCard } from "./PushContentCard";
import type { PushedContent } from "../../types/index";

vi.mock("../ui/ChartRenderer", () => ({
  ChartRenderer: ({ option }: { option: string }) => <div data-testid="chart-renderer">{option}</div>,
}));

function card(overrides: Partial<PushedContent>): PushedContent {
  return { type: "text", title: "卡片", data: "", ...overrides };
}

describe("PushContentCard collapsed preview", () => {
  afterEach(() => { localStorage.removeItem("da_access_token"); });

  it("authenticates a native download but does not leak its token to an external URL", () => {
    localStorage.setItem("da_access_token", "synthetic-push-token");
    const { rerender } = render(<PushContentCard item={card({
      type: "file", title: "Synthetic archive", data: "", fileName: "report.zip", downloadUrl: "/api/sessions/s/output/report.zip",
    })} />);
    expect(new URL(screen.getByRole("link").getAttribute("href")!, window.location.origin).searchParams.get("token")).toBe("synthetic-push-token");
    const external = "https://third-party.example/report.zip";
    rerender(<PushContentCard item={card({ type: "file", title: "External archive", data: "", downloadUrl: external })} />);
    expect(screen.getByRole("link")).toHaveAttribute("href", external);
  });
  it("shows a preview of long code when collapsed and expands from the footer", () => {
    const data = "a".repeat(6000);
    render(<PushContentCard item={card({ type: "code", title: "脚本", data })} />);

    expect(screen.getByText("a".repeat(5000))).toBeInTheDocument();
    const expand = screen.getByTestId("push-content-expand");
    expect(expand).toHaveTextContent("展开查看完整内容（共 6000 字）");

    fireEvent.click(expand);
    expect(screen.getByText(data)).toBeInTheDocument();
    expect(screen.queryByTestId("push-content-expand")).not.toBeInTheDocument();
  });

  it("shows 20 data rows of a long table when collapsed", () => {
    // 超过 2000 字的表格缺省折叠（更短的表格缺省展开）
    const rows = Array.from({ length: 25 }, (_, i) => `name${i},${"x".repeat(100)}`);
    render(<PushContentCard item={card({ type: "table", title: "表", data: ["名称,值", ...rows].join("\n") })} />);

    expect(screen.getByText("name19")).toBeInTheDocument();
    expect(screen.queryByText("name20")).not.toBeInTheDocument();
    expect(screen.getByTestId("push-content-expand")).toHaveTextContent("共 25 行");
  });

  it("keeps short content visible without a collapse toggle", () => {
    render(<PushContentCard item={card({ type: "text", title: "短文本", data: "只有一行" })} />);

    fireEvent.click(screen.getByText("短文本"));
    expect(screen.getByText("只有一行")).toBeInTheDocument();
    expect(screen.queryByTestId("push-content-expand")).not.toBeInTheDocument();
  });

  it("renders a large chart expanded by default", () => {
    const option = JSON.stringify({ series: [{ type: "graph", layout: "force", data: Array(400).fill({ name: "节点" }) }] });
    expect(option.length).toBeGreaterThan(2000);
    render(<PushContentCard item={card({ type: "chart", title: "关系网络", data: option })} />);

    expect(screen.getByTestId("chart-renderer")).toBeInTheDocument();
  });

  it("shows the body of a file push and keeps its download button", () => {
    render(<PushContentCard item={card({
      type: "file",
      title: "报告",
      data: "纯文本报告正文",
      fileName: "report.txt",
      fileSize: 21,
      mimeType: "text/plain",
      downloadUrl: "/api/sessions/s1/output/report.txt",
    })} />);

    expect(screen.getByText("纯文本报告正文")).toBeInTheDocument();
    expect(screen.getByTestId("push-content-download")).toHaveTextContent("下载报告");
  });

  it("shows the file box for a file push without a body", () => {
    render(<PushContentCard item={card({
      type: "file",
      title: "压缩包",
      fileName: "data.zip",
      fileSize: 2048,
      mimeType: "application/zip",
      downloadUrl: "/api/sessions/s1/output/data.zip",
    })} />);

    expect(screen.getByRole("link")).toHaveAttribute("href", "/api/sessions/s1/output/data.zip");
  });

  it("does not render a collapsed image card", () => {
    render(<PushContentCard item={card({ type: "image", title: "图片", data: "x".repeat(3000) })} />);

    expect(screen.queryByRole("img")).not.toBeInTheDocument();
    expect(screen.queryByTestId("push-content-expand")).not.toBeInTheDocument();
  });
});
