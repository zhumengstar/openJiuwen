// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Production build script — compiles backend TypeScript AND frontend.
 *
 * Backend: dist/ directory with chunked, minified .js files (no .ts source).
 * Frontend: frontend/dist/ directory with Vite-built assets.
 *
 * Usage: bun run build.ts
 * After build, run with: bun run dist/main.js
 */

import { rmSync } from "node:fs";

// Bun.build with splitting:true does NOT clean outdir — old chunks with stale
// code persist when source changes shift chunk hashes. Clean dist/ first.
try {
  rmSync("dist", { recursive: true, force: true });
} catch {
  // dist/ may not exist yet on first build — ignore
}

// Native addon modules cannot be bundled — they must be in node_modules at runtime.
const externals = [
  "better-sqlite3",
  "sharp",
  "onnxruntime-node",
  "canvas",
  "playwright",
  "playwright-core",
  "pg-cloudflare",
];

console.log("[build] Compiling TypeScript → bundled JavaScript (no source maps)...");

const result = await Bun.build({
  entrypoints: [
    "src/main.ts",
    "src/store/migrate-cli.ts",
    "src/setup/cli-wizard.ts",
    "src/setup/emergency-reset.ts",
  ],
  outdir: "dist/",
  target: "bun",
  format: "esm",
  splitting: true,
  sourcemap: "none",
  minify: true,
  external: externals,
});

if (!result.success) {
  console.error("[build] FAILED:");
  for (const log of result.logs) {
    console.error("  ", log);
  }
  process.exit(1);
}

// Copy package.json to dist/ (needed for version detection at runtime)
await Bun.write("dist/package.json", await Bun.file("package.json").text());

console.log(`[build] Success: ${result.outputs.length} files in dist/`);
for (const output of result.outputs) {
  const sizeKB = (output.size / 1024).toFixed(1);
  console.log(`  ${output.path} (${sizeKB} KB)`);
}

// Verify no .ts files leaked into dist/
const glob = new Bun.Glob("**/*.ts");
const tsFiles = [];
for await (const path of glob.scan({ cwd: "dist/" })) {
  tsFiles.push(path);
}
if (tsFiles.length > 0) {
  console.warn(`[build] WARNING: ${tsFiles.length} .ts files found in dist/:`);
  for (const f of tsFiles.slice(0, 5)) console.warn(`  ${f}`);
} else {
  console.log("[build] Verified: no .ts source files in dist/");
}

// -----------------------------------------------------------------------
// Build frontend — ensures frontend/dist/ is fresh after build.ts completes.
// Without this, `bun run build.ts` produces fresh backend but stale frontend,
// causing bugs that are fixed in source to persist in the runtime frontend.
// -----------------------------------------------------------------------
if (!process.argv.includes('--backend-only')) {
console.log("[build] Building frontend (tsc + vite)...");
try {
  const proc = Bun.spawn(
    ["bun", "run", "build"],
    { cwd: "frontend", stdout: "inherit", stderr: "inherit" },
  );
  const exitCode = await proc.exited;
  if (exitCode !== 0) {
    console.warn(`[build] WARNING: frontend build exited with code ${exitCode}`);
    console.warn("[build]   Backend dist/ is still valid. Fix frontend errors and re-run.");
  } else {
    console.log("[build] Frontend build complete → frontend/dist/");
  }
} catch (err) {
  console.warn(`[build] WARNING: frontend build skipped (${err instanceof Error ? err.message : err})`);
  console.warn("[build]   Run manually: cd frontend && bun run build");
}
}
