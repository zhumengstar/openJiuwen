"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const { generateAgentFolders, resolveAgentRoot } = require("../bridge/generate-agent-folders");

test("prefers JIUWENSWARM_JAVA_DATA_DIR over JIUWENSWARM_ROOT", () => {
  const found = resolveAgentRoot(
    { JIUWENSWARM_JAVA_DATA_DIR: "/data", JIUWENSWARM_ROOT: "/root" },
    (candidate) => candidate === path.resolve("/data", "agent"),
  );
  assert.equal(found, path.resolve("/data", "agent"));
});

test("generates deterministic data and deduplicates language variants", (context) => {
  const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "jiuwenswarm-node-test-"));
  context.after(() => fs.rmSync(temporary, { recursive: true, force: true }));
  const agentRoot = path.join(temporary, "agent");
  const workspace = path.join(agentRoot, "workspace");
  fs.mkdirSync(path.join(workspace, "memory"), { recursive: true });
  fs.writeFileSync(path.join(workspace, "AGENT_ZH.md"), "zh");
  fs.writeFileSync(path.join(workspace, "AGENT_EN.md"), "en");
  fs.writeFileSync(path.join(workspace, "memory", "note.txt"), "note");

  const first = generateAgentFolders({ agentRoot });
  const firstJson = fs.readFileSync(first.outputPath, "utf8");
  const second = generateAgentFolders({ agentRoot });
  const secondJson = fs.readFileSync(second.outputPath, "utf8");

  assert.equal(firstJson, secondJson);
  assert.equal(first.folderData.workspace.filter((item) => item.name === "AGENT.md").length, 1);
  assert.ok(firstJson.endsWith("\n"));
  assert.equal(fs.readdirSync(workspace).filter((name) => name.endsWith(".tmp")).length, 0);
});
