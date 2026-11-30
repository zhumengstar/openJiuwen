// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// tests/image-format.test.ts
// =============================================================================
// Tests for verifyImageFormat() — the source-side gate that prevents
// OCI-format tars from entering the deploy bundle.
//
// Each test builds a synthetic tar in a temp dir using the `tar` package
// (already a dependency) so no Docker daemon or external files are needed.
// =============================================================================

import { describe, test, expect, beforeEach, afterEach } from "vitest";
import { verifyImageFormat } from "../src/lib/image-format.js";
import { create as tarCreate } from "tar";
import {
  mkdtempSync,
  writeFileSync,
  rmSync,
  mkdirSync,
  existsSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

function makeTempDir(prefix: string): string {
  return mkdtempSync(join(tmpdir(), prefix));
}

async function buildLegacyTar(outPath: string, manifest: unknown): Promise<void> {
  const work = makeTempDir("da-img-work-");
  try {
    writeFileSync(join(work, "manifest.json"), JSON.stringify(manifest));
    writeFileSync(join(work, "config.json"), "{}");
    writeFileSync(join(work, "layer1.tar.gz"), "fake-layer-1");
    writeFileSync(join(work, "layer2.tar.gz"), "fake-layer-2");
    await tarCreate(
      {
        file: outPath,
        cwd: work,
      },
      ["manifest.json", "config.json", "layer1.tar.gz", "layer2.tar.gz"],
    );
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

async function buildOciTar(outPath: string): Promise<void> {
  const work = makeTempDir("da-img-work-");
  try {
    writeFileSync(
      join(work, "oci-layout"),
      JSON.stringify({ imageLayoutVersion: "1.0.0" }),
    );
    mkdirSync(join(work, "blobs", "sha256"), { recursive: true });
    writeFileSync(
      join(work, "blobs", "sha256", "abc123def"),
      "fake-blob-content",
    );
    writeFileSync(
      join(work, "blobs", "sha256", "index.json"),
      '{"manifests":[]}',
    );
    await tarCreate({ file: outPath, cwd: work }, ["oci-layout", "blobs"]);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

async function buildRandomTar(
  outPath: string,
  files: Record<string, string>,
): Promise<void> {
  const work = makeTempDir("da-img-work-");
  try {
    for (const [name, content] of Object.entries(files)) {
      const fullPath = join(work, name);
      const parent = fullPath.slice(0, fullPath.lastIndexOf("/"));
      if (parent && !existsSync(parent)) mkdirSync(parent, { recursive: true });
      writeFileSync(fullPath, content);
    }
    await tarCreate(
      { file: outPath, cwd: work },
      Object.keys(files),
    );
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

describe("verifyImageFormat", () => {
  let dir: string;
  beforeEach(() => {
    dir = makeTempDir("da-img-test-");
  });
  afterEach(() => {
    rmSync(dir, { recursive: true, force: true });
  });

  test("accepts valid legacy docker-archive", async () => {
    const tarPath = join(dir, "good.tar");
    await buildLegacyTar(tarPath, [
      {
        Config: "config.json",
        RepoTags: ["deepanalyze/da:v1.0.3"],
        Layers: ["layer1.tar.gz", "layer2.tar.gz"],
      },
    ]);
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(true);
    expect(result.format).toBe("legacy");
    expect(result.repoTags).toEqual(["deepanalyze/da:v1.0.3"]);
    expect(result.layerCount).toBe(2);
  });

  test("rejects OCI layout (oci-layout file)", async () => {
    const tarPath = join(dir, "oci.tar");
    await buildOciTar(tarPath);
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.format).toBe("oci");
    expect(result.reason).toMatch(/OCI/);
    expect(result.reason).toMatch(/oci-layout/);
  });

  test("rejects OCI layout (blobs/ dir only)", async () => {
    const tarPath = join(dir, "blobs-only.tar");
    // OCI without oci-layout file — only blobs/ dir
    const work = makeTempDir("da-img-work-");
    try {
      mkdirSync(join(work, "blobs", "sha256"), { recursive: true });
      writeFileSync(
        join(work, "blobs", "sha256", "abc"),
        "fake",
      );
      await tarCreate({ file: tarPath, cwd: work }, ["blobs"]);
    } finally {
      rmSync(work, { recursive: true, force: true });
    }
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.format).toBe("oci");
    expect(result.reason).toMatch(/blobs\//);
  });

  test("rejects missing manifest.json", async () => {
    const tarPath = join(dir, "no-manifest.tar");
    await buildRandomTar(tarPath, {
      "readme.txt": "no manifest here",
      "config.json": "{}",
    });
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.format).toBe("unknown");
    expect(result.reason).toMatch(/manifest\.json/);
  });

  test("rejects malformed manifest.json", async () => {
    const tarPath = join(dir, "bad-json.tar");
    await buildRandomTar(tarPath, {
      "manifest.json": "{not valid json",
    });
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.format).toBe("legacy");
    expect(result.reason).toMatch(/not valid JSON/i);
  });

  test("rejects manifest as empty array", async () => {
    const tarPath = join(dir, "empty-array.tar");
    await buildRandomTar(tarPath, {
      "manifest.json": "[]",
    });
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.reason).toMatch(/non-empty array/);
  });

  test("rejects manifest as object instead of array", async () => {
    const tarPath = join(dir, "object-manifest.tar");
    await buildRandomTar(tarPath, {
      "manifest.json": JSON.stringify({ Config: "x", RepoTags: [], Layers: [] }),
    });
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.reason).toMatch(/non-empty array/);
  });

  test("rejects manifest missing required keys", async () => {
    const tarPath = join(dir, "missing-keys.tar");
    await buildLegacyTar(tarPath, [
      {
        Config: "config.json",
        // RepoTags + Layers missing
      },
    ]);
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.format).toBe("legacy");
    expect(result.reason).toMatch(/RepoTags/);
    expect(result.reason).toMatch(/Layers/);
  });

  test("rejects manifest with Layers not an array", async () => {
    const tarPath = join(dir, "bad-layers.tar");
    await buildLegacyTar(tarPath, [
      {
        Config: "config.json",
        RepoTags: ["foo:latest"],
        Layers: "not-an-array",
      },
    ]);
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.reason).toMatch(/Layers.*array/);
  });

  test("rejects non-existent file", async () => {
    const result = await verifyImageFormat(join(dir, "does-not-exist.tar"));
    expect(result.ok).toBe(false);
    expect(result.format).toBe("unknown");
    expect(result.reason).toMatch(/not found/);
  });

  test("rejects unreadable tar", async () => {
    const tarPath = join(dir, "not-a-tar.tar");
    writeFileSync(tarPath, "this is not a tar file at all");
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    expect(result.format).toBe("unknown");
    expect(result.reason).toMatch(/tar/);
  });

  test("error reason includes actionable hint for OCI format", async () => {
    const tarPath = join(dir, "oci.tar");
    await buildOciTar(tarPath);
    const result = await verifyImageFormat(tarPath);
    expect(result.ok).toBe(false);
    // Reason must tell the user how to fix it
    expect(result.reason).toMatch(/DOCKER_BUILDKIT=0|oci2legacy/);
  });
});
