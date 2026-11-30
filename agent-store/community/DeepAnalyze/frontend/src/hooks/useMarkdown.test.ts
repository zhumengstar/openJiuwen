import { describe, expect, it } from "vitest";
import { renderMarkdown } from "./useMarkdown";

describe("renderMarkdown", () => {
  it("preserves a JSON payload glued to the opening code fence", () => {
    const html = renderMarkdown(
      '工具调用完成：\n\n```json{"result":"synthetic_plugin_execution_ok"}\n```',
    );

    expect(html).toContain("language-json");
    expect(html).toContain("synthetic_plugin_execution_ok");
  });

  it("keeps rendering well-formed JSON code fences", () => {
    const html = renderMarkdown('```json\n{"result":"ok"}\n```');

    expect(html).toContain("language-json");
    expect(html).toContain("result");
    expect(html).toContain("ok");
  });
});
