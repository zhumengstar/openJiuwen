// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// src/lib/image-format.ts
// =============================================================================
// Verify a Docker image tarball uses the legacy docker-archive layout
// (manifest.json at root with Config/RepoTags/Layers). OCI layout
// (oci-layout + blobs/sha256/...) is explicitly rejected because older
// Docker daemons (< 20.10) and some 国产化 environments fail to load it.
//
// This is the source-side gate: image-packager.ts calls verifyImageFormat()
// right after `docker save` so a bad-format tar is logged + deleted and
// never makes it into the deploy bundle.
//
// The portable companion script is scripts/verify-image-format.sh
// (bash + python3, no Node/Bun required) — use it to check DA_Deploy/images/
// on machines without the da-packer toolchain.
// =============================================================================

import { t as tarList, x as tarExtract } from "tar";
import { mkdtempSync, readFileSync, rmSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

export type ImageFormat = "legacy" | "oci" | "unknown";

export interface FormatCheckResult {
  ok: boolean;
  /** Always set. */
  format: ImageFormat;
  /** Set when !ok. */
  reason?: string;
  /** Set when ok. */
  repoTags?: string[];
  /** Set when ok. */
  layerCount?: number;
}

const REQUIRED_MANIFEST_KEYS = ["Config", "RepoTags", "Layers"] as const;

/**
 * Verify a Docker image tarball uses legacy docker-archive format.
 *
 * @param tarPath absolute or relative path to the .tar file
 * @returns FormatCheckResult — ok=true means safe to ship
 */
export async function verifyImageFormat(tarPath: string): Promise<FormatCheckResult> {
  if (!existsSync(tarPath)) {
    return {
      ok: false,
      format: "unknown",
      reason: `file not found: ${tarPath}`,
    };
  }

  // Step 1: list tar entries (no extraction — cheap, works on huge tars)
  const entries = new Set<string>();
  try {
    await tarList({
      file: tarPath,
      onentry: (entry: { path: string }) => {
        // Normalize: strip leading "./"
        entries.add(entry.path.replace(/^\.\//, ""));
      },
    });
  } catch (err) {
    return {
      ok: false,
      format: "unknown",
      reason: `cannot read tar: ${(err as Error).message}`,
    };
  }

  if (entries.size === 0) {
    return {
      ok: false,
      format: "unknown",
      reason: "tar contains no entries",
    };
  }

  // Step 2: detect OCI layout explicitly (clearer error than "missing manifest")
  const hasOciLayout = entries.has("oci-layout");
  const hasBlobsDir = [...entries].some((p) => p.startsWith("blobs/"));
  if (hasOciLayout || hasBlobsDir) {
    const signals: string[] = [];
    if (hasOciLayout) signals.push("oci-layout file");
    if (hasBlobsDir) signals.push("blobs/ directory");
    return {
      ok: false,
      format: "oci",
      reason:
        `OCI image layout detected (${signals.join(" + ")}). ` +
        `Legacy docker-archive required — re-run with DOCKER_BUILDKIT=0 or convert with DA_Deploy/oci2legacy.py.`,
    };
  }

  // Step 3: legacy docker-archive requires manifest.json at root
  if (!entries.has("manifest.json")) {
    const sample = [...entries].slice(0, 5).join(", ");
    const more = entries.size > 5 ? ` (and ${entries.size - 5} more)` : "";
    return {
      ok: false,
      format: "unknown",
      reason: `manifest.json not found at tar root. Top-level entries: ${sample}${more}`,
    };
  }

  // Step 4: extract just manifest.json and validate its schema
  const tmp = mkdtempSync(join(tmpdir(), "da-img-check-"));
  try {
    await tarExtract({
      file: tarPath,
      C: tmp,
      filter: (p: string) => p.replace(/^\.\//, "") === "manifest.json",
    });

    const manifestFile = join(tmp, "manifest.json");
    if (!existsSync(manifestFile)) {
      return {
        ok: false,
        format: "legacy",
        reason: "manifest.json listed in tar but could not be extracted",
      };
    }

    let parsed: unknown;
    try {
      parsed = JSON.parse(readFileSync(manifestFile, "utf8"));
    } catch (err) {
      return {
        ok: false,
        format: "legacy",
        reason: `manifest.json is not valid JSON: ${(err as Error).message}`,
      };
    }

    if (!Array.isArray(parsed) || parsed.length === 0) {
      return {
        ok: false,
        format: "legacy",
        reason: "manifest.json must be a non-empty array (legacy docker-archive schema)",
      };
    }

    const first = parsed[0] as Record<string, unknown>;
    const missing = REQUIRED_MANIFEST_KEYS.filter((k) => !(k in first));
    if (missing.length > 0) {
      return {
        ok: false,
        format: "legacy",
        reason: `manifest.json[0] missing required keys: ${missing.join(", ")}`,
      };
    }

    const layers = first.Layers as unknown;
    if (!Array.isArray(layers)) {
      return {
        ok: false,
        format: "legacy",
        reason: "manifest.json[0].Layers must be an array",
      };
    }

    return {
      ok: true,
      format: "legacy",
      repoTags: first.RepoTags as string[],
      layerCount: layers.length,
    };
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}
