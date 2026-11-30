// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - ChartRenderer
// Renders ECharts charts from a JSON option string.
// =============================================================================

import { useEffect, useRef, useState } from "react";
import * as echarts from "echarts";
import { logErrorOutput } from '../../../../src/utils/logger.js';


/** ECharts 配置里能画出内容的顶层字段；一个都没有时 ECharts 不报错，只画空白。 */
const DRAWABLE_OPTION_KEYS = ["series", "baseOption", "options", "media", "graphic"];

interface ChartRendererProps {
  /** ECharts option as a JSON string or parsed object */
  option: string | Record<string, unknown>;
  /** Height of the chart container (default: 350px) */
  height?: number;
}

export function ChartRenderer({ option, height = 350 }: ChartRendererProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const chartRef = useRef<echarts.ECharts | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!containerRef.current) { return; }

    // Parse option before initializing: invalid JSON shows a message instead of an empty chart area
    let parsed;
    try {
      parsed = typeof option === "string" ? JSON.parse(option) : option;
    } catch (err) {
      logErrorOutput("Failed to parse chart option:", err);
      setError("图表配置不是合法的 JSON，无法绘制");
      return;
    }
    if (!parsed || typeof parsed !== "object" || !DRAWABLE_OPTION_KEYS.some((key) => key in parsed)) {
      setError("图表配置里没有 series，不是 ECharts option，无法绘制");
      return;
    }
    setError(null);

    // Initialize chart
    // The previous error render may still have a zero-height container until
    // setError(null) commits. Give ECharts the intended drawing height now.
    const chart = echarts.init(containerRef.current, undefined, { height });
    chartRef.current = chart;
    try {
      chart.setOption(parsed, true);
    } catch (err) {
      logErrorOutput("Failed to set chart option:", err);
      setError("图表配置不是有效的 ECharts option，无法绘制");
    }

    // Handle window resize
    const handleResize = () => chart.resize();
    window.addEventListener("resize", handleResize);

    return () => {
      window.removeEventListener("resize", handleResize);
      chart.dispose();
      chartRef.current = null;
    };
  }, [option, height]);

  return (
    <>
      {error && (
        <div role="alert" style={{ padding: "var(--space-2)", fontSize: "var(--text-sm)", color: "var(--error)" }}>
          {error}
        </div>
      )}
      <div
        ref={containerRef}
        style={{ width: "100%", height: error ? 0 : height }}
      />
    </>
  );
}
