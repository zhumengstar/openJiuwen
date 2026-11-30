// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.

import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";
import { createInterface } from "node:readline";

const protocolWrite = process.stdout.write.bind(process.stdout);
process.stdout.write = (chunk, encoding, callback) => {
  process.stderr.write(chunk, encoding, callback);
  return true;
};

for (const key of Object.keys(process.env)) {
  if (/(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL)/i.test(key)) {
    delete process.env[key];
  }
}

const specPath = process.argv[2];
if (!specPath) {
  throw new Error("Missing plugin runtime specification");
}
const spec = JSON.parse(readFileSync(specPath, "utf8"));
const tools = new Map();

function errorMessage(error) {
  return error instanceof Error ? error.message : String(error);
}

function jsonText(value) {
  if (value === undefined) {
    return "null";
  }
  try {
    return JSON.stringify(value) ?? "null";
  } catch (error) {
    return JSON.stringify({ error: `Tool result is not JSON serializable: ${errorMessage(error)}` });
  }
}

function textResult(value) {
  return { content: [{ type: "text", text: jsonText(value) }] };
}

function fallbackSchema() {
  return {
    type: "object",
    properties: { query: { type: "string", description: "Input to the tool" } },
    required: ["query"],
  };
}

async function loadTools() {
  for (const file of spec.modules) {
    try {
      const imported = await import(pathToFileURL(file).href);
      const tool = imported.default ?? imported.tool;
      if (!tool || typeof tool !== "object" || typeof tool.name !== "string" || !tool.name.trim()
          || typeof tool.execute !== "function") {
        throw new Error("Module does not export a valid tool");
      }
      if (tools.has(tool.name)) {
        throw new Error(`Duplicate tool name: ${tool.name}`);
      }
      tools.set(tool.name, tool);
    } catch (error) {
      console.error(`[plugin-tool-host] skipped ${file}: ${errorMessage(error)}`);
    }
  }
}

function toolDefinitions() {
  return Array.from(tools.values(), (tool) => ({
    name: tool.name,
    description: typeof tool.description === "string" ? tool.description : tool.name,
    inputSchema: tool.inputSchema && typeof tool.inputSchema === "object"
      ? tool.inputSchema
      : fallbackSchema(),
  }));
}

async function callTool(params) {
  const name = typeof params?.name === "string" ? params.name : "";
  const tool = tools.get(name);
  if (!tool) {
    return textResult({ error: `Unknown plugin tool: ${name}` });
  }
  try {
    const input = params.arguments && typeof params.arguments === "object" ? params.arguments : {};
    return textResult(await tool.execute(input));
  } catch (error) {
    return textResult({ error: `Tool "${name}" execution failed: ${errorMessage(error)}` });
  }
}

async function resultFor(message) {
  const params = message.params ?? {};
  if (message.method === "initialize") {
    return {
      protocolVersion: params.protocolVersion ?? "2024-11-05",
      capabilities: { tools: { listChanged: false } },
      serverInfo: { name: "da-plugin-tool-host", version: "1.0.0" },
    };
  }
  if (message.method === "ping") {
    return {};
  }
  if (message.method === "tools/list") {
    return { tools: toolDefinitions() };
  }
  if (message.method === "tools/call") {
    return callTool(params);
  }
  const error = new Error(`Method not found: ${message.method}`);
  error.code = -32601;
  throw error;
}

function writeResponse(id, result) {
  protocolWrite(`${JSON.stringify({ jsonrpc: "2.0", id, result })}\n`);
}

function writeError(id, error) {
  protocolWrite(`${JSON.stringify({
    jsonrpc: "2.0",
    id,
    error: { code: error.code ?? -32603, message: errorMessage(error) },
  })}\n`);
}

await loadTools();
const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
for await (const line of input) {
  if (!line.trim()) {
    continue;
  }
  let message;
  try {
    message = JSON.parse(line);
  } catch (error) {
    writeError(null, error);
    continue;
  }
  if (message.id === undefined || message.id === null) {
    continue;
  }
  resultFor(message)
    .then(result => writeResponse(message.id, result))
    .catch(error => writeError(message.id, error));
}
