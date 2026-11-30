// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// skill-import.ts — batch skill import from .md / .json / .zip files.
//
// Parses frontmatter in three formats:
//   1. DA-native (--- yaml ---)
//   2. Claude Code (frontmatter: description, allowed-tools)
//   3. OpenClaw (frontmatter: name, description, tools)
//
// On name conflicts, caller chooses "rename" (suffix) or "overwrite"
// (bump a new version on the existing package).

import { spawn } from "node:child_process";
import { promises as fs } from "node:fs";
import path from "node:path";
import os from "node:os";
import * as skillPkg from "./skill-package.js";

export interface ParsedSkillFile {
  name: string;
  description?: string;
  content: string;
  whenToUse?: string;
  allowedTools?: string[];
  sourceFormat: "da" | "claude-code" | "openclaw" | "unknown";
}

export interface ImportConflictResolution {
  /** "rename" creates a new package with a suffixed name; "overwrite" adds a new version to the existing package. */
  onConflict: "rename" | "overwrite";
}

export interface ImportEntryResult {
  filename: string;
  status: "created" | "versioned" | "renamed" | "skipped" | "error";
  packageName?: string;
  packageId?: string;
  version?: string;
  error?: string;
}

export interface ImportSummary {
  results: ImportEntryResult[];
  created: number;
  versioned: number;
  renamed: number;
  skipped: number;
  errors: number;
}

// ─── Frontmatter parsing ────────────────────────────────────────────────────

/**
 * Parse a skill file (.md or .json) into a normalized shape.
 *
 * .md files may start with YAML frontmatter (--- ... ---). The body becomes the
 * skill content.
 *
 * .json files are parsed as a whole; we look for common keys.
 */
export function parseSkillFile(filename: string, raw: string): ParsedSkillFile {
  const ext = path.extname(filename).toLowerCase();
  if (ext === ".json") {
    return parseJsonSkill(filename, raw);
  }
  return parseMarkdownSkill(filename, raw);
}

function parseMarkdownSkill(filename: string, raw: string): ParsedSkillFile {
  const fmMatch = raw.match(/^---\r?\n([\s\S]*?)\r?\n---\r?\n?([\s\S]*)$/);
  if (!fmMatch) {
    // No frontmatter — use filename as name, body as content
    const baseName = path.basename(filename, path.extname(filename));
    return {
      name: baseName,
      content: raw,
      sourceFormat: "unknown",
    };
  }
  const [, frontmatter, body] = fmMatch;
  const fm = parseSimpleYaml(frontmatter);
  const content = body.trim();

  // Detect format by which keys are present
  let sourceFormat: ParsedSkillFile["sourceFormat"] = "da";
  if ("allowed-tools" in fm || "allowedTools" in fm) {
    sourceFormat = "claude-code";
  } else if ("tools" in fm && !("allowed-tools" in fm)) {
    sourceFormat = "openclaw";
  }

  // Extract fields across formats
  const name =
    (fm.name as string) ||
    (fm.title as string) ||
    path.basename(filename, path.extname(filename));
  const description =
    (fm.description as string) || (fm.desc as string) || undefined;
  const whenToUse =
    (fm.when_to_use as string) ||
    (fm.whenToUse as string) ||
    (description && `Use when: ${description}`) ||
    undefined;

  // Tools: "allowed-tools" (Claude Code, comma-separated string),
  // "tools" (OpenClaw, array or CSV), "allowed_tools" (DA, array)
  let allowedTools: string[] | undefined;
  const toolsRaw = fm["allowed-tools"] ?? fm.allowedTools ?? fm.tools ?? fm.allowed_tools;
  if (typeof toolsRaw === "string") {
    allowedTools = toolsRaw.split(/[,\s]+/).filter(Boolean);
  } else if (Array.isArray(toolsRaw)) {
    allowedTools = toolsRaw.map(String);
  }

  return {
    name: String(name),
    description: description ? String(description) : undefined,
    content,
    whenToUse,
    allowedTools,
    sourceFormat,
  };
}

