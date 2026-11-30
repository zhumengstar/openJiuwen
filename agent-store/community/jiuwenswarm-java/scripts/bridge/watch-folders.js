#!/usr/bin/env node
"use strict";

const chokidar = require("chokidar");
const { generateAgentFolders, resolveAgentRoot } = require("./generate-agent-folders");

function createDebouncedGenerator(generate, delayMs = 250) {
  let timer = null;
  let closed = false;
  const schedule = () => {
    if (closed) return;
    if (timer) clearTimeout(timer);
    timer = setTimeout(() => {
      timer = null;
      try {
        generate();
      } catch (error) {
        console.error(`重建 agent-data.json 失败: ${error.message}`);
      }
    }, delayMs);
  };
  schedule.close = () => {
    closed = true;
    if (timer) clearTimeout(timer);
    timer = null;
  };
  return schedule;
}

function watchAgentFolders(options = {}) {
  const agentRoot = options.agentRoot || resolveAgentRoot(options.environment);
  if (!agentRoot) throw new Error("无法定位需要监听的 agent 目录");
  const generate = options.generate || (() => generateAgentFolders({ agentRoot }));
  generate();
  const schedule = createDebouncedGenerator(generate, options.delayMs || 250);
  const watcher = chokidar.watch(agentRoot, { persistent: true, ignoreInitial: true });
  watcher.on("add", schedule).on("addDir", schedule).on("unlink", schedule).on("unlinkDir", schedule);
  watcher.on("error", (error) => console.error(`agent 目录监听失败: ${error.message}`));
  return {
    agentRoot,
    async close() {
      schedule.close();
      await watcher.close();
    },
  };
}

if (require.main === module) {
  try {
    const active = watchAgentFolders();
    console.log(`正在监听 agent 目录的变化: ${active.agentRoot}`);
    const stop = async () => {
      await active.close();
      process.exit(0);
    };
    process.once("SIGINT", stop);
    process.once("SIGTERM", stop);
  } catch (error) {
    console.error(`启动目录监听失败: ${error.message}`);
    process.exitCode = 1;
  }
}

module.exports = { createDebouncedGenerator, watchAgentFolders };
