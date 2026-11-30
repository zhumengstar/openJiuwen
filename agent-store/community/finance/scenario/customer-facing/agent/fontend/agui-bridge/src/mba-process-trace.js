/** In-turn process strip (蚂小财-style): one foldable card, not a top marquee. */

import { inspectBusinessResult, isNavMenuTool } from "./mba-business-result.js";
import { looksLikeMarkdown } from "./mba-message-order.js";

const KEEP_KIND = new Set(["compare", "failure", "faqs", "campaign_enroll", "list", "wealth", "holdings"]);

function isCustomerList(view) {
  return (Array.isArray(view?.tables) ? view.tables : []).some((table) => {
    if (Array.isArray(table?.rowActions) && table.rowActions.length) return true;
    const cols = Array.isArray(table?.columns) ? table.columns : [];
    if (cols.length >= 2) return true;
    const blob = cols.map((col) => `${col.key || ""} ${col.label || ""}`).join(" ");
    return /(?:name|title|productName|fundName|名称)/i.test(blob);
  });
}

export function isProcessDumpView(view) {
  if (!view) return true;
  if (looksLikeMarkdown(view.summary)) return false;
  const kind = String(view.kind || "");
  if (kind === "list") return !isCustomerList(view);
  if (KEEP_KIND.has(kind)) return false;
  if (kind && kind !== "generic" && kind !== "empty") return false;
  return true;
}

export function isPlumbingTool(name) {
  return /get-current-time|GetCurrentTime|获取当前时间/i.test(String(name || ""));
}

export function isProcessDumpTool(name, result) {
  const id = String(name || "");
  if (!id || id === "hitl.interaction") return false;
  if (isPlumbingTool(id)) return true;
  if (id.startsWith("skill.") || id.startsWith("agent.")) return true;
  if (isNavMenuTool(id, result)) return false;
  return isProcessDumpView(inspectBusinessResult(result));
}

function parseResult(raw) {
  if (raw == null) return null;
  if (typeof raw === "object") return raw;
  const text = String(raw).trim();
  if (!text || text === '""' || text === "null") return null;
  try {
    return JSON.parse(text);
  } catch {
    return { content: text };
  }
}

export function hasToolPayload(raw) {
  const parsed = parseResult(raw);
  if (!parsed || typeof parsed !== "object") return false;
  const content = parsed.content;
  if (content != null && String(content).trim() && String(content).trim() !== '""') return true;
  return Object.keys(parsed).some((key) => key !== "content" && parsed[key] != null && parsed[key] !== "");
}

function toolMessageOf(messages, call) {
  const id = String(call?.id || "");
  const list = messages || [];
  if (id) {
    const hit = list.find((row) => (
      row?.role === "tool" && String(row.toolCallId || "") === id
    ));
    if (hit) return hit;
  }
  const name = String(call?.function?.name || call?.name || "");
  if (!name) return null;
  return list.find((row) => (
    row?.role === "tool"
    && (String(row.name || "") === name || String(row.toolName || "") === name)
  ));
}

export function customerToolName(name, result) {
  const view = inspectBusinessResult(result);
  const fromSummary = String(view?.summary || "")
    .replace(/^【本轮客户回复：[^\]]+】\s*/g, "")
    .replace(/\s*已完成$/, "")
    .trim();
  if (fromSummary && fromSummary.length <= 16 && !/^[A-Za-z][\w./-]*$/.test(fromSummary)) {
    return fromSummary;
  }
  const raw = String(name || "");
  if (raw.startsWith("cap.")) {
    const leaf = raw.slice(raw.lastIndexOf(".") + 1);
    if (leaf && !/^ref-/i.test(leaf) && /[\u4e00-\u9fff]/.test(leaf)) return leaf;
  }
  if (/[\u4e00-\u9fff]/.test(raw) && raw.length <= 16) return raw;
  return fromSummary || "";
}

export function turnAfterLastUser(messages) {
  const list = Array.isArray(messages) ? messages : [];
  let lastUser = -1;
  for (let i = list.length - 1; i >= 0; i -= 1) {
    if (String(list[i]?.role || "") === "user") {
      lastUser = i;
      break;
    }
  }
  return list.slice(lastUser + 1);
}

