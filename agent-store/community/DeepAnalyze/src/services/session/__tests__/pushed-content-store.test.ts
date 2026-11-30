import { createHash } from "node:crypto";
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterAll, describe, expect, it } from "vitest";
import { getSessionOutputDir } from "../session-paths.js";
import { materializePushedContentCard, sanitizePushedContentFileName } from "../pushed-content-store.js";

const testRoot = mkdtempSync(join(tmpdir(), "da-pushed-content-store-"));
const sessionId = "session-test";
const outputDir = getSessionOutputDir(testRoot, sessionId);

function card(data: string, overrides: Record<string, unknown> = {}) {
  return {
    type: "file",
    title: "测试报告",
    data,
    dataLength: data.length,
    fileName: "报告.md",
    fileSize: 1,
    mimeType: "text/markdown",
    downloadUrl: "/api/sessions/java-session/output/report.md",
    ...overrides,
  };
}

afterAll(() => { rmSync(testRoot, { recursive: true, force: true }); });

describe("pushed content materialization", () => {
  it("writes complete UTF-8 text and returns the current TS session URL", () => {
    const data = "# 报告\n\n远程下载验证 ✅\n";
    const result = materializePushedContentCard(card(data), sessionId, testRoot);
    const bytes = Buffer.from(data, "utf8");
    const stored = readFileSync(join(outputDir, "报告.md"));

    expect(stored.equals(bytes)).toBe(true);
    expect(createHash("sha256").update(stored).digest("hex")).toBe(createHash("sha256").update(bytes).digest("hex"));
    expect(result).toMatchObject({
      data,
      fileName: "报告.md",
      fileSize: bytes.byteLength,
      downloadUrl: `/api/sessions/${sessionId}/output/${encodeURIComponent("报告.md")}`,
    });
  });

  it("reuses identical content but never overwrites a same-name file with different content", () => {
    const first = materializePushedContentCard(card("first", { fileName: "same.md" }), sessionId, testRoot);
    const duplicate = materializePushedContentCard(card("first", { fileName: "same.md" }), sessionId, testRoot);
    const second = materializePushedContentCard(card("second", { fileName: "same.md" }), sessionId, testRoot);

    expect(duplicate.downloadUrl).toBe(first.downloadUrl);
    expect(second.fileName).toMatch(/^same\.[a-f0-9]{12}\.md$/);
    expect(readFileSync(join(outputDir, "same.md"), "utf8")).toBe("first");
    expect(readFileSync(join(outputDir, second.fileName!), "utf8")).toBe("second");
    expect(readdirSync(outputDir).filter(name => name.startsWith("same")).length).toBe(2);
  });

  it("sanitizes traversal, Windows-invalid and reserved names", () => {
    expect(sanitizePushedContentFileName("../../报告:最终版?.md")).toBe(".._.._报告_最终版_.md");
    expect(sanitizePushedContentFileName("CON")).toBe("_CON");
    expect(sanitizePushedContentFileName("..")).toBe("pushed-content.txt");

    const result = materializePushedContentCard(card("safe", { fileName: "..\\..\\evil.md" }), sessionId, testRoot);
    expect(result.fileName).toBe(".._.._evil.md");
    expect(existsSync(join(testRoot, "evil.md"))).toBe(false);
    expect(readFileSync(join(outputDir, result.fileName!), "utf8")).toBe("safe");
  });

  it("bounds the complete file name by UTF-8 bytes without splitting characters", () => {
    const fileName = sanitizePushedContentFileName(`${"报告".repeat(100)}.md`);

    expect(Buffer.byteLength(fileName, "utf8")).toBeLessThanOrEqual(160);
    expect(fileName.endsWith(".md")).toBe(true);
    expect(fileName).not.toContain("\uFFFD");
  });

  it("does not fabricate downloads for truncated, binary or non-text payloads", () => {
    const truncated = materializePushedContentCard(card("short", { fileName: "truncated.md", dataLength: 100 }), sessionId, testRoot);
    const binary = materializePushedContentCard(card("a\0b", { fileName: "binary.md" }), sessionId, testRoot);
    const image = materializePushedContentCard(card("not-an-image", { fileName: "image.png", mimeType: "image/png" }), sessionId, testRoot);

    expect(truncated.downloadUrl).toBeUndefined();
    expect(truncated.fileSize).toBeUndefined();
    expect(binary.downloadUrl).toBe(card("a\0b").downloadUrl);
    expect(image.downloadUrl).toBe(card("x").downloadUrl);
    expect(existsSync(join(outputDir, "truncated.md"))).toBe(false);
    expect(existsSync(join(outputDir, "binary.md"))).toBe(false);
    expect(existsSync(join(outputDir, "image.png"))).toBe(false);
  });

  it("keeps the visible card but removes stale download fields when writing fails", () => {
    const blockedSession = "blocked-session";
    const sessionRoot = join(testRoot, "sessions", blockedSession);
    // A file where the session directory must be created forces mkdir to fail.
    writeFileSync(sessionRoot, "not a directory");

    const result = materializePushedContentCard(card("visible body"), blockedSession, testRoot);
    expect(result.data).toBe("visible body");
    expect(result.downloadUrl).toBeUndefined();
    expect(result.fileSize).toBeUndefined();
  });
});