function parseJsonSkill(filename: string, raw: string): ParsedSkillFile {
  try {
    const data = JSON.parse(raw) as Record<string, unknown>;
    const baseName = path.basename(filename, path.extname(filename));
    return {
      name: String(data.name ?? data.title ?? baseName),
      description: data.description ? String(data.description) : undefined,
      content: typeof data.content === "string" ? data.content : (data.prompt as string) ?? raw,
      whenToUse: data.when_to_use ? String(data.when_to_use) : undefined,
      allowedTools: Array.isArray(data.allowed_tools)
        ? data.allowed_tools.map(String)
        : Array.isArray(data.tools)
          ? data.tools.map(String)
          : undefined,
      sourceFormat: "da",
    };
  } catch {
    // Malformed JSON — fall back to raw content
    return {
      name: path.basename(filename, path.extname(filename)),
      content: raw,
      sourceFormat: "unknown",
    };
  }
}

/**
 * Very small YAML subset parser: supports `key: value` lines, where value can
 * be a scalar or a flow array `[a, b, c]`. Good enough for skill frontmatter.
 * We avoid a full YAML library to keep dependencies at zero.
 */
function parseSimpleYaml(src: string): Record<string, unknown> {
  const result: Record<string, unknown> = {};
  for (const line of src.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const colonIdx = trimmed.indexOf(":");
    if (colonIdx === -1) continue;
    const key = trimmed.slice(0, colonIdx).trim();
    let value = trimmed.slice(colonIdx + 1).trim();
    // Strip surrounding quotes
    if ((value.startsWith('"') && value.endsWith('"')) ||
        (value.startsWith("'") && value.endsWith("'"))) {
      value = value.slice(1, -1);
    }
    // Flow array: [a, b, c]
    if (value.startsWith("[") && value.endsWith("]")) {
      const inner = value.slice(1, -1).trim();
      if (inner) {
        result[key] = inner.split(",").map((s) => s.trim().replace(/^["']|["']$/g, "")).filter(Boolean);
      } else {
        result[key] = [];
      }
      continue;
    }
    result[key] = value;
  }
  return result;
}

// ─── ZIP extraction ─────────────────────────────────────────────────────────

/**
 * Extract a ZIP file to a temp directory using the system `unzip` command.
 * Returns the path to the extracted directory.
 *
 * Falls back gracefully if unzip is not installed — the caller can detect
 * .zip without extraction and report an error.
 */
export async function extractZip(zipPath: string): Promise<string> {
  const outDir = await fs.mkdtemp(path.join(os.tmpdir(), "skill-import-"));
  // Try `unzip` first (most common on Linux/macOS)
  const res = await new Promise<{ ok: boolean; stderr: string }>((resolve) => {
    const child = spawn("unzip", ["-o", zipPath, "-d", outDir], {
      stdio: ["ignore", "ignore", "pipe"],
    });
    let stderr = "";
    child.stderr?.on("data", (b: Buffer) => { stderr += b.toString(); });
    child.on("error", () => resolve({ ok: false, stderr: "unzip not available" }));
    child.on("close", (code) => resolve({ ok: code === 0, stderr }));
  });
  if (!res.ok) {
    throw new Error(`ZIP extraction failed (is 'unzip' installed?): ${res.stderr}`);
  }
  return outDir;
}

/** Recursively walk a directory and return all file paths. */
async function walkDir(dir: string, out: string[] = []): Promise<string[]> {
  const entries = await fs.readdir(dir, { withFileTypes: true });
  for (const e of entries) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) {
      await walkDir(full, out);
    } else if (e.isFile()) {
      out.push(full);
    }
  }
  return out;
}

// ─── Main import function ───────────────────────────────────────────────────

export interface ImportSkillInput {
  /** Files to import: filename + raw content. */
  files: Array<{ filename: string; content: string }>;
  scope: "system" | "org" | "user";
  orgId?: string | null;
  authorId: string;
  conflictResolution: ImportConflictResolution;
}

export async function importSkills(input: ImportSkillInput): Promise<ImportSummary> {
  const results: ImportEntryResult[] = [];
  let created = 0, versioned = 0, renamed = 0, skipped = 0, errors = 0;

  for (const file of input.files) {
    try {
      const parsed = parseSkillFile(file.filename, file.content);

      // Check for existing package by name (exact match within same scope)
      const existing = await findPackageByName(parsed.name, input.scope, input.orgId ?? null);

      if (existing) {
        if (input.conflictResolution.onConflict === "overwrite") {
          // Add a new version to the existing package
          const version = await skillPkg.createVersion({
            package_id: existing.id,
            version: nextVersionLabel(),
            content: parsed.content,
            when_to_use: parsed.whenToUse,
            allowed_tools: parsed.allowedTools,
            created_by: input.authorId,
            change_summary: `Imported from ${file.filename}`,
            autoPublish: true,
          });
          versioned++;
          results.push({
            filename: file.filename,
            status: "versioned",
            packageName: existing.name,
            packageId: existing.id,
            version: version.version,
          });
          continue;
        }
        // rename: create new package with suffixed name
        const newName = `${parsed.name} (imported-${Date.now().toString().slice(-6)})`;
        const pkg = await skillPkg.createPackage({
          name: newName,
          description: parsed.description,
          scope: input.scope,
          orgId: input.orgId,
          authorId: input.authorId,
        });
        await skillPkg.createVersion({
          package_id: pkg.id,
          version: "1.0.0",
          content: parsed.content,
          when_to_use: parsed.whenToUse,
          allowed_tools: parsed.allowedTools,
          created_by: input.authorId,
          change_summary: `Imported from ${file.filename}`,
          autoPublish: true,
        });
        renamed++;
        results.push({
          filename: file.filename,
          status: "renamed",
          packageName: newName,
          packageId: pkg.id,
        });
        continue;
      }

      // No conflict: create new package + version
      const pkg = await skillPkg.createPackage({
        name: parsed.name,
        description: parsed.description,
        scope: input.scope,
        orgId: input.orgId,
        authorId: input.authorId,
      });
      await skillPkg.createVersion({
        package_id: pkg.id,
        version: "1.0.0",
        content: parsed.content,
        when_to_use: parsed.whenToUse,
        allowed_tools: parsed.allowedTools,
        created_by: input.authorId,
        change_summary: `Imported from ${file.filename}`,
        autoPublish: true,
      });
      created++;
      results.push({
        filename: file.filename,
        status: "created",
        packageName: parsed.name,
        packageId: pkg.id,
      });
    } catch (err) {
      errors++;
      results.push({
        filename: file.filename,
        status: "error",
        error: err instanceof Error ? err.message : String(err),
      });
    }
  }

  return { results, created, versioned, renamed, skipped, errors };
}

async function findPackageByName(
  name: string,
  scope: "system" | "org" | "user",
  orgId: string | null,
): Promise<skillPkg.SkillPackage | null> {
  const result = await skillPkg.listPackagesForUser("__import_bot__", orgId, {
    search: name,
    limit: 50,
  });
  // listPackagesForUser filters by scope visibility, so we just need a name match
  // within the right scope. The "search" is ILIKE so check for exact match.
  const exact = result.items.find(
    (r: skillPkg.SkillPackage) => r.name === name && r.scope === scope,
  );
  return exact ?? null;
}

function nextVersionLabel(): string {
  const now = new Date();
  return `imported.${now.getFullYear()}${String(now.getMonth() + 1).padStart(2, "0")}${String(now.getDate()).padStart(2, "0")}.${now.getTime() % 100000}`;
}

export { walkDir };
