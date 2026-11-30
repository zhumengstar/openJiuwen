#!/usr/bin/env node
"use strict";

const fs = require("fs");
const path = require("path");

function resolveAgentRoot(environment = process.env, exists = fs.existsSync) {
  const candidates = [];
  if (environment.JIUWENSWARM_JAVA_DATA_DIR) {
    candidates.push(path.resolve(environment.JIUWENSWARM_JAVA_DATA_DIR, "agent"));
  }
  if (environment.JIUWENSWARM_ROOT) {
    candidates.push(path.resolve(environment.JIUWENSWARM_ROOT, "agent"));
  }
  candidates.push(path.resolve(__dirname, "../../jiuwenswarm-resources/src/main/resources/agent"));
  return candidates.find((candidate) => exists(candidate)) || "";
}

function normalizeLanguageSuffix(name) {
  const lastDot = name.lastIndexOf(".");
  if (lastDot === -1) return name;
  const stem = name.slice(0, lastDot);
  const extension = name.slice(lastDot);
  if (!/^\.mdx?$/i.test(extension)) return name;
  if (stem.toLowerCase().endsWith("_zh") || stem.toLowerCase().endsWith("_en")) {
    return stem.slice(0, -3) + extension;
  }
  return name;
}

function collectFolderData(agentRoot) {
  const rootFolderKey = "__root__";
  const folderData = {};
  const seenPaths = {};

  function addFile(folderKey, relativeFilePath) {
    const displayName = normalizeLanguageSuffix(path.basename(relativeFilePath));
    const relativeFolderPath = path.dirname(relativeFilePath);
    const displayPath = relativeFolderPath === "."
      ? `agent/${displayName}`
      : `agent/${relativeFolderPath.replace(/\\/g, "/")}/${displayName}`;
    if (!seenPaths[folderKey]) seenPaths[folderKey] = new Set();
    if (seenPaths[folderKey].has(displayPath)) return;
    seenPaths[folderKey].add(displayPath);
    if (!folderData[folderKey]) folderData[folderKey] = [];
    folderData[folderKey].push({
      name: displayName,
      path: displayPath,
      isMarkdown: /\.mdx?$/i.test(relativeFilePath),
    });
  }

  function walk(absoluteDirectory, relativeDirectory = "") {
    const entries = fs.readdirSync(absoluteDirectory, { withFileTypes: true });
    for (const entry of entries) {
      if (entry.name.startsWith(".")) continue;
      const absoluteEntry = path.join(absoluteDirectory, entry.name);
      const relativeEntry = relativeDirectory
        ? path.join(relativeDirectory, entry.name)
        : entry.name;
      if (entry.isDirectory()) {
        walk(absoluteEntry, relativeEntry);
      } else if (entry.isFile() && relativeEntry !== "workspace/agent-data.json") {
        const relativeFolder = path.dirname(relativeEntry);
        addFile(relativeFolder === "." ? rootFolderKey : relativeFolder.replace(/\\/g, "/"), relativeEntry);
      }
    }
  }

  walk(agentRoot);
  return Object.keys(folderData).sort().reduce((result, folder) => {
    result[folder] = folderData[folder].slice().sort((left, right) => left.path.localeCompare(right.path));
    return result;
  }, {});
}

function writeJsonAtomically(outputPath, value) {
  fs.mkdirSync(path.dirname(outputPath), { recursive: true });
  const temporary = `${outputPath}.${process.pid}.${Date.now()}.tmp`;
  try {
    fs.writeFileSync(temporary, JSON.stringify(value, null, 2) + "\n", { encoding: "utf8", mode: 0o644 });
    fs.renameSync(temporary, outputPath);
  } finally {
    if (fs.existsSync(temporary)) fs.unlinkSync(temporary);
  }
}

function generateAgentFolders(options = {}) {
  const agentRoot = options.agentRoot || resolveAgentRoot(options.environment);
  if (!agentRoot) throw new Error("无法定位 agent 目录");
  if (!fs.statSync(agentRoot).isDirectory()) throw new Error(`agent 路径不是目录: ${agentRoot}`);
  const outputPath = options.outputPath || path.join(agentRoot, "workspace", "agent-data.json");
  const folderData = collectFolderData(agentRoot);
  writeJsonAtomically(outputPath, folderData);
  return { agentRoot, outputPath, folderData };
}

function main() {
  try {
    const result = generateAgentFolders();
    console.log(`扫描目录: ${result.agentRoot}`);
    console.log(`成功生成文件结构: ${result.outputPath}`);
    console.log(`找到的文件夹: ${Object.keys(result.folderData).length}`);
  } catch (error) {
    console.error(`生成 agent-data.json 失败: ${error.message}`);
    process.exitCode = 1;
  }
}

if (require.main === module) main();

module.exports = {
  collectFolderData,
  generateAgentFolders,
  normalizeLanguageSuffix,
  resolveAgentRoot,
  writeJsonAtomically,
};