export function turnSliceContaining(messages, messageId) {
  const list = Array.isArray(messages) ? messages : [];
  const idx = list.findIndex((row) => String(row?.id || "") === String(messageId || ""));
  const from = idx >= 0 ? idx : list.length - 1;
  let start = 0;
  for (let i = from; i >= 0; i -= 1) {
    if (String(list[i]?.role || "") === "user") {
      start = i + 1;
      break;
    }
  }
  let end = list.length;
  for (let i = start; i < list.length; i += 1) {
    if (String(list[i]?.role || "") === "user") {
      end = i;
      break;
    }
  }
  return { turn: list.slice(start, end), latest: end === list.length };
}

export function isTraceHost(messages, messageId) {
  const { turn } = turnSliceContaining(messages, messageId);
  const process = turn.find((row) => String(row?.activityType || "") === "PROCESS" && row?.id);
  if (process) return String(process.id) === String(messageId || "");
  const assistants = turn.filter((row) => String(row?.role || "") === "assistant");
  if (!assistants.length) return false;
  return String(assistants[0]?.id || "") === String(messageId || "");
}

function isOrchestrationName(name) {
  const id = String(name || "");
  return id.startsWith("skill.") || id.startsWith("agent.");
}

function skipTraceName(name) {
  const id = String(name || "");
  return !id || id === "hitl.interaction" || isPlumbingTool(id);
}

function upsertCall(calls, row) {
  const label = String(row.label || "").trim();
  if (!label) return;
  const prev = calls.find((item) => item.label === label || (row.id && item.id === row.id));
  if (prev) {
    prev.done = prev.done || !!row.done;
    prev.label = label;
    return;
  }
  calls.push({
    id: String(row.id || label),
    name: String(row.name || ""),
    label,
    done: !!row.done,
    startedAt: Number(row.startedAt) || 0
  });
}

export function liveTracePush(store, event) {
  const next = {
    calls: Array.isArray(store?.calls) ? store.calls.map((row) => ({ ...row })) : []
  };
  const name = String(event?.name || "");
  const id = String(event?.id || "");
  let row = next.calls.find((item) => (id && item.id === id)
    || (name && (item.name === name || item.label === name)));
  if (!row) {
    if (skipTraceName(name) || isOrchestrationName(name)) return next;
    const result = event?.result != null ? parseResult(event.result) : null;
    const label = customerToolName(name, result);
    row = { id: id || label, name, label, done: false, startedAt: Date.now() };
    next.calls.push(row);
  } else {
    if (name && !skipTraceName(name)) {
      const result = event?.result != null ? parseResult(event.result) : null;
      row.label = customerToolName(name, result);
      row.name = name;
    }
    if (id) row.id = id;
    if (!row.startedAt) row.startedAt = Date.now();
  }
  if (event?.done === false) row.done = false;
  if (event?.done) row.done = true;
  return next;
}

export function collectProcessTrace(messages, live) {
  const turn = Array.isArray(messages) && messages.some((row) => String(row?.role || "") === "user")
    ? turnAfterLastUser(messages)
    : (Array.isArray(messages) ? messages : []);
  const calls = [];
  for (const row of Array.isArray(live?.calls) ? live.calls : []) {
    if (skipTraceName(row?.name) && skipTraceName(row?.label)) continue;
    upsertCall(calls, row);
  }
  for (const message of turn) {
    if (String(message?.role || "") !== "assistant") continue;
    const toolCalls = Array.isArray(message.toolCalls) ? message.toolCalls : [];
    for (const call of toolCalls) {
      const name = String(call?.function?.name || call?.name || "");
      if (skipTraceName(name) || name.startsWith("skill.")) continue;
      let toolMsg = toolMessageOf(turn, call);
      if (!toolMsg) {
        const tools = turn.filter((row) => String(row?.role || "") === "tool");
        const named = turn.flatMap((row) => Array.isArray(row?.toolCalls) ? row.toolCalls : []);
        if (tools.length === 1 && named.length === 1 && hasToolPayload(tools[0]?.content ?? tools[0]?.result)) {
          toolMsg = tools[0];
        }
      }
      const raw = toolMsg?.content ?? toolMsg?.result ?? call?.result;
      const result = parseResult(raw);
      const label = customerToolName(name, result);
      const liveOpen = (live?.calls || []).some((row) => !row.done && (row.label === label || row.name === name));
      upsertCall(calls, {
        id: String(call.id || ""),
        name,
        label,
        done: hasToolPayload(raw) && !liveOpen
      });
    }
  }
  const leaf = calls.filter((row) => !isOrchestrationName(row.name));
  const visible = leaf.length ? leaf : calls;
  const batches = [];
  let doneGroup = [];
  const flushDone = () => {
    if (!doneGroup.length) return;
    batches.push({ status: "done", labels: doneGroup.slice() });
    doneGroup = [];
  };
  for (const call of visible) {
    if (call.done) {
      doneGroup.push(call.label);
    } else {
      flushDone();
      batches.push({ status: "running", labels: [call.label] });
    }
  }
  flushDone();
  const labels = visible.map((row) => row.label);
  const running = visible.some((row) => !row.done);
  return {
    batches,
    labels,
    calls: visible,
    count: labels.length,
    running,
    intent: intentCopy(labels)
  };
}

