// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import { UploadSettings } from "../UploadSettings";
import { getUploadLimitMB } from "../../../utils/upload-limit";

const toastSuccess = vi.hoisted(() => vi.fn());

vi.mock("../../../hooks/useToast", () => ({
  useToast: () => ({ success: toastSuccess }),
}));

function createStorageStub(): Storage {
  const values = new Map<string, string>();
  return {
    get length() { return values.size; },
    clear: () => values.clear(),
    getItem: (key) => values.get(key) ?? null,
    key: (index) => Array.from(values.keys())[index] ?? null,
    removeItem: (key) => { values.delete(key); },
    setItem: (key, value) => { values.set(key, String(value)); },
  };
}

describe("UploadSettings", () => {
  beforeEach(() => {
    vi.stubGlobal("localStorage", createStorageStub());
    toastSuccess.mockClear();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("persists a custom limit and displays the oversized-upload warning", () => {
    render(<UploadSettings />);

    expect(screen.getByRole("note")).toHaveTextContent(/超过默认 256MB 后/);
    expect(screen.getByRole("note")).toHaveTextContent(/内存占用会上升/);

    fireEvent.change(screen.getByLabelText("单文件上传上限（MB）"), { target: { value: "512" } });
    fireEvent.click(screen.getByRole("button", { name: "保存上传限制" }));

    expect(getUploadLimitMB()).toBe(512);
    expect(localStorage.getItem("deepanalyze-upload-limit-mb")).toBe("512");
    expect(toastSuccess).toHaveBeenCalledWith("当前浏览器的单文件上传上限已设置为 512MB");
  });

  it("rejects invalid input and restores the default", () => {
    render(<UploadSettings />);
    const input = screen.getByLabelText("单文件上传上限（MB）");

    fireEvent.change(input, { target: { value: "2049" } });
    fireEvent.click(screen.getByRole("button", { name: "保存上传限制" }));
    expect(screen.getByRole("alert")).toHaveTextContent("请输入 1–2048MB 之间的整数");
    expect(getUploadLimitMB()).toBe(256);

    fireEvent.change(input, { target: { value: "512" } });
    fireEvent.click(screen.getByRole("button", { name: "保存上传限制" }));
    fireEvent.click(screen.getByRole("button", { name: "恢复默认 256MB" }));
    expect(getUploadLimitMB()).toBe(256);
    expect(input).toHaveValue(256);
  });
});
