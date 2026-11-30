/**
 * Transcript order: process cards (SKILL / MCP) before the customer answer.
 * CopilotKit / AG-UI often emit answer text first; we hoist the process strip.
 */

export function looksLikeMarkdown(text) {
  const s = String(text || "");
  return /^#{1,3}\s/m.test(s) || /\*\*[^*]+\*\*/.test(s) || /^\s*\|.+\|\s*$/m.test(s);
}

/** Close dangling ** / ` so mid-stream markdown does not flash raw markers. */
export function stabilizeStreamMarkdown(text) {
  let s = String(text || "");
  if ((s.match(/\*\*/g) || []).length % 2 === 1) s += "**";
  if ((s.match(/`/g) || []).length % 2 === 1) s += "`";
  return s;
}

export function isProcessActivityMessage(message) {
  if (message?.role !== "activity") return false;
  const type = String(message.activityType || "");
  return type === "SKILL" || type === "PROCESS" || type === "POLISH";
}

export function isToolOnlyAssistantMessage(message) {
  if (message?.role !== "assistant") return false;
  const tools = Array.isArray(message.toolCalls) ? message.toolCalls : [];
  if (!tools.length) return false;
  const content = String(message.content || "").trim();
  if (!content) return true;
  return content.length < 40 && !looksLikeMarkdown(content);
}

export function isAnswerAssistantMessage(message) {
  if (message?.role !== "assistant") return false;
  const content = String(message.content || "").trim();
  return looksLikeMarkdown(content) || content.length >= 80;
}

export function orderProcessBeforeAnswer(messages) {
  if (!Array.isArray(messages) || messages.length < 2) return messages;
  const out = [];
  let i = 0;
  let changed = false;
  while (i < messages.length) {
    const message = messages[i];
    if (isAnswerAssistantMessage(message)) {
      const strip = [];
      let j = i + 1;
      while (j < messages.length
        && (isProcessActivityMessage(messages[j]) || isToolOnlyAssistantMessage(messages[j]))) {
        strip.push(messages[j]);
        j += 1;
      }
      if (strip.length) {
        out.push(...strip, message);
        changed = true;
        i = j;
        continue;
      }
    }
    out.push(message);
    i += 1;
  }
  return changed ? out : messages;
}

export function toolPayload(toolCall, messages) {
  const id = String(toolCall?.id || "");
  const name = String(toolCall?.function?.name || toolCall?.name || "");
  const list = Array.isArray(messages) ? messages : [];
  const hit = list.find((row) => row?.role === "tool" && (
    (id && String(row.toolCallId || "") === id)
    || (name && (String(row.name || "") === name || String(row.toolName || "") === name))
  ));
  const raw = hit?.content ?? hit?.result ?? toolCall?.result
    ?? toolCall?.function?.output ?? toolCall?.output;
  if (raw == null) return null;
  if (typeof raw !== "string") return raw;
  const text = raw.trim();
  if (!text) return null;
  try {
    return JSON.parse(text);
  } catch {
    return { content: text };
  }
}

export function collectAnswerToolCalls(message, messages, inspectBusinessResult) {
  const calls = Array.isArray(message?.toolCalls) ? message.toolCalls : [];
  return calls.filter((toolCall) => toolCallAnswerRank(toolCall, messages, inspectBusinessResult) > 0);
}

export function toolCallAnswerRank(toolCall, messages, inspectBusinessResult) {
  const result = toolPayload(toolCall, messages);
  if (result == null) return 0;
  if (typeof result === "object" && typeof result.content === "string"
      && (looksLikeMarkdown(result.content) || result.content.trim().length > 120)) {
    return 1;
  }
  if (typeof inspectBusinessResult === "function") {
    const view = inspectBusinessResult(result);
    if (looksLikeMarkdown(view?.summary)) return 1;
    if (["holdings", "accounts", "compare", "transactions", "points"].includes(String(view?.kind || ""))) {
      return 1;
    }
    if (view?.summary && String(view.summary).trim().length > 120) return 1;
  }
  return 0;
}
