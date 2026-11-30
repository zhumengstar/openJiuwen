#!/usr/bin/env node
// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";

const decoder = new TextDecoder("utf-8", { fatal: true });

const textExtensions = new Set([
  ".ts",
  ".tsx",
  ".js",
  ".jsx",
  ".mjs",
  ".cjs",
  ".json",
  ".md",
  ".markdown",
  ".yml",
  ".yaml",
  ".html",
  ".css",
  ".scss",
  ".py",
  ".sh",
  ".bat",
  ".ps1",
  ".env",
  ".txt",
]);

function getChangedFiles() {
  const explicitFiles = process.argv.slice(2);
  if (explicitFiles.length > 0) {
    return explicitFiles;
  }

  const stagedFiles = execFileSync("git", ["diff", "--name-only", "--cached"], {
    encoding: "utf8",
  })
    .split(/\r?\n/)
    .filter(Boolean);

  if (stagedFiles.length > 0) {
    return stagedFiles;
  }

  return execFileSync("git", ["diff", "--name-only"], {
    encoding: "utf8",
  })
    .split(/\r?\n/)
    .filter(Boolean);
}

function hasTextExtension(filePath) {
  const normalizedPath = filePath.toLowerCase();
  const dotIndex = normalizedPath.lastIndexOf(".");
  if (dotIndex === -1) {
    return false;
  }
  return textExtensions.has(normalizedPath.slice(dotIndex));
}

function checkFile(filePath) {
  if (!hasTextExtension(filePath) || !existsSync(filePath)) {
    return null;
  }

  const buffer = readFileSync(filePath);
  const issues = [];

  if (
    buffer.length >= 3 &&
    buffer[0] === 0xef &&
    buffer[1] === 0xbb &&
    buffer[2] === 0xbf
  ) {
    issues.push("UTF-8 BOM");
  }

  let text;
  try {
    text = decoder.decode(buffer);
  } catch {
    return `${filePath}: invalid UTF-8`;
  }

  if (text.includes("﻿")) {
    issues.push("UTF-8 BOM");
  }
  if (text.includes("�")) {
    issues.push("replacement character U+FFFD");
  }

  if (issues.length === 0) {
    return null;
  }
  return `${filePath}: ${issues.join(", ")}`;
}

const files = getChangedFiles();
const problems = files
  .map((file) => checkFile(file))
  .filter((problem) => problem !== null);

if (problems.length > 0) {
  console.error("Chinese encoding check failed:");
  for (const problem of problems) {
    console.error(`  ${problem}`);
  }
  process.exit(1);
}

console.log(`Chinese encoding check passed (${files.length} file(s) checked).`);