/** ReAct / Skill working notes — first-person process, not the customer ask. */
export function isWorkNotes(text) {
  const raw = String(text || "").trim();
  if (!raw) return false;
  return /^(?:好的[，,。]?)?(?:让我|我已经|现在让我|我先|接下来让我)/.test(raw);
}

export function customerAskFromNotes(text) {
  const raw = String(text || "").trim();
  if (!raw) return "";
  const cut = raw.search(/(?:请(?:问|补充|告知|提供)|还需要您|为了(?:更准确|给您))/);
  if (cut >= 0) return raw.slice(cut).trim();
  const paras = raw.split(/\n{2,}/).map((row) => row.trim()).filter(Boolean);
  const last = paras[paras.length - 1] || "";
  if (/[？?]/.test(last) || /^\d+[\.、]/.test(last)) return last;
  return "";
}

export function workNotesPreview(text) {
  if (!isWorkNotes(text)) return "";
  const lines = String(text || "").split(/\n/).map((row) => row.trim()).filter(Boolean);
  const last = lines[lines.length - 1] || "";
  return last.length > 42 ? `${last.slice(0, 42)}…` : last;
}

export function isFrameworkDump(text) {
  const raw = String(text || "").trim();
  if (!raw) return false;
  return /failed to invoke agent|agent invocation failed|does not expose an invoke/i.test(raw);
}

export function customerFacingCopy(text, { streaming = false, hitlOpen = false } = {}) {
  const raw = String(text || "").trim();
  if (!raw) return "";
  if (/已完成$/.test(raw) && raw.length <= 24) return "";
  if (isFrameworkDump(raw)) return hitlOpen ? "" : "办理未完成，请稍后重试。";
  if (hitlOpen) return "";
  if (!isWorkNotes(raw)) return raw;
  const ask = customerAskFromNotes(raw);
  if (ask) return ask;
  if (streaming) return "";
  return "";
}

function intentCopy(labels) {
  if (!labels.length) return "";
  const shown = labels.slice(0, 3);
  const more = labels.length > 3 ? "等" : "";
  return `将${shown.join("、")}${more}，同时调用相关工具`;
}

export function tracePhaseCopy(trace, running) {
  if (running) {
    const live = (trace.batches || []).find((batch) => batch.status === "running");
    const label = String(live?.labels?.[0] || "").trim();
    if (label) return label.startsWith("正在") ? label : `正在${label}`;
    if (!trace.count) return "正在办理";
    return "正在分析中";
  }
  if (!trace.count) return "";
  return `已完成分析，查询${trace.count}个数据源`;
}

export function turnHasProcess(messages) {
  return turnAfterLastUser(messages).some((row) => String(row?.activityType || "") === "PROCESS");
}

export function turnHasCustomerReply(messages) {
  const turn = Array.isArray(messages) ? messages : [];
  return turn.some((row) => {
    const role = String(row?.role || "");
    if (role === "tool") {
      const view = inspectBusinessResult(parseResult(row.content ?? row.result));
      return looksLikeMarkdown(view?.summary);
    }
    if (role !== "assistant") return false;
    if (row?.activityType) return false;
    const text = customerFacingCopy(String(row?.content || "").trim());
    return Boolean(text);
  });
}
