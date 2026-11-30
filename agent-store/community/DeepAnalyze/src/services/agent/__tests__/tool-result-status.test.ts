import { describe, expect, it } from "vitest";
import { isToolResultError } from "../tool-result-status.js";

describe("isToolResultError", () => {
  it("treats pushed content as successful even when report text mentions errors", () => {
    const result = {
      pushed: true,
      data: "报告中出现 error、失败和异常，但这些都是业务内容",
    };
    expect(isToolResultError(result)).toBe(false);
  });

  it("treats quality warnings as non-fatal", () => {
    const result = {
      pushed: true,
      qualityWarning: "内容长度与标题不匹配",
    };
    expect(isToolResultError(result)).toBe(false);
  });

  it("detects structured failures", () => {
    expect(isToolResultError({ error: "No data provided" })).toBe(true);
    expect(isToolResultError({ pushed: false, error: "File is empty" })).toBe(true);
    expect(isToolResultError('{"pushed":false,"error":"File is empty"}')).toBe(true);
  });

  it("only accepts legacy plain-text errors at the top level", () => {
    expect(isToolResultError("error: command failed")).toBe(true);
    expect(isToolResultError("报告说明：error 并不代表工具失败")).toBe(false);
    expect(isToolResultError("推送失败原因分析报告")).toBe(false);
  });

  it('recognizes Java framework and MCP failures without scanning business text', () => {
    expect(isToolResultError('Tool execution error: validate data with schema failed')).toBe(true);
    expect(isToolResultError({isError:true,content:[{text:'synthetic failure'}]})).toBe(true);
    expect(isToolResultError({isError:true},'completed')).toBe(true);
    expect(isToolResultError('Error budget report: no tool failure')).toBe(false);
    expect(isToolResultError('opaque result','failed')).toBe(true);
    expect(isToolResultError('An incident report discusses Tool execution error and 失败')).toBe(false);
    expect(isToolResultError({pushed:true,data:'{"error":"described incident"}'})).toBe(false);
  });
});
