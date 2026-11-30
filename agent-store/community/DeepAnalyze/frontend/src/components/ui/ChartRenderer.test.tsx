// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { ChartRenderer } from "./ChartRenderer";

const echartsMock = vi.hoisted(() => ({
  setOption: vi.fn(),
  init: vi.fn(),
}));

vi.mock("echarts", () => ({
  init: echartsMock.init,
}));

describe("ChartRenderer", () => {
  beforeEach(() => {
    echartsMock.setOption.mockReset();
    echartsMock.init.mockReset();
    echartsMock.init.mockReturnValue({ setOption: echartsMock.setOption, resize: vi.fn(), dispose: vi.fn() });
  });

  it("renders a valid option", () => {
    render(<ChartRenderer option={'{"series":[{"type":"graph"}]}'} />);

    expect(echartsMock.setOption).toHaveBeenCalledWith({ series: [{ type: "graph" }] }, true);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("recovers the configured drawing height when an invalid option becomes valid", () => {
    let drawingHeight = 0;
    echartsMock.init.mockImplementation((container: HTMLElement, _theme: unknown, options?: { height?: number }) => {
      drawingHeight = options?.height ?? Number.parseFloat(container.style.height);
      return { setOption: echartsMock.setOption, resize: vi.fn(), dispose: vi.fn() };
    });
    const { rerender, container } = render(<ChartRenderer option="{invalid" height={420} />);
    expect(container.lastElementChild).toHaveStyle({ height: "0px" });
    rerender(<ChartRenderer option='{"series":[{"type":"bar","data":[1]}]}' height={420} />);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(drawingHeight).toBe(420);
    expect(container.lastElementChild).toHaveStyle({ height: "420px" });
    expect(echartsMock.setOption).toHaveBeenCalled();
  });

  it("shows a message instead of an empty area when the option is not JSON", () => {
    render(<ChartRenderer option="{not json" />);

    expect(screen.getByRole("alert")).toHaveTextContent("图表配置不是合法的 JSON");
    expect(echartsMock.init).not.toHaveBeenCalled();
  });

  it("accepts options that keep their series under options or media", () => {
    const timeline = { timeline: { data: ["a"] }, options: [{ series: [{ type: "bar", data: [1] }] }] };
    const responsive = { xAxis: {}, yAxis: {}, media: [{ option: { series: [{ type: "bar", data: [1] }] } }] };

    for (const option of [timeline, responsive]) {
      echartsMock.setOption.mockClear();
      const { unmount } = render(<ChartRenderer option={JSON.stringify(option)} />);
      expect(echartsMock.setOption).toHaveBeenCalledWith(option, true);
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
      unmount();
    }
  });

  it("shows a message when the JSON has no series", () => {
    render(<ChartRenderer option={'{"nodes":[],"edges":[]}'} />);

    expect(screen.getByRole("alert")).toHaveTextContent("没有 series");
    expect(echartsMock.init).not.toHaveBeenCalled();
  });

  it("shows a message when ECharts rejects the option", () => {
    echartsMock.setOption.mockImplementation(() => {
      throw new Error("rejected");
    });
    render(<ChartRenderer option={'{"series":[{"type":"nope"}]}'} />);

    expect(screen.getByRole("alert")).toHaveTextContent("不是有效的 ECharts option");
  });
});
