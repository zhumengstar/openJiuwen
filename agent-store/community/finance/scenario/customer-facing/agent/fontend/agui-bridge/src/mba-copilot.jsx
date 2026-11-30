import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { createRoot } from "react-dom/client";
import { z } from "zod";
import {
  CopilotKit,
  CopilotChat,
  CopilotChatAssistantMessage,
  CopilotChatReasoningMessage,
  CopilotChatSuggestionView,
  useAgent,
  useConfigureSuggestions,
  useSuggestions,
  useDefaultRenderTool,
  useRenderTool,
  useRenderToolCall
} from "@copilotkit/react-core/v2";
import "@copilotkit/react-core/v2/styles.css";
import { createJiuwenAgent, JiuwenHttpAgent, EventType, HttpAgent } from "./jiuwen-agui.js";
import {
  fieldLabel,
  inspectBusinessResult,
  parseToolAction,
  resultImageUrls
} from "./mba-business-result.js";
import {
  ensureFundingOptions,
  hitlShape,
  isConfirmChoice,
  isSecondaryConfirm,
  looksLikeReceiptOptions,
  sanitizeHitlPrompt,
  verifyDemoAuthCode
} from "./mba-auth.js";
import {
  customerActivityLabel,
  customerStageLabel,
  processCurrentLabel,
  progressingStepLabel,
  skillWaitLabel
} from "./mba-wait-copy.js";
import {
  collectAnswerToolCalls,
  looksLikeMarkdown,
  orderProcessBeforeAnswer,
  stabilizeStreamMarkdown,
  toolCallAnswerRank,
  toolPayload
} from "./mba-message-order.js";
import {
  collectProcessTrace,
  customerFacingCopy,
  isFrameworkDump,
  isPlumbingTool,
  isProcessDumpTool,
  isTraceHost,
  isWorkNotes,
  liveTracePush,
  tracePhaseCopy,
  turnHasCustomerReply,
  turnSliceContaining,
  workNotesPreview
} from "./mba-process-trace.js";

const AGENT_ID = "mba";

class MbaCopilotGuard extends React.Component {
  constructor(props) {
    super(props);
    this.state = { gen: 0 };
  }
  static getDerivedStateFromError() {
    return { gen: Date.now() };
  }
  componentDidCatch(err) {
    window.__mbaCopilotCrash = String(err && err.message ? err.message : err);
  }
  render() {
    return <React.Fragment key={this.state.gen}>{this.props.children}</React.Fragment>;
  }
}

const DEFAULT_SUGGESTIONS = [
  { title: "查询账户余额", message: "查询账户余额" },
  { title: "附近网点", message: "附近有什么网点" },
  { title: "网点预约入口", message: "网点预约的按钮在哪" },
  { title: "我的支付限额", message: "我的支付限额是多少" },
  { title: "最近流水", message: "最近收支都有哪些" }
];

function welcomeSuggestions() {
  if (typeof window !== "undefined" && Array.isArray(window.__MBA_WELCOME_SUGGESTIONS__)) {
    return window.__MBA_WELCOME_SUGGESTIONS__;
  }
  return DEFAULT_SUGGESTIONS;
}

const CHAT_LABELS = {
  welcomeMessageText: "从上方用例点选，或直接输入，例如查询账户余额",
  chatInputPlaceholder: "欢迎提问…",
  chatDisclaimerText: "",
  chatInputToolbarStartTranscribeButtonLabel: "语音输入",
  chatInputToolbarCancelTranscribeButtonLabel: "取消录音",
  chatInputToolbarFinishTranscribeButtonLabel: "完成录音",
  chatInputToolbarAddButtonLabel: "添加附件",
  chatInputToolbarToolsButtonLabel: "工具",
  assistantMessageToolbarCopyCodeLabel: "复制代码",
  assistantMessageToolbarCopyCodeCopiedLabel: "已复制",
  assistantMessageToolbarCopyMessageLabel: "复制",
  assistantMessageToolbarInspectorLabel: "检查",
  assistantMessageToolbarInspectorLocalOnlyLabel: "仅本地",
  assistantMessageToolbarThumbsUpLabel: "点赞",
  assistantMessageToolbarThumbsDownLabel: "点踩",
  assistantMessageToolbarReadAloudLabel: "朗读",
  assistantMessageToolbarRegenerateLabel: "重新生成",
  userMessageToolbarCopyMessageLabel: "复制",
  userMessageToolbarEditMessageLabel: "编辑",
  chatToggleOpenLabel: "打开对话",
  chatToggleCloseLabel: "关闭对话",
  modalHeaderTitle: "手机银行智能助手"
};


const AGENT_LABEL = {
  "agent.account": "账户服务",
  "agent.transfer": "转账服务",
  "agent.creditcard": "信用卡服务",
  "agent.payment": "支付服务",
  "agent.wealth_product": "理财服务",
  "agent.fund_service": "基金服务",
  "agent.precious_metal": "贵金属服务",
  "agent.bond_service": "债券服务",
  "agent.fx_service": "外汇服务",
  "agent.deposit_service": "存款服务",
  "agent.insurance_service": "保险服务",
  "agent.wealth_aggregate": "财富聚合",
  "agent.loan_service": "贷款服务",
  "agent.security_service": "安全服务",
  "agent.personal_info": "个人信息",
  "agent.finance_assistant": "金融助手",
  "agent.channel_settings": "渠道设置",
  "agent.advisory_service": "咨询服务",
  "agent.vip_service": "客户专享",
  "agent.payroll_service": "薪资服务",
  "agent.livelihood_service": "民生服务",
  "agent.enterprise_service": "企业服务",
  "agent.benefits_ops": "权益运营",
  "agent.life_service": "生活服务",
  "agent.e_cny": "数字人民币",
  "agent.branch_service": "网点服务",
  "agent.mobile-banking-assistant": "手机银行助手"
};

const AnyContent = z.record(z.string(), z.any()).or(z.any());
const AnyArgs = z.any();

function emitSnapshot(detail) {
  if (typeof window === "undefined" || detail == null) return;
  window.dispatchEvent(new CustomEvent("mba-agui-snapshot", { detail }));
}

function emitStatus(detail) {
  if (typeof window === "undefined") return;
  window.dispatchEvent(new CustomEvent("mba-agui-status", { detail }));
}

function agentLabel(id) {
  if (!id) return "";
  if (AGENT_LABEL[id]) return AGENT_LABEL[id];
  const raw = String(id);
  if (raw.startsWith("agent.")) return "业务助手";
  return "";
}

function customerStepLabel(raw) {
  const text = String(raw || "").trim();
  if (!text) return "";
  if (/^(?:agent|skill|cap)\./.test(text)) return agentLabel(text) || toolLabel(text) || "办理步骤";
  return text;
}

function toolLabel(name) {
  if (!name) return "能力调用";
  const raw = String(name);
  if (raw === "hitl.interaction") return "需要您选择";
  if (raw.startsWith("skill.")) return "办理旅程";
  if (raw.startsWith("agent.")) return agentLabel(raw);
  if (raw.startsWith("cap.nav.")) {
    const sep = raw.lastIndexOf("_");
    const suffix = sep > 0 ? raw.slice(sep + 1) : "";
    if (suffix && !/^ref-/i.test(suffix)) return `打开${suffix}`;
    return "打开菜单";
  }
  return raw;
}

function toolStatusLabel(status) {
  if (status === "inProgress" || status === "executing" || status === "running") return "办理中";
  if (status === "complete" || status === "Complete" || status === "done") return "已完成";
  if (status === "warn" || status === "need_user" || status === "NEED_USER") return "待确认";
  if (status === "held" || status === "HELD") return "已拦截";
  return String(status || "");
}

function parseToolExecutionStatus(result) {
  if (!result) return "";
  if (typeof result === "object" && result.metadata?.status) {
    return String(result.metadata.status);
  }
  if (typeof result === "string") {
    try {
      const parsed = JSON.parse(result);
      if (parsed?.metadata?.status) return String(parsed.metadata.status);
    } catch {
      // not JSON
    }
  }
  return "";
}

function heldGateMessage(result) {
  if (!result || typeof result !== "object") return "";
  const data = result.data && typeof result.data === "object" ? result.data : result;
  const gate = data.gateId || data.gate || result.errorCode;
  const msg = typeof result.content === "string" && result.content.trim()
    ? result.content.trim()
    : (typeof data.message === "string" ? data.message.trim() : "");
  if (msg) return msg;
  if (gate) return `当前操作已拦截（${gate}），请按提示完成确认或权限校验后再试。`;
  return "当前操作待确认或暂不可继续。";
}

function effectiveToolStatus(name, status, result) {
  if (name === "hitl.interaction") return status;
  const metaStatus = parseToolExecutionStatus(result);
  if (metaStatus === "NEED_USER") return "need_user";
  if (metaStatus === "HELD") return "held";
  return status;
}

function RowCompleteButton({ label, action }) {
  const [done, setDone] = useState(false);
  const [busy, setBusy] = useState(false);
  return (
    <button
      type="button"
      disabled={done || busy}
      className={done
        ? "mba-hitl-pill mba-hitl-pill--selected"
        : "mba-hitl-pill mba-hitl-pill--confirm"}
      onClick={async () => {
        if (done || busy) return;
        const kind = action?.kind || "local_complete";
        const title = action?.label || label || "该项";
        if (kind === "campaign_enroll" && action?.campaignId) {
          setBusy(true);
          try {
            if (typeof window.MbaCopilot?.send === "function") {
              await window.MbaCopilot.send(
                `报名参加积分活动 ${action.campaignId}（${title}）`
              );
            }
            setDone(true);
            window.dispatchEvent(new CustomEvent("mba-toast", {
              detail: { message: `正在报名「${title}」` }
            }));
          } catch {
            window.dispatchEvent(new CustomEvent("mba-toast", {
              detail: { message: `报名「${title}」失败，请重试` }
            }));
          } finally {
            setBusy(false);
          }
          return;
        }
        setDone(true);
        window.dispatchEvent(new CustomEvent("mba-toast", {
          detail: { message: `已完成「${title}」` }
        }));
      }}
    >
      {done ? "已完成" : (busy ? "办理中" : "去完成")}
    </button>
  );
}

function toolMessageOfCall(toolCall, messages) {
  const id = String(toolCall?.id || "");
  return (messages || []).find(
    (row) => row?.role === "tool" && String(row.toolCallId || "") === id
  ) || null;
}

/** Process dumps only. Customer conclusions render in assistant copy. */
function MbaToolCallsView({ message, messages = [] }) {
  const renderToolCall = useRenderToolCall();
  const toolCalls = Array.isArray(message?.toolCalls) ? message.toolCalls : [];
  if (!toolCalls.length) return null;
  const process = toolCalls.filter(
    (toolCall) => toolCallAnswerRank(toolCall, messages, inspectBusinessResult) < 1
  );
  if (!process.length) return null;
  return (
    <>
      {process.map((toolCall) => (
        <React.Fragment key={toolCall.id}>
          {renderToolCall({ toolCall, toolMessage: toolMessageOfCall(toolCall, messages) })}
        </React.Fragment>
      ))}
    </>
  );
}

function MbaToolAnswerCopy({ message, messages = [] }) {
  if (looksLikeMarkdown(String(message?.content || ""))) return null;
  const answers = collectAnswerToolCalls(message, messages, inspectBusinessResult);
  if (!answers.length) return null;
  return (
    <>
      {answers.map((toolCall) => {
        const name = String(toolCall?.function?.name || toolCall?.name || "");
        return (
          <BusinessResultBody
            key={String(toolCall.id || name)}
            result={toolPayload(toolCall, messages)}
            name={name}
          />
        );
      })}
    </>
  );
}

function escapeHtml(text) {
  return String(text)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

function inlineMd(text) {
  return escapeHtml(text)
    .replace(/`([^`]+)`/g, "<code>$1</code>")
    .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
}

function splitMdRow(line, expected) {
  const cells = line.trim().replace(/^\|/, "").replace(/\|$/, "").split("|").map((cell) => cell.trim());
  if (expected && cells.length > expected) {
    return cells.slice(0, expected - 1).concat(cells.slice(expected - 1).join("|"));
  }
  return cells;
}

function markdownToHtml(src) {
  const lines = String(src)
    .replace(/\r\n/g, "\n")
    .replace(/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/gu, "")
    .split("\n");
  const out = [];
  let i = 0;
  const isSep = (line) => /^\s*\|?\s*:?-{3,}:?\s*(\|\s*:?-{3,}:?\s*)+\|?\s*$/.test(line);
  const isRule = (line) => /^\s*-{3,}\s*$/.test(line);
  while (i < lines.length) {
    const line = lines[i];
    if (isRule(line)) {
      i += 1;
      continue;
    }
    if (/^\s*\|/.test(line) && i + 1 < lines.length && isSep(lines[i + 1])) {
      const head = splitMdRow(line);
      i += 2;
      const rows = [];
      while (i < lines.length && /^\s*\|/.test(lines[i]) && !isSep(lines[i])) {
        rows.push(splitMdRow(lines[i], head.length));
        i += 1;
      }
      out.push(
        `<div class="mba-md__table-wrap"><table class="mba-md__table"><thead><tr>${
          head.map((cell) => `<th>${inlineMd(cell)}</th>`).join("")
        }</tr></thead><tbody>${
          rows.map((row) => `<tr>${head.map((_, ci) => `<td>${inlineMd(row[ci] || "")}</td>`).join("")}</tr>`).join("")
        }</tbody></table></div>`
      );
      continue;
    }
    const image = /^!\[([^\]]*)\]\((https?:[^)\s]+)\)$/.exec(line.trim());
    if (image) {
      out.push(
        `<img class="mba-md__img" alt="${escapeHtml(image[1])}" src="${escapeHtml(image[2])}">`
      );
      i += 1;
      continue;
    }
    const heading = /^(#{1,3})\s+(.*)$/.exec(line);
    if (heading) {
      const level = Math.min(heading[1].length, 3);
      out.push(`<h${level} class="mba-md__h">${inlineMd(heading[2])}</h${level}>`);
      i += 1;
      continue;
    }
    if (/^\s*[-*]\s+/.test(line)) {
      const items = [];
      while (i < lines.length && /^\s*[-*]\s+/.test(lines[i])) {
        items.push(`<li>${inlineMd(lines[i].replace(/^\s*[-*]\s+/, ""))}</li>`);
        i += 1;
      }
      out.push(`<ul class="mba-md__list">${items.join("")}</ul>`);
      continue;
    }
    if (/^\s*\d+\.\s+/.test(line)) {
      const items = [];
      while (i < lines.length && /^\s*\d+\.\s+/.test(lines[i])) {
        items.push(`<li>${inlineMd(lines[i].replace(/^\s*\d+\.\s+/, ""))}</li>`);
        i += 1;
      }
      out.push(`<ol class="mba-md__list">${items.join("")}</ol>`);
      continue;
    }
    if (!line.trim()) {
      i += 1;
      continue;
    }
    const para = [line];
    i += 1;
    while (i < lines.length && lines[i].trim()
      && !/^#{1,3}\s+/.test(lines[i])
      && !/^\s*\|/.test(lines[i])
      && !/^\s*[-*]\s+/.test(lines[i])
      && !/^\s*\d+\.\s+/.test(lines[i])
      && !/^!\[/.test(lines[i].trim())
      && !isRule(lines[i])) {
      para.push(lines[i]);
      i += 1;
    }
    out.push(`<p class="mba-md__p">${inlineMd(para.join(" "))}</p>`);
  }
  return out.join("");
}

function MarkdownBlock({ text }) {
  const html = useMemo(() => markdownToHtml(stabilizeStreamMarkdown(text)), [text]);
  return <div className="mba-md" dangerouslySetInnerHTML={{ __html: html }} />;
}

function looksLikeInlineAskSummary(text) {
  if (typeof text !== "string") return false;
  const t = text.trim();
  if (!t) return false;
  // Selection / softPark ask copy must not sit inside the tool table card.
  if (/[①②③④⑤⑥⑦⑧⑨⑩]/.test(t)) return true;
  if (/(?:请选择|请问你想|还哪张|确认吗|还是自定义|想看哪|为您筛选|以下(?:为本行)?(?:可申购的)?基金|想还哪)/.test(t)) return true;
  return t.length >= 80 && /[？?]/.test(t);
}

function BusinessResultBody({ result, name }) {
  let view = inspectBusinessResult(result);
  if ((view.kind === "empty" || view.kind === "generic")
      && String(name || "").startsWith("special-service.")) {
    view = {
      ...view,
      kind: "special_service",
      summary: view.summary || "特色服务工作台已加载"
    };
  }
  if (view.kind === "empty") return null;
  const foldName = toolLabel(name);
  if (view.summary && String(view.summary).replace(/\s*已完成$/u, "").trim() === String(foldName || "").trim()) {
    view = { ...view, summary: null };
  }
  // List/table cards: keep selection/ask prose out of the card — it belongs in the
  // assistant bubble. Showing both caused thead labels to paint over that paragraph.
  const hasListSurface = Boolean(view.tables?.length)
    || (Array.isArray(view.rows) && view.rows.length > 0);
  if (hasListSurface && looksLikeInlineAskSummary(view.summary)) {
    view = { ...view, summary: null };
  }
  if (view.kind === "failure") {
    return (
      <div data-testid="mba-business-result" className="mba-result mba-result--fail">
        <p className="mba-result__summary">{view.summary}</p>
      </div>
    );
  }
  if (view.kind === "accounts" || view.kind === "transactions" || view.kind === "branches"
    || view.kind === "faqs" || view.kind === "holdings" || view.kind === "wealth"
    || view.kind === "breakdown" || view.kind === "points" || view.kind === "special_service"
    || view.kind === "payroll") {
    const negativeHero = String(view.primary?.value || "").trim().startsWith("-");
    return (
      <div data-testid="mba-business-result" className={`mba-result mba-result--${view.kind}`}>
        {view.primary ? (
          <div className="mba-result__hero">
            <div className="mba-result__hero-title">{view.primary.title}</div>
            <div className={`mba-result__hero-value${negativeHero ? " mba-result__hero-value--neg" : ""}`}>
              {view.primary.value}
            </div>
            {view.primary.note ? (
              <div className="mba-result__hero-note">{view.primary.note}</div>
            ) : null}
          </div>
        ) : view.summary ? (
          <p className="mba-result__summary">{view.summary}</p>
        ) : null}
        {view.primary && view.summary && (view.kind === "accounts" || view.kind === "faqs") ? (
          <p className="mba-result__caption">{view.summary}</p>
        ) : null}
        {view.fields.length ? (
          <dl className="mba-result__fields">
            {view.fields.map((field) => (
              <div key={field.key} className="mba-result__field">
                <dt>{field.label}</dt>
                <dd>{field.value}</dd>
              </div>
            ))}
          </dl>
        ) : null}
        {view.rows.length ? (
          view.kind === "accounts" && view.primary && view.rows.length > 1 ? (
            <details className="mba-result__more">
              <summary className="mba-result__more-sum">其他 {view.rows.length - 1} 张账户</summary>
              <ul className="mba-result__list" aria-label="其他账户">
                {view.rows.slice(1).map((row, index) => (
                  <li key={`accounts-${index}`} className="mba-result__row">
                    <div className="mba-result__row-main">
                      <span className="mba-result__row-title">{row.title}</span>
                      {row.value ? <span className="mba-result__row-value">{row.value}</span> : null}
                    </div>
                    {row.note ? <div className="mba-result__row-note">{row.note}</div> : null}
                  </li>
                ))}
              </ul>
            </details>
          ) : (
          <ul className="mba-result__list" aria-label={view.kind === "accounts" ? "名下账户" : undefined}>
            {(view.primary && view.kind === "accounts" ? view.rows.slice(1) : view.rows).map((row, index) => (
              <li key={`${view.kind}-${index}`} className={`mba-result__row${view.kind === "payroll" && String(row.note || "").includes("本月") ? " mba-result__row--current" : ""}`}>
                <div className="mba-result__row-main">
                  <span className="mba-result__row-title">{row.title}</span>
                  {row.value ? <span className="mba-result__row-value">{row.value}</span> : null}
                </div>
                {row.note ? <div className="mba-result__row-note">{row.note}</div> : null}
              </li>
            ))}
          </ul>
          )
        ) : null}
        {resultImageUrls(result).map((src) => (
          <img key={src} className="mba-result__img" src={src} alt="" />
        ))}
      </div>
    );
  }
  // Generic / fund lists / compare matrix: keep compact labeled table (allowlisted columns only).
  if (view.kind === "compare") {
    return (
      <div data-testid="mba-business-result" className="mba-result mba-result--compare cpk:grid cpk:gap-3">
        {view.primary?.title || view.summary ? (
          <p className="mba-result__summary cpk:m-0">{view.primary?.title || view.summary}</p>
        ) : null}
        {view.tables.map((table) => (
          <div key={table.key} className="cpk:overflow-x-auto">
            <div className="cpk:mb-1 cpk:text-[10px] cpk:uppercase cpk:text-zinc-500 cpk:dark:text-zinc-400">
              {table.title}
            </div>
            <table className="cpk:w-full cpk:border-collapse cpk:text-[12px]">
              <thead>
                <tr>
                  {table.columns.map((col) => (
                    <th key={col.key} className="cpk:border-b cpk:border-zinc-200 cpk:px-2 cpk:py-1 cpk:text-left cpk:font-medium cpk:dark:border-zinc-700">
                      {col.label}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {table.rows.map((row, ri) => (
                  <tr key={`cmp-${ri}`}>
                    {row.map((cell, ci) => (
                      <td key={`cmp-${ri}-${ci}`} className="cpk:border-b cpk:border-zinc-100 cpk:px-2 cpk:py-1 cpk:dark:border-zinc-800">
                        {cell}
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ))}
      </div>
    );
  }
  if (!view.summary && !view.fields.length && !view.tables.length && !resultImageUrls(result).length) return null;
  return (
    <div
      data-testid="mba-business-result"
      className="mba-result mba-result--generic not-prose cpk:flex cpk:flex-col cpk:gap-3"
    >
      {view.summary ? (
        looksLikeMarkdown(view.summary)
          ? <MarkdownBlock text={view.summary} />
          : (
            <p className="mba-result__summary cpk:relative cpk:z-0 cpk:m-0 cpk:whitespace-pre-wrap cpk:break-words">
              {view.summary}
            </p>
          )
      ) : null}
      {view.fields.length ? (
        <dl className="mba-result__fields cpk:relative cpk:z-0 cpk:m-0 cpk:grid cpk:grid-cols-[auto_1fr] cpk:gap-x-3 cpk:gap-y-1.5">
          {view.fields.map((field) => (
            <div key={field.key} className="cpk:contents">
              <dt className="cpk:text-[11px] cpk:text-zinc-500 cpk:dark:text-zinc-400">{field.label}</dt>
              <dd className="cpk:m-0 cpk:text-[13px] cpk:font-medium cpk:text-zinc-900 cpk:dark:text-zinc-100">
                {field.value}
              </dd>
            </div>
          ))}
        </dl>
      ) : null}
      {view.tables.map((table) => {
        const actions = Array.isArray(table.rowActions) ? table.rowActions : null;
        const rowAction = Boolean(actions?.length)
          || table.key === "activities"
          || table.key === "catalog";
        const columns = rowAction
          ? [...table.columns, { key: "_action", label: "操作" }]
          : table.columns;
        return (
          <div key={table.key} className="cpk:relative cpk:z-0 cpk:overflow-x-auto">
            <div className="cpk:mb-1 cpk:text-[10px] cpk:uppercase cpk:text-zinc-500 cpk:dark:text-zinc-400">
              {table.title}
            </div>
            <table className="cpk:w-full cpk:border-collapse cpk:text-[12px]">
              <thead>
                <tr>
                  {columns.map((col) => (
                    <th
                      key={col.key}
                      className="cpk:border-b cpk:border-zinc-200 cpk:bg-white cpk:px-2 cpk:py-1 cpk:text-left cpk:font-medium cpk:text-zinc-500 cpk:dark:border-zinc-700 cpk:dark:bg-zinc-900 cpk:dark:text-zinc-400"
                    >
                      {col.label}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {table.rows.map((row, index) => (
                  <tr key={`${table.key}-${index}`}>
                    {row.map((cell, cellIndex) => {
                      const col = table.columns[cellIndex];
                      const isLink = col?.key === "url" && /^https?:\/\//i.test(String(cell || ""));
                      return (
                        <td
                          key={`${table.key}-${index}-${cellIndex}`}
                          className="cpk:border-b cpk:border-zinc-100 cpk:px-2 cpk:py-1 cpk:text-zinc-800 cpk:dark:border-zinc-800 cpk:dark:text-zinc-200"
                        >
                          {isLink ? (
                            <a
                              href={String(cell)}
                              target="_blank"
                              rel="noreferrer"
                              className="cpk:text-sky-700 cpk:underline cpk:dark:text-sky-300"
                            >
                              查看
                            </a>
                          ) : (
                            cell
                          )}
                        </td>
                      );
                    })}
                    {rowAction ? (
                      <td className="cpk:border-b cpk:border-zinc-100 cpk:px-2 cpk:py-1">
                        <RowCompleteButton
                          label={row[0]}
                          action={actions?.[index] || { kind: "local_complete", label: row[0] }}
                        />
                      </td>
                    ) : null}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        );
      })}
      {resultImageUrls(result).map((src) => (
        <img key={src} className="mba-result__img" src={src} alt="" />
      ))}
    </div>
  );
}

function safeStringifyForPre(value) {
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

/**
 * Mirrors CopilotKit DefaultToolCallRenderer (useDefaultRenderTool) exactly —
 * same chrome, badges, and Arguments/Result expand pattern for activity events.
 */
function StandardCpkCard({
  name,
  status = "complete",
  statusLabel: statusLabelOverride,
  children,
  details,
  defaultExpanded = true,
  collapseAfterMs = 0,
  hideChrome = false,
  testId = "copilot-tool-render"
}) {
  const [isExpanded, setIsExpanded] = useState(defaultExpanded);
  useEffect(() => {
    setIsExpanded(defaultExpanded);
  }, [defaultExpanded]);
  useEffect(() => {
    if (!collapseAfterMs) return undefined;
    const timer = window.setTimeout(() => setIsExpanded(false), collapseAfterMs);
    return () => window.clearTimeout(timer);
  }, [collapseAfterMs, name, status]);
  if (hideChrome) {
    return (
      <div data-testid={testId} data-tool-name={name} data-status={status} className="mba-plain-card">
        {children}
      </div>
    );
  }
  const isActive = status === "inProgress" || status === "executing" || status === "running";

  return (
    <div
      data-testid={testId}
      data-tool-name={name}
      data-status={status}
    >
      <div className="mba-tool-fold">
        <button
          type="button"
          className="mba-think__head"
          aria-expanded={isExpanded}
          onClick={() => setIsExpanded((v) => !v)}
        >
          <span className={`mba-think__dot${isActive ? " is-busy" : " is-done"}`} aria-hidden="true" />
          <span data-testid="copilot-tool-render-name" className="mba-think__title">{name}</span>
          <span className="mba-think__chevron" aria-hidden="true">{isExpanded ? "⌃" : "⌄"}</span>
        </button>

        {/* With details: children stay as summary; details fold. Without details: body folds with chevron. */}
        {children && (details || isExpanded) ? (
          <div className="cpk:mt-3 cpk:text-[13px] cpk:leading-relaxed cpk:text-zinc-800 cpk:dark:text-zinc-200">
            {children}
          </div>
        ) : null}

        {isExpanded && details ? (
          <div className="cpk:mt-3 cpk:grid cpk:gap-3">{details}</div>
        ) : null}
      </div>
    </div>
  );
}

function DetailBlock({ label, value }) {
  return (
    <div>
      <div className="cpk:text-[10px] cpk:uppercase cpk:text-zinc-500 cpk:dark:text-zinc-400">{label}</div>
      <pre className="cpk:mt-1.5 cpk:max-h-[200px] cpk:overflow-auto cpk:rounded-md cpk:bg-zinc-100 cpk:p-2.5 cpk:text-[11px] cpk:leading-relaxed cpk:text-zinc-800 cpk:whitespace-pre-wrap cpk:break-words cpk:dark:bg-zinc-800/60 cpk:dark:text-zinc-200">
        {typeof value === "string" ? value : safeStringifyForPre(value ?? {})}
      </pre>
    </div>
  );
}

const ACTIVITY_TITLE = {
  PROCESS: "办理准备",
  PLAN: "办理计划",
  SLOT_FILL: "信息补全",
  HITL: "需要您确认",
  interaction_required: "需要您确认",
  REPLY_CORRECTED: "安全纠正",
  reply_corrected: "安全纠正",
  REFLECTION: "结果评估",
  POLISH: "整理回复",
  SKILL: "技能执行"
};

function activitySummary(activityType, content) {
  switch (activityType) {
    case "PLAN": {
      const tasks = Array.isArray(content?.tasks) ? content.tasks : [];
      const progress = progressingStepLabel(planTodosFrom({
        todos: Array.isArray(content?.todoItems) ? content.todoItems : [],
        steps: tasks
      }));
      if (progress) return progress;
      if (!tasks.length) return "正在安排办理路径…";
      const names = tasks.slice(0, 3).map((task, index) => (
        agentLabel(task.capabilityId || task.ownerAgentId)
        || task.title
        || task.capabilityId
        || `步骤 ${index + 1}`
      ));
      const more = tasks.length > 3 ? ` 等 ${tasks.length} 步` : ` · 共 ${tasks.length} 步`;
      return names.join(" → ") + (tasks.length > 1 ? more : "");
    }
    case "SLOT_FILL":
      return content?.field
        ? `待补全：${content.field}`
        : (content?.hint ? String(content.hint) : "还需要补充办理信息");
    case "REPLY_CORRECTED":
    case "reply_corrected":
      return content?.reason ? String(content.reason) : "回复已按安全策略调整";
    case "REFLECTION": {
      const rejected = content?.accepted === false
        || String(content?.status || "").toLowerCase() === "rejected";
      if (rejected) {
        const fb = content?.feedback ? String(content.feedback).trim() : "";
        // Internal outcome dumps (capabilityId / REJECTED / stage) stay out of the card.
        if (fb && !/capabilityId|outcome\s*=|execution 阶段|REJECTED|TEMPORARY_FAILURE/i.test(fb)) {
          return fb.length > 80 ? `${fb.slice(0, 80)}…` : fb;
        }
        return "办理未完成，请稍后重试或换一种说法";
      }
      return "目标已达成";
    }
    case "SKILL": {
      const selected = String(content?.selectedSkill || "").trim();
      const loaded = Array.isArray(content?.loadedSkills) ? content.loadedSkills : [];
      const name = selected || (loaded.length ? String(loaded[loaded.length - 1]) : "");
      const status = String(content?.status || "").toLowerCase();
      if (!name) return "正在调用技能…";
      if (status === "failed") return `执行失败：${name}`;
      if (status === "completed") return `已执行 ${name}`;
      return `正在执行 ${name}`;
    }
    default:
      return null;
  }
}

function activityStatus(activityType, content) {
  if (activityType === "SLOT_FILL") return "executing";
  if (activityType === "HITL" || activityType === "interaction_required") return "warn";
  if (activityType === "PLAN" && (content?.status === "awaiting_confirm"
    || content?.clarificationKind === "MULTI_PLAN_BIND")) {
    return "warn";
  }
  if (activityType === "REFLECTION") {
    const rejected = content?.accepted === false
      || String(content?.status || "").toLowerCase() === "rejected";
    return rejected ? "warn" : "complete";
  }
  if (activityType === "SKILL") {
    const status = String(content?.status || "").toLowerCase();
    if (status === "failed") return "warn";
    if (status === "completed") return "complete";
    return "executing";
  }
  return "complete";
}

/** Library-parity activity card: same expand Arguments/Result as useDefaultRenderTool. */
function DefaultActivityCard({ activityType, content }) {
  const name = ACTIVITY_TITLE[activityType] || String(activityType || "ACTIVITY");
  const summary = activitySummary(activityType, content);
  const status = activityStatus(activityType, content);
  return (
    <StandardCpkCard
      name={name}
      status={status}
      statusLabel={toolStatusLabel(status === "warn" ? "warn" : status)}
      testId={`mba-activity-${String(activityType || "generic").toLowerCase()}`}
    >
      {summary}
    </StandardCpkCard>
  );
}

function planTaskLabel(task, index) {
  const query = String(task?.query || task?.arguments?.query || "").trim();
  if (query) return query.length > 28 ? `${query.slice(0, 28)}…` : query;
  const id = task?.ownerAgentId || task?.capabilityId || task?.taskId || `步骤 ${index + 1}`;
  return agentLabel(id) || toolLabel(id) || String(id);
}

/** CAPABILITY_OR paints selected-1/selected-2 as todos — not a real multi-step plan. */
function isCapabilityOrSelectionPlan(content) {
  const kind = String(content?.clarificationKind || "").toUpperCase();
  if (kind === "CAPABILITY_OR") return true;
  const todos = Array.isArray(content?.todoItems) ? content.todoItems : [];
  const tasks = Array.isArray(content?.tasks) ? content.tasks : [];
  const ids = [
    ...todos.map((t) => String(t?.id || t?.taskId || "")),
    ...tasks.map((t) => String(t?.taskId || ""))
  ].filter((id) => id && id !== "null");
  return ids.length >= 2 && ids.every((id) => id.startsWith("selected-"));
}

/** Mid-journey confirm (e.g. balance→transfer) may carry plan.tasks without MULTI_PLAN_BIND. */
function hasEmbeddedPlanTodos(interaction) {
  const plan = interaction?.plan;
  const tasks = Array.isArray(plan?.tasks) ? plan.tasks : [];
  const todos = Array.isArray(plan?.todoItems) ? plan.todoItems
    : (Array.isArray(interaction?.todoItems) ? interaction.todoItems : []);
  return tasks.length > 1 || todos.length > 1;
}

function planStepsFromInteraction(interaction) {
  const plan = interaction?.plan;
  const tasks = Array.isArray(plan?.tasks) ? plan.tasks : [];
  return tasks;
}

function confirmTaskIdSet(interaction) {
  const ids = interaction?.confirmTaskIds;
  return new Set(Array.isArray(ids) ? ids.map(String) : []);
}

/** Prefer「其中」focus phrase → matching plan step; fall back to confirmTaskIds. */
function resolveFocusTaskIds(interaction, planSteps) {
  const prompt = String(interaction?.prompt || "");
  const focusHint = (prompt.match(/其中「([^」]+)」/) || [])[1] || "";
  if (focusHint && Array.isArray(planSteps) && planSteps.length) {
    const matched = planSteps.filter((task, index) => {
      const label = planTaskLabel(task, index);
      const query = String(task?.query || task?.arguments?.query || "");
      return label.includes(focusHint)
        || focusHint.includes(label)
        || (query && (focusHint.includes(query) || query.includes(focusHint)));
    });
    if (matched.length) {
      return new Set(matched.map((task) => String(task?.taskId || task?.id || "")).filter(Boolean));
    }
  }
  return confirmTaskIdSet(interaction);
}

/** Product copy: reason lines stay above the ask; option labels belong to pills only. */
function cleanHitlPrompt(prompt, options) {
  let text = String(prompt || "").trim();
  if (!text) return "";
  const labels = new Set(
    (Array.isArray(options) ? options : [])
      .map((opt) => String(opt?.label || opt?.optionId || "").trim())
      .filter(Boolean)
  );
  const lines = text.split(/\n/).map((line) => line.trim()).filter(Boolean)
    .filter((line) => !labels.has(line.replace(/^-\s+/, "")));
  let askAt = -1;
  for (let i = lines.length - 1; i >= 0; i -= 1) {
    if (/确认|请选择|是否执行|请补充|请提供/.test(lines[i])) {
      askAt = i;
      break;
    }
  }
  if (askAt >= 0) {
    const askLine = lines[askAt];
    const before = lines.slice(0, askAt);
    // Compare essay / markdown table belongs on the skill result card — HITL only asks.
    const hasMdTable = before.some((line) => /^\|/.test(line) || /^#{1,3}\s/.test(line));
    const longBody = before.join("\n").length > 120;
    if (hasMdTable || longBody) {
      text = askLine;
    } else {
      const reason = before.filter((line) => !line.startsWith("-")).join("\n");
      text = reason ? `${reason}\n${askLine}` : askLine;
    }
  } else {
    text = lines.join("\n");
  }
  text = String(text).replace(/(?:\s*\d+\.\s+[^\d]+)+$/u, "").trim();
  return sanitizeHitlPrompt(text);
}

function planConfirmFocus(prompt) {
  const match = String(prompt || "").match(/「([^」]+)」/);
  if (match?.[1]) return `请选择「${match[1]}」由哪位业务助手办理`;
  return "请选择业务助手后开始执行";
}

function AssistantAskCopy({ text }) {
  const prompt = String(text || "").trim();
  if (!prompt) return null;
  return looksLikeMarkdown(prompt)
    ? <div className="mba-assistant-copy"><MarkdownBlock text={prompt} /></div>
    : <p className="mba-assistant-copy">{prompt}</p>;
}

function hitlAskMemory() {
  if (typeof window === "undefined") return null;
  if (!window.__mbaHitlAsks) window.__mbaHitlAsks = Object.create(null);
  return window.__mbaHitlAsks;
}

function rememberCustomerAsk(key, text) {
  const prompt = String(text || "").trim();
  if (!key || !prompt) return;
  const store = hitlAskMemory();
  if (store) store[String(key)] = prompt;
}

function recalledCustomerAsk(...keys) {
  const store = hitlAskMemory();
  if (!store) return "";
  for (const key of keys) {
    const prompt = String(store[String(key || "")] || "").trim();
    if (prompt) return prompt;
  }
  return "";
}

/** DeepAgent / planTaskViews → TodoList marks (incl. soft-diversion PARKED). */
function todoStatusMeta(status) {
  const s = String(status || "PENDING").toUpperCase();
  if (s === "COMPLETED" || s === "DONE" || s === "SUCCEEDED" || s === "SUCCESS") {
    return { mark: "✓", label: "已完成", className: "cpk:text-emerald-700", done: true };
  }
  if (s === "IN_PROGRESS" || s === "ACTIVE" || s === "RUNNING" || s === "EXECUTING") {
    return { mark: "●", label: "进行中", className: "cpk:text-amber-700", done: false };
  }
  if (s === "PARKED") {
    return { mark: "⏸", label: "已停泊", className: "cpk:text-sky-700", done: false };
  }
  if (s === "CANCELLED" || s === "CANCELED" || s === "FAILED" || s === "ERROR") {
    return { mark: "×", label: "已取消", className: "cpk:text-zinc-400", done: true };
  }
  return { mark: "○", label: "待办", className: "cpk:text-zinc-500", done: false };
}

function viewStatusToTodo(raw) {
  const s = String(raw || "pending").toLowerCase();
  return ({
    completed: "COMPLETED",
    succeeded: "COMPLETED",
    success: "COMPLETED",
    done: "COMPLETED",
    active: "IN_PROGRESS",
    running: "IN_PROGRESS",
    executing: "IN_PROGRESS",
    parked: "PARKED",
    pending: "PENDING",
    failed: "CANCELLED",
    error: "CANCELLED",
    cancelled: "CANCELLED",
    canceled: "CANCELLED"
  })[s] || String(raw || "PENDING").toUpperCase();
}

function planTodosFrom({ todos, steps }) {
  if (Array.isArray(todos) && todos.length) {
    return todos.map((todo, index) => {
      const id = String(todo?.id || todo?.taskId || `todo-${index}`);
      const step = Array.isArray(steps)
        ? steps.find((t) => String(t?.taskId || t?.id || "") === id)
        : null;
      const stepQuery = String(
        step?.query
        || step?.arguments?.query
        || todo?.meta_data?.query
        || todo?.metadata?.query
        || ""
      ).trim();
      const agentName = String(
        todo?.activeForm
        || agentLabel(step?.ownerAgentId || todo?.meta_data?.ownerAgentId || todo?.metadata?.ownerAgentId
          || step?.capabilityId || todo?.meta_data?.capabilityId || todo?.metadata?.capabilityId)
        || ""
      ).trim();
      const queryOrContent = customerStepLabel(stepQuery)
        || customerStepLabel(todo?.content);
      const shortQuery = queryOrContent.length > 20 ? "" : queryOrContent;
      let label;
      if (agentName && shortQuery && agentName !== shortQuery) {
        label = `${agentName} · ${shortQuery}`;
      } else {
        label = agentName
          || shortQuery
          || (step ? customerStepLabel(planTaskLabel(step, index)) : `步骤 ${index + 1}`);
      }
      const status = step?.status
        ? viewStatusToTodo(step.status)
        : (todo?.status || "PENDING");
      return { id, label, status, agentName, query: queryOrContent };
    });
  }
  if (!Array.isArray(steps) || !steps.length) return [];
  return steps.map((task, index) => {
    const agentName = agentLabel(task?.ownerAgentId || task?.capabilityId) || "";
    const query = customerStepLabel(task?.query || task?.arguments?.query);
    const shortQuery = query.length > 20 ? "" : query;
    const label = agentName && shortQuery && agentName !== shortQuery
      ? `${agentName} · ${shortQuery}`
      : (agentName || shortQuery || customerStepLabel(planTaskLabel(task, index)));
    return {
      id: String(task?.taskId || task?.id || `step-${index}`),
      label,
      status: viewStatusToTodo(task?.status),
      agentName,
      query
    };
  });
}

function PlanTodoList({ todos, steps, focusIds, assignedLabel }) {
  const items = planTodosFrom({ todos, steps });
  if (!items.length) return null;
  return (
    <ul className="mba-plan-todos cpk:mb-3 cpk:m-0 cpk:list-none cpk:p-0 cpk:text-[13px] cpk:leading-6">
      {items.map((item) => {
        const meta = todoStatusMeta(item.status);
        const focused = focusIds instanceof Set && focusIds.size ? focusIds.has(item.id) : false;
        return (
          <li
            key={item.id}
            className={`cpk:flex cpk:items-start cpk:gap-2 cpk:py-0.5 ${
              meta.done ? "cpk:text-zinc-500" : focused ? "cpk:text-zinc-900 cpk:font-medium" : "cpk:text-zinc-700"
            }`}
          >
            <span
              className={`cpk:inline-flex cpk:w-4 cpk:shrink-0 cpk:justify-center ${meta.className}`}
              title={meta.label}
              aria-label={meta.label}
            >
              {meta.mark}
            </span>
            <span className={meta.done ? "cpk:line-through cpk:decoration-zinc-300" : undefined}>
              {item.label}
              {focused && assignedLabel ? (
                <span className="cpk:ml-2 cpk:text-[12px] cpk:font-normal cpk:text-emerald-700">{assignedLabel}</span>
              ) : null}
              {focused && !assignedLabel ? (
                <span className="cpk:ml-2 cpk:text-[12px] cpk:font-normal cpk:text-amber-700">待指定</span>
              ) : null}
            </span>
          </li>
        );
      })}
    </ul>
  );
}

function resolveHitlContent(content, args) {
  const fromArgs = args && typeof args === "object" ? args : {};
  const base = content && typeof content === "object" ? content : {};
  // Tool-call args are authoritative for this CopilotKit render; activity payload fills gaps.
  return { ...base, ...fromArgs };
}

function useMbaMobile() {
  const [mobile, setMobile] = useState(() => (
    typeof window !== "undefined" && window.matchMedia("(max-width: 720px)").matches
  ));
  useEffect(() => {
    const mq = window.matchMedia("(max-width: 720px)");
    const onChange = () => setMobile(mq.matches);
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, []);
  return mobile;
}

/** PC: centered OTP dialog. Mobile: bottom sheet + numeric pad. Fail keeps the confirm card. */
function AuthChallenge({ onSuccess, onCancel }) {
  const mobile = useMbaMobile();
  const [digits, setDigits] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  const tryVerify = useCallback((value) => {
    const next = String(value || "").replace(/\D/g, "").slice(0, 6);
    setDigits(next);
    if (next.length < 6) {
      setError("");
      return;
    }
    if (!verifyDemoAuthCode(next)) {
      setError("鉴权失败，请重试");
      setDigits("");
      return;
    }
    setBusy(true);
    onSuccess(next);
  }, [onSuccess]);

  const press = (key) => {
    if (busy) return;
    if (key === "back") {
      setDigits((prev) => prev.slice(0, -1));
      setError("");
      return;
    }
    // Functional update: pad clicks must not read a stale `digits` closure.
    setDigits((prev) => {
      const next = String(prev + key).replace(/\D/g, "").slice(0, 6);
      if (next.length < 6) {
        setError("");
        return next;
      }
      if (!verifyDemoAuthCode(next)) {
        setError("鉴权失败，请重试");
        return "";
      }
      setBusy(true);
      queueMicrotask(() => onSuccess(next));
      return next;
    });
  };

  const body = (
    <div
      className={`mba-auth ${mobile ? "mba-auth--sheet" : "mba-auth--dialog"}`}
      role="dialog"
      aria-modal="true"
      aria-labelledby="mba-auth-title"
    >
      <div className="mba-auth__panel">
        <div className="mba-auth__grab" hidden={!mobile} />
        <h3 id="mba-auth-title">身份验证</h3>
        <p>{mobile ? "请输入交易密码" : "请输入短信验证码完成鉴权"}</p>
        <div className="mba-auth__slots" aria-hidden="true">
          {Array.from({ length: 6 }, (_, i) => (
            <span key={i} className={digits[i] ? "is-filled" : ""}>
              {digits[i] ? (mobile ? "•" : digits[i]) : ""}
            </span>
          ))}
        </div>
        {!mobile ? (
          <input
            className="mba-auth__input"
            type="text"
            inputMode="numeric"
            autoComplete="one-time-code"
            maxLength={6}
            value={digits}
            autoFocus
            disabled={busy}
            onChange={(event) => tryVerify(event.target.value)}
            placeholder="6 位验证码"
          />
        ) : null}
        {error ? <div className="mba-auth__error">{error}</div> : null}
        {mobile ? (
          <div className="mba-auth__pad">
            {["1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "back"].map((key) => (
              <button
                key={key || "blank"}
                type="button"
                disabled={busy || !key}
                className={key === "back" ? "mba-auth__pad-back" : undefined}
                onClick={() => key && press(key)}
              >
                {key === "back" ? "⌫" : key}
              </button>
            ))}
          </div>
        ) : (
          <div className="mba-auth__actions">
            <button type="button" className="mba-auth__ghost" onClick={onCancel} disabled={busy}>取消</button>
            <button
              type="button"
              className="mba-auth__primary"
              disabled={busy || digits.length !== 6}
              onClick={() => tryVerify(digits)}
            >
              确认
            </button>
          </div>
        )}
        {mobile ? (
          <button type="button" className="mba-auth__ghost mba-auth__ghost--block" onClick={onCancel} disabled={busy}>
            取消
          </button>
        ) : null}
      </div>
    </div>
  );
  return createPortal(body, document.body);
}

/**
 * HITL — CopilotKit useRenderTool + CopilotChatSuggestionView.
 * Plan-confirm: single decision surface (plan + focus + pills); no parallel PLAN card.
 * Remount via key=interactionId so a new confirm is a fresh framework tool card.
 */
function HitlCard({ content, args, respond, result, messageId = "" }) {
  const interaction = resolveHitlContent(content, args);
  const options = ensureFundingOptions(
    Array.isArray(interaction?.options) ? interaction.options : [],
    interaction?.prompt || interaction?.title
  );
  const multi = String(interaction?.mode || "").toUpperCase() === "MULTI_SELECT";
  const minSelections = Number(interaction?.minSelections || 1);
  const maxSelections = Number(interaction?.maxSelections || (multi ? options.length : 1));
  const shape = hitlShape(interaction, options);
  const planConfirm = shape === "plan";
  const showPlanTodos = planConfirm || hasEmbeddedPlanTodos(interaction);
  const liveSteps = planStepsFromInteraction(interaction);
  const planStepsRef = useRef(liveSteps);
  if (liveSteps.length) planStepsRef.current = liveSteps;
  const planSteps = liveSteps.length ? liveSteps : planStepsRef.current;
  const liveFocus = resolveFocusTaskIds(interaction, planSteps);
  const focusIdsRef = useRef(liveFocus);
  if (liveFocus.size) focusIdsRef.current = liveFocus;
  const focusIds = liveFocus.size ? liveFocus : focusIdsRef.current;
  const rawPrompt = String(interaction?.prompt || interaction?.title || "");
  const livePrompt = shape === "plan"
    ? planConfirmFocus(rawPrompt)
    : cleanHitlPrompt(interaction?.prompt || interaction?.title, options);
  const askKey = String(interaction?.interactionId || messageId || "");
  const promptHold = useRef("");
  if (livePrompt) {
    promptHold.current = livePrompt;
    rememberCustomerAsk(askKey, livePrompt);
    if (messageId) rememberCustomerAsk(messageId, livePrompt);
  }
  const prompt = livePrompt || promptHold.current || recalledCustomerAsk(askKey, messageId);
  const submitLock = useRef(false);
  const [selected, setSelected] = useState(() => new Set());
  const [resolved, setResolved] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [loadingIndex, setLoadingIndex] = useState(-1);
  const [pendingAuth, setPendingAuth] = useState(null);
  const [pickedLabels, setPickedLabels] = useState(() => {
    if (typeof result === "string" && result.trim()) return result.trim();
    const selected = interaction?.selected;
    if (typeof selected === "string" && selected.trim()) return selected.trim();
    return "";
  });

  const optionKey = options.map((opt) => opt.optionId || opt.label || "").join("|");
  const optionKeyRef = useRef(optionKey);
  optionKeyRef.current = optionKey;
  useEffect(() => {
    setResolved(false);
    setSubmitting(false);
    submitLock.current = false;
    setSelected(new Set());
    if (typeof window !== "undefined") window.__mbaHitlClaim = null;
  }, [interaction?.interactionId]);
  useEffect(() => {
    // 换一批 replaces options; wiping options after a reply is not a new ask.
    if (!optionKey) return undefined;
    setSelected(new Set());
    setSubmitting(false);
    submitLock.current = false;
    return undefined;
  }, [optionKey]);

  useEffect(() => {
    const onResolved = (event) => {
      const detail = event?.detail || {};
      const mine = String(interaction?.interactionId || "");
      const claimed = String(detail.interactionId || "").replace(/^hitl-/, "");
      const toolId = String(detail.toolCallId || "");
      if (detail.settleConfirms) {
        const current = hitlShape(interaction, options);
        if (current === "confirm") setResolved(true);
        return;
      }
      if (!mine || (!claimed && !toolId)) return;
      const matches = claimed === mine
        || (toolId && (toolId === `hitl-${mine}` || toolId.endsWith(mine)));
      if (!matches) return;
      if (detail.displayText) setPickedLabels(String(detail.displayText));
      setResolved(true);
    };
    window.addEventListener("mba-hitl-resolved", onResolved);
    return () => window.removeEventListener("mba-hitl-resolved", onResolved);
  }, [interaction, options]);

  // Hide only this ask once it is complete. A later 换一批 mutates options on
  // the same activity — that must show again (selected leftover is not done).
  const done = resolved
    || interaction?.resolved === true
    || String(interaction?.status || "").toLowerCase() === "complete"
    || shape === "receipt";

  const suggestions = useMemo(
    () => options.map((opt) => {
      const checked = selected.has(opt.optionId);
      return {
        title: opt.label || opt.optionId,
        message: String(opt.optionId || opt.label || ""),
        className: checked
          ? "mba-hitl-pill mba-hitl-pill--selected"
          : "mba-hitl-pill",
        optionId: opt.optionId,
        isLoading: false
      };
    }),
    [options, selected]
  );

  const hitlRootRef = useRef(null);
  useEffect(() => {
    if (done) return undefined;
    const node = hitlRootRef.current;
    if (!node) return undefined;
    const id = window.requestAnimationFrame(() => {
      node.scrollIntoView({ block: "end", behavior: "smooth" });
    });
    return () => window.cancelAnimationFrame(id);
  }, [done, interaction?.interactionId, optionKey]);

  // Keep the ask in the transcript after the customer replies. The user
  // bubble is the answer; vanishing the question leaves a blank gap.
  if (done && shape !== "receipt" && !showPlanTodos) {
    return prompt
      ? <AssistantAskCopy text={prompt} />
      : <div className="mba-activity-skip" hidden />;
  }

  const submitChoice = async (chosen, index = -1, extras = {}) => {
    if (done || submitting || submitLock.current || !chosen.length) return;
    if (chosen.length < minSelections || chosen.length > maxSelections) {
      window.dispatchEvent(new CustomEvent("mba-toast", {
        detail: { message: `请选择 ${minSelections}${maxSelections > minSelections ? `-${maxSelections}` : ""} 项` }
      }));
      return;
    }
    if (isSecondaryConfirm(interaction) && chosen.some(isConfirmChoice) && !extras.verified) {
      setPendingAuth({ chosen, index });
      return;
    }
    const claimKey = String(interaction?.interactionId || "hitl");
    const now = Date.now();
    if (typeof window !== "undefined") {
      if (window.__mbaHitlClaim === claimKey && now - (window.__mbaHitlClaimAt || 0) < 2500) {
        return;
      }
      window.__mbaHitlClaim = claimKey;
      window.__mbaHitlClaimAt = now;
    }
    submitLock.current = true;
    setSubmitting(true);
    if (index >= 0) setLoadingIndex(index);
    const allSelected = chosen.length === options.length && chosen.length > 1;
    const requestText = allSelected ? "全部" : chosen.map((opt) => opt.optionId).join("，");
    const displayText = chosen.map((opt) => opt.label || opt.optionId).join("、");
    const pending = (typeof window !== "undefined" && window.__mbaPendingHitl) || {};
    const toolCallId = pending.toolCallId
      || (interaction?.interactionId ? `hitl-${interaction.interactionId}` : null);
    const submittedKey = optionKey;
    try {
      // Prefer MbaCopilot.send so we can set hitl_passthrough; bare respond() cannot.
      if (window.MbaCopilot?.send) {
        await window.MbaCopilot.send(requestText, {
          ...(toolCallId ? {
            toolResults: [{ toolCallId, content: requestText, role: "tool" }]
          } : {}),
          hitlPassthrough: true,
          ...(extras.verificationCode
            ? { arguments: { verificationCode: extras.verificationCode } }
            : {})
        });
      } else if (typeof respond === "function") {
        await respond(requestText);
      }
      if (optionKeyRef.current !== submittedKey) return;
      if (typeof window !== "undefined") {
        window.__mbaPendingHitl = null;
        window.dispatchEvent(new CustomEvent("mba-hitl-resolved", {
          detail: {
            displayText,
            requestText,
            toolCallId,
            interactionId: interaction?.interactionId || null
          }
        }));
      }
      setPickedLabels(displayText);
      setResolved(true);
    } finally {
      setSubmitting(false);
      setLoadingIndex(-1);
    }
  };

  const onSelectSuggestion = async (suggestion, index) => {
    if (done || submitting || submitLock.current) return;
    const optionId = suggestion.optionId || suggestion.message;
    if (!multi) {
      const chosen = options.filter((opt) => opt.optionId === optionId);
      setSelected(new Set([optionId]));
      await submitChoice(chosen, index);
      return;
    }
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(optionId)) next.delete(optionId);
      else next.add(optionId);
      return next;
    });
  };

  const onConfirmMulti = async () => {
    const chosen = options.filter((opt) => selected.has(opt.optionId));
    await submitChoice(chosen);
  };

  const showChooser = !done && shape !== "open" && options.length > 0;
  const receipt = shape === "receipt";
  const cardTitle = done
    ? ({
      plan: "已确认办理计划",
      confirm: "已确认提交",
      receipt: "办理信息",
      open: "已回复",
      choice: "已确认选择"
    })[shape]
    : ({
      plan: "请确认办理计划",
      confirm: "请确认提交",
      open: "请回复",
      choice: "需要您选择"
    })[shape];
  const statusLabel = done
    ? "已完成"
    : (shape === "open" ? "待回复" : shape === "choice" ? "待选择" : "待确认");

  const liftPrompt = !done && !showPlanTodos && Boolean(prompt)
    && (shape === "choice" || shape === "confirm" || shape === "open");
  return (
    <div ref={hitlRootRef} className="mba-hitl-anchor">
      {liftPrompt ? <AssistantAskCopy text={prompt} /> : null}
    <StandardCpkCard
      name={cardTitle}
      status={done ? "complete" : "warn"}
      statusLabel={statusLabel}
      hideChrome={!done && (shape === "choice" || shape === "confirm" || shape === "open") && !showPlanTodos}
      testId="mba-activity-hitl"
    >
      {pendingAuth && !done ? (
        <AuthChallenge
          onSuccess={(code) => {
            const next = pendingAuth;
            setPendingAuth(null);
            submitChoice(next.chosen, next.index, { verified: true, verificationCode: code });
          }}
          onCancel={() => setPendingAuth(null)}
        />
      ) : null}
      {done ? (
        <div className="mba-hitl-body">
          {showPlanTodos && (planSteps.length || (interaction?.plan?.todoItems || interaction?.todoItems)?.length) ? (
            <PlanTodoList
              todos={interaction?.plan?.todoItems || interaction?.todoItems}
              steps={planSteps}
              focusIds={focusIds}
              assignedLabel={pickedLabels || "已指定"}
            />
          ) : null}
          {receipt ? (
            <ul className="cpk:m-0 cpk:list-none cpk:p-0 cpk:text-[13px] cpk:leading-6 cpk:text-zinc-800">
              {options.map((opt) => (
                <li key={opt.optionId || opt.label}>{opt.label || opt.optionId}</li>
              ))}
            </ul>
          ) : (
            <div className="cpk:text-[13px] cpk:text-zinc-700">
              {shape === "open" ? "已回复" : "已选择"}：{pickedLabels || "—"}
            </div>
          )}
        </div>
      ) : (
        <div className="mba-hitl-body">
          {showPlanTodos && (planSteps.length || (interaction?.plan?.todoItems || interaction?.todoItems)?.length) ? (
            <PlanTodoList
              todos={interaction?.plan?.todoItems || interaction?.todoItems}
              steps={planSteps}
              focusIds={focusIds}
            />
          ) : null}
          {receipt ? (
            <ul className="cpk:mb-3 cpk:m-0 cpk:list-none cpk:p-0 cpk:text-[13px] cpk:leading-6 cpk:text-zinc-800">
              {options.map((opt) => (
                <li key={opt.optionId || opt.label}>{opt.label || opt.optionId}</li>
              ))}
            </ul>
          ) : liftPrompt ? null : looksLikeMarkdown(prompt) ? (
            <div className="mba-hitl-prompt cpk:mb-3">
              <MarkdownBlock text={prompt} />
            </div>
          ) : (
            <div className="mba-hitl-prompt cpk:mb-3 cpk:text-[14px] cpk:font-medium cpk:text-zinc-900">{prompt}</div>
          )}
          {showChooser ? (
            <div className="mba-hitl-suggestions">
              {suggestions.map((suggestion, index) => (
                <button
                  key={suggestion.optionId || suggestion.message || index}
                  type="button"
                  className={suggestion.className || "mba-hitl-pill"}
                  disabled={submitting}
                  onClick={() => onSelectSuggestion(suggestion, index)}
                >
                  {suggestion.title}
                </button>
              ))}
            </div>
          ) : null}
          {multi && showChooser ? (
            <div className="cpk:mt-3">
              <button
                type="button"
                className="mba-hitl-pill mba-hitl-pill--confirm"
                disabled={submitting || selected.size < minSelections}
                onClick={() => {
                  if (!submitting && !submitLock.current && selected.size >= minSelections) onConfirmMulti();
                }}
              >
                {submitting ? "提交中…" : "确认选择"}
              </button>
            </div>
          ) : null}
        </div>
      )}
    </StandardCpkCard>
    </div>
  );
}

/**
 * Default tool cards: CopilotKit chrome + reusable business-result body.
 * No debug 参数/原始结果 dump — business body only. Card-level pill only when
 * parseToolAction returns (not for activity/catalog row lists).
 */
function MbaToolCard({ name, status, result }) {
  if (isPlumbingTool(name)) return null;
  const title = toolLabel(name);
  const resolvedStatus = effectiveToolStatus(name, status, result);
  const isActive = resolvedStatus === "inProgress" || resolvedStatus === "executing" || resolvedStatus === "running";
  const isPendingConfirm = resolvedStatus === "need_user" || resolvedStatus === "NEED_USER" || resolvedStatus === "warn";
  const isHeld = resolvedStatus === "held" || resolvedStatus === "HELD";
  const action = parseToolAction(name, result);
  const view = inspectBusinessResult(result);
  const [phase, setPhase] = useState("idle");
  const ask = looksLikeInlineAskSummary(view?.summary) ? String(view.summary).trim() : "";
  const dump = isProcessDumpTool(name, result);
  if (looksLikeMarkdown(view?.summary) || view?.kind === "compare") return null;
  if (isActive && !isPendingConfirm && !isHeld) return null;
  return (
    <>
      {ask ? <p className="mba-assistant-copy">{ask}</p> : null}
    <StandardCpkCard
      name={title}
      status={isHeld ? "warn" : resolvedStatus}
      statusLabel={toolStatusLabel(resolvedStatus)}
      defaultExpanded={!dump}
      collapseAfterMs={0}
      testId={`mba-tool-${String(name || "generic").replace(/[^a-z0-9._-]+/gi, "-")}`}
    >
      {isActive ? "正在办理…" : isHeld ? (
        <div data-testid="mba-held-gate" className="mba-slot-fill-hint" style={{ whiteSpace: "pre-wrap", lineHeight: 1.5 }}>
          {heldGateMessage(result)}
        </div>
      ) : isPendingConfirm ? (
        <div className="mba-slot-fill-hint" style={{ whiteSpace: "pre-wrap", lineHeight: 1.5 }}>
          请确认后继续办理
        </div>
      ) : (
        <div className="cpk:grid cpk:gap-3">
          <BusinessResultBody result={result} name={name} />
          {action ? (
            <CopilotChatSuggestionView
              className="mba-nav-actions"
              suggestions={[{
                title: phase === "idle"
                  ? action.actionLabel
                  : (phase === "away" ? "模拟返回" : "已返回"),
                message: phase === "idle" ? "go" : "back",
                className: phase === "done"
                  ? "mba-hitl-pill mba-hitl-pill--selected"
                  : "mba-hitl-pill mba-hitl-pill--confirm"
              }]}
              onSelectSuggestion={async () => {
                if (phase === "done") return;
                if (phase === "idle") {
                  setPhase("away");
                  if (action.deeplink && /^https?:\/\//i.test(action.deeplink)) {
                    window.open(action.deeplink, "_blank", "noopener,noreferrer");
                  }
                  window.dispatchEvent(new CustomEvent("mba-toast", {
                    detail: { message: action.toast }
                  }));
                  return;
                }
                setPhase("done");
                window.dispatchEvent(new CustomEvent("mba-toast", {
                  detail: { message: "已返回对话（演示 resume）" }
                }));
                if (typeof window.MbaCopilot?.send === "function") {
                  await window.MbaCopilot.send("已完成，请继续", {
                    resume: {
                      kind: action.resumeKind,
                      toolId: action.resumeToolId,
                      sourceCapabilityId: action.resumeToolId
                    }
                  });
                }
              }}
            />
          ) : null}
        </div>
      )}
    </StandardCpkCard>
    </>
  );
}

/**
 * Official CopilotKit reasoning slots only:
 * - header label = latest step (not "Thought for Xs")
 * - content uses framework default (Streamdown), not a custom plain-text view
 */
function MbaReasoningMessage(props) {
  const lines = String(props.message?.content || "")
    .split(/\n+/)
    .map((line) => line.trim())
    .filter(Boolean);
  const latestStep = lines.length ? lines[lines.length - 1] : null;
  return (
    <CopilotChatReasoningMessage
      {...props}
      header={({ isOpen, hasContent, isStreaming, onClick, className, label, ...rest }) => (
        <CopilotChatReasoningMessage.Header
          {...rest}
          className={className}
          isOpen={isOpen}
          hasContent={hasContent}
          isStreaming={isStreaming}
          onClick={onClick}
          label={latestStep || (isStreaming ? "Thinking…" : label)}
        />
      )}
    />
  );
}

function SlotFillCard({ missing, rawHint, fieldOptions }) {
  const labels = missing.map((key) => fieldLabel(key));
  const hint = labels.length
    ? (labels.length === 1
      ? `请告诉我${labels[0]}。`
      : `请补充以下信息后继续办理。`)
    : rawHint;
  const optionsByField = useMemo(() => new Map(
    (fieldOptions || [])
      .filter((row) => row && typeof row === "object" && row.field)
      .map((row) => [String(row.field), row])
  ), [fieldOptions]);
  const freeKeys = missing.filter((key) => {
    const opts = optionsByField.get(key)?.options;
    return !(Array.isArray(opts) && opts.length);
  });
  const [drafts, setDrafts] = useState(() => Object.fromEntries(freeKeys.map((k) => [k, ""])));
  const [busy, setBusy] = useState(false);
  const [sent, setSent] = useState(false);

  const filledCount = freeKeys.filter((k) => String(drafts[k] || "").trim()).length;
  const canSubmit = freeKeys.length > 0 && filledCount === freeKeys.length && !busy && !sent;

  const submitFreeText = useCallback(async () => {
    if (!canSubmit || typeof window.MbaCopilot?.send !== "function") return;
    const parts = freeKeys
      .map((key) => {
        const value = String(drafts[key] || "").trim();
        if (!value) return "";
        const label = optionsByField.get(key)?.label
          ? String(optionsByField.get(key).label)
          : fieldLabel(key);
        return `${label}${value}`;
      })
      .filter(Boolean);
    if (!parts.length) return;
    setBusy(true);
    try {
      await window.MbaCopilot.send(parts.join(" "));
      setSent(true);
    } finally {
      setBusy(false);
    }
  }, [canSubmit, drafts, freeKeys, optionsByField]);

  if (sent) {
    return <AssistantAskCopy text={hint || rawHint} />;
  }
  return (
    <StandardCpkCard
      name="信息补全"
      status="warn"
      statusLabel="待补充"
      defaultExpanded
      testId="mba-activity-slot-fill"
    >
      <div className="mba-slot-fill" data-testid="mba-slot-fill-body">
        <div className="mba-slot-fill-hint">{hint || rawHint}</div>
        {missing.length ? (
          <ul className="mba-slot-fill-list" aria-label="待填参数">
            {missing.map((key, index) => {
              const enumRow = optionsByField.get(key);
              const options = Array.isArray(enumRow?.options) ? enumRow.options : [];
              const label = enumRow?.label ? String(enumRow.label) : fieldLabel(key);
              const hasEnum = options.length > 0;
              return (
                <li key={`${key}-${index}`} className="mba-slot-fill-item">
                  <div className="mba-slot-fill-item__row">
                    <label className="mba-slot-fill-item__label" htmlFor={hasEnum ? undefined : `mba-slot-${key}`}>
                      {label}
                    </label>
                    {hasEnum || sent ? (
                      <span className="mba-slot-fill-item__badge">
                        {sent && !hasEnum ? "已填" : "待填"}
                      </span>
                    ) : (
                      <span className="mba-slot-fill-item__badge">
                        {String(drafts[key] || "").trim() ? "已填" : "待填"}
                      </span>
                    )}
                  </div>
                  {hasEnum ? (
                    <CopilotChatSuggestionView
                      className="mba-hitl-suggestions mba-slot-fill-enums"
                      suggestions={options.map((opt) => ({
                        title: String(opt.label || opt.value || ""),
                        message: String(opt.label || opt.value || ""),
                        className: "mba-hitl-pill"
                      }))}
                      onSelectSuggestion={async (suggestion) => {
                        if (typeof window.MbaCopilot?.send === "function") {
                          await window.MbaCopilot.send(suggestion.message || suggestion.title);
                        }
                      }}
                    />
                  ) : (
                    <input
                      id={`mba-slot-${key}`}
                      className="mba-slot-fill-input"
                      type="text"
                      inputMode={/amount|金额|money|sum/i.test(key) || /金额/.test(label) ? "decimal" : "text"}
                      placeholder={`请输入${label}`}
                      value={drafts[key] ?? ""}
                      disabled={busy || sent}
                      autoComplete="off"
                      data-testid={`mba-slot-input-${key}`}
                      onChange={(e) => {
                        const value = e.target.value;
                        setDrafts((prev) => ({ ...prev, [key]: value }));
                      }}
                      onKeyDown={(e) => {
                        if (e.key === "Enter") {
                          e.preventDefault();
                          submitFreeText();
                        }
                      }}
                    />
                  )}
                </li>
              );
            })}
          </ul>
        ) : null}
        {freeKeys.length ? (
          <button
            type="button"
            className="mba-slot-fill-submit"
            data-testid="mba-slot-fill-submit"
            disabled={!canSubmit}
            onClick={submitFreeText}
          >
            {sent ? "已提交" : busy ? "提交中…" : freeKeys.length === 1 ? "确认提交" : "一并提交"}
          </button>
        ) : null}
        <div className="mba-slot-fill-tip">
          {freeKeys.length
            ? "可在卡片内填写后点提交，也可在下方输入框一次性回复。"
            : labels.length
              ? `可点选上方选项，或在下方输入框回复，例如「${labels.slice(0, Math.min(3, labels.length)).join(" ")}」`
              : "可在下方输入框一次性回复。"}
        </div>
      </div>
    </StandardCpkCard>
  );
}

function liveMessages(agent) {
  const raw = typeof window !== "undefined" && Array.isArray(window.__mbaCopilotAgent?.messages)
    ? window.__mbaCopilotAgent.messages
    : null;
  return raw || agent?.messages || [];
}

function MbaThinkTrace({ messageId }) {
  const { agent } = useAgent({ agentId: AGENT_ID });
  const [, setTick] = useState(0);
  const slice = turnSliceContaining(liveMessages(agent), messageId);
  useEffect(() => {
    const bump = () => setTick((value) => value + 1);
    window.addEventListener("mba-live-trace", bump);
    const id = slice.latest ? window.setInterval(bump, 400) : 0;
    return () => {
      window.removeEventListener("mba-live-trace", bump);
      if (id) window.clearInterval(id);
    };
  }, [slice.latest]);
  const live = slice.latest && typeof window !== "undefined" ? window.__mbaLiveTrace : null;
  const now = Date.now();
  const heldLive = live ? {
    calls: (live.calls || []).map((row) => ({
      ...row,
      done: !!row.done && now - (Number(row.startedAt) || now) >= 480
    }))
  } : null;
  const trace = collectProcessTrace(slice.turn, heldLive);
  const running = slice.latest && !turnHasCustomerReply(slice.turn)
    && (trace.running || !!agent?.isRunning || !!live?.calls?.some((row) => !row.done));
  const skillMsg = [...slice.turn].reverse().find((row) => String(row?.activityType || "") === "SKILL");
  const skillWait = running ? skillWaitLabel(skillMsg?.content, toolLabel) : "";
  const fromTrace = tracePhaseCopy(trace, running);
  const title = (running && !trace.running && skillWait) || fromTrace || skillWait;
  const rows = Array.isArray(trace.calls) ? trace.calls.filter((row) => String(row?.label || "").trim()) : [];
  const hitlOpen = (slice.turn || []).some((row) => {
    const type = String(row?.activityType || "");
    if (type !== "HITL" && type !== "interaction_required") return false;
    const content = row?.content && typeof row.content === "object" ? row.content : {};
    return content.resolved !== true && String(content.status || "").toLowerCase() !== "complete";
  });
  const assistantText = [...(slice.turn || [])].reverse().find((row) => (
    String(row?.role || "") === "assistant" && !row?.activityType
  ));
  const notes = running && !hitlOpen ? workNotesPreview(assistantText?.content) : "";
  if (!title && !rows.length) return null;
  return (
    <div className="mba-think" data-testid="mba-think-trace">
      <div className="mba-think__head">
        <span className={`mba-think__dot${running ? " is-busy" : " is-done"}`} aria-hidden="true" />
        <span className="mba-think__title">{title || (running ? "正在办理" : "办理记录")}</span>
      </div>
      {rows.length ? (
        <ol className="mba-think__list">
          {rows.map((row) => (
            <li key={row.id || row.label} className="mba-think__row">
              <span
                className={`mba-think__row-mark${row.done ? " is-done" : " is-busy"}`}
                aria-hidden="true"
              />
              <span className={`mba-think__row-k${row.done ? "" : " is-busy"}`}>{row.label}</span>
              <span className="mba-think__row-v">{row.done ? "好了" : "进行中"}</span>
            </li>
          ))}
        </ol>
      ) : null}
      {notes ? <p className="mba-think__notes">{notes}</p> : null}
    </div>
  );
}

function activityRender(activityType, content, messageId = "") {
  if (activityType === "INTENT") return null;
  if (activityType === "PROCESS") {
    return null;
  }
  if (activityType === "POLISH") {
    return null;
  }
  switch (activityType) {
    case "HITL":
    case "interaction_required": {
      const interaction = content && typeof content === "object" ? content : null;
      if (!interaction) return null;
      const resolved = interaction.resolved === true
        || String(interaction.status || "").toLowerCase() === "complete";
      const hasChooser = (
        Array.isArray(interaction.options) && interaction.options.length
        || interaction.prompt
        || interaction.interactionId
        || resolved
      );
      if (!hasChooser) return null;
      const id = String(messageId || interaction.interactionId || "hitl");
      return (
        <HitlCard
          key={id}
          messageId={String(messageId || "")}
          args={interaction}
          content={interaction}
        />
      );
    }
    case "PLAN":
      return null;
    case "SLOT_FILL": {
      // Final 追问 must be visible — not folded into reasoning.
      // Pipeline step dumps (stage=slot_fill, outcome=delegate/ok/…) must not paint 信息补全.
      if (content?.stage) return null;
      const missing = Array.isArray(content?.missing)
        ? content.missing.map((x) => String(x || "").trim()).filter(Boolean)
        : (content?.field ? [String(content.field).trim()].filter(Boolean) : []);
      const rawHint = content?.hint ? String(content.hint).trim() : "";
      if (!rawHint && !missing.length) return null;
      return (
        <SlotFillCard
          missing={missing}
          rawHint={rawHint}
          fieldOptions={Array.isArray(content?.fieldOptions) ? content.fieldOptions : []}
        />
      );
    }
    case "REFLECTION": {
      const rejected = content?.accepted === false
        || String(content?.status || "").toLowerCase() === "rejected";
      if (!rejected) return null;
      const effectiveGoal = content?.effectiveGoal ? String(content.effectiveGoal).trim() : "";
      const query = content?.query ? String(content.query).trim() : "";
      const showGoalHint = rejected && effectiveGoal
        && query && effectiveGoal !== query;
      return (
        <StandardCpkCard
          name="结果评估"
          status={rejected ? "warn" : "complete"}
          statusLabel={rejected ? "需补全" : "已达标"}
          defaultExpanded={rejected}
          testId="mba-activity-reflection"
        >
          <div className="cpk:space-y-1">
            <div>{activitySummary("REFLECTION", content)}</div>
            {showGoalHint ? (
              <div className="cpk:text-[12px] cpk:text-zinc-500 cpk:dark:text-zinc-400">
                按上一目标：{effectiveGoal.length > 40 ? `${effectiveGoal.slice(0, 40)}…` : effectiveGoal}
              </div>
            ) : null}
          </div>
        </StandardCpkCard>
      );
    }
    case "SKILL":
      return null;
    default:
      return <DefaultActivityCard activityType={activityType} content={content} />;
  }
}

function MbaActivityView(props) {
  const { agent } = useAgent({ agentId: AGENT_ID });
  const id = String(props.message?.id || props.id || "");
  const inner = props.activityType === "PROCESS"
    ? (isTraceHost(liveMessages(agent), id) ? <MbaThinkTrace messageId={id} /> : null)
    : activityRender(props.activityType, props.content, id);
  if (!inner) return <div className="mba-activity-skip" hidden />;
  return inner;
}

/** All AG-UI activity events → CopilotKit default card chrome (+ HITL via tool renderer). */
const ACTIVITY_RENDERERS = [
  { activityType: "PROCESS", content: AnyContent, render: MbaActivityView },
  { activityType: "PLAN", content: AnyContent, render: MbaActivityView },
  { activityType: "SLOT_FILL", content: AnyContent, render: MbaActivityView },
  { activityType: "HITL", content: AnyContent, render: MbaActivityView },
  { activityType: "interaction_required", content: AnyContent, render: MbaActivityView },
  { activityType: "REPLY_CORRECTED", content: AnyContent, render: MbaActivityView },
  { activityType: "reply_corrected", content: AnyContent, render: MbaActivityView },
  { activityType: "REFLECTION", content: AnyContent, render: MbaActivityView },
  { activityType: "POLISH", content: AnyContent, render: MbaActivityView },
  { activityType: "SKILL", content: AnyContent, render: MbaActivityView },
  { activityType: "*", content: AnyContent, render: MbaActivityView }
];

/**
 * HITL via useRenderTool (not useHumanInTheLoop): registering a frontend
 * tool handler fights HttpAgent SSE TOOL_CALL_* and drops assistant messages.
 * Resume still goes through MbaCopilot.send(+ toolResults).
 */
function ToolUiBridge() {
  useRenderTool({
    name: "hitl.interaction",
    parameters: AnyArgs,
    // HITL display: ACTIVITY_SNAPSHOT + stable messageId (see activityRender). Keep tool registered
    // so TOOL_CALL_* / toolResults resume works; suppress duplicate card when activity owns UX.
    render: () => null
  });
  useDefaultRenderTool({
    render: ({ name, status, parameters, result }) => {
      if (name === "hitl.interaction") return null;
      const resolvedStatus = effectiveToolStatus(name, status, result);
      return (
        <MbaToolCard
          name={name}
          status={resolvedStatus}
          parameters={parameters}
          result={result}
        />
      );
    }
  });
  return null;
}

function MbaRunIndicator() {
  return null;
}

function EvidenceBridge({ agentId }) {
  const { agent, isReady } = useAgent({ agentId });
  const lastSerialized = useRef("");
  const pipelineRef = useRef([]);
  const lastLeadRaw = useRef(null);

  useEffect(() => {
    if (!agent) return undefined;
    const pushState = (state) => {
      const payload = state && typeof state === "object" ? { ...state } : {};
      const incomingLead = payload.lead_out || payload.leadOut || payload.metadata?.leadOut;
      if (incomingLead && typeof incomingLead === "object") {
        lastLeadRaw.current = incomingLead;
      } else if (lastLeadRaw.current) {
        payload.lead_out = lastLeadRaw.current;
      }
      if (pipelineRef.current.length) {
        const existing = Array.isArray(payload.pipeline_steps) ? payload.pipeline_steps : [];
        const merged = existing.slice();
        pipelineRef.current.forEach((step) => {
          const key = `${step.stage || ""}:${step.nestedAgent || false}:${step.capabilityId || ""}`;
          const has = merged.some((row) =>
            `${row.stage || ""}:${row.nestedAgent || false}:${row.capabilityId || ""}` === key
            && (row.durationMs ?? row.duration_ms) === (step.durationMs ?? step.duration_ms)
          );
          if (!has) merged.push(step);
        });
        payload.pipeline_steps = merged;
      }
      const serialized = JSON.stringify(payload);
      if (serialized === lastSerialized.current) return;
      lastSerialized.current = serialized;
      emitSnapshot(payload);
    };

    pushState(agent.state);

    const { unsubscribe } = agent.subscribe({
      onRunInitialized: () => {
        pipelineRef.current = [];
        lastSerialized.current = "";
        if (typeof window !== "undefined") {
          window.__mbaLiveTrace = { calls: [] };
          window.dispatchEvent(new CustomEvent("mba-live-trace"));
          window.__mbaPendingHitl = null;
          window.dispatchEvent(new CustomEvent("mba-hitl-pending"));
        }
        lastLeadRaw.current = null;
        emitStatus({ busy: true, label: "正在办理" });
      },
      onStateChanged: ({ state }) => pushState(state),
      onStateSnapshotEvent: ({ event }) => {
        if (event?.snapshot) pushState(event.snapshot);
      },
      onRunFinalized: () => emitStatus({ busy: false, label: "就绪" }),
      onRunFailed: ({ error }) => {
        emitStatus({ busy: false, label: "失败", error: error?.message || String(error || "") });
      },
      onEvent: ({ event }) => {
        if (!event) return;
        if (event.type === "STEP_STARTED" && event.stepName) {
          emitStatus({ busy: true, label: customerStageLabel(event.stepName) });
        }
        if (event.type === "STEP_FINISHED") {
          const detail = event.rawEvent && typeof event.rawEvent === "object"
            ? event.rawEvent
            : {
              stage: event.stepName,
              outcome: event.metadata?.outcome,
              durationMs: event.metadata?.durationMs
            };
          if (detail && detail.stage) {
            pipelineRef.current = pipelineRef.current.concat([detail]);
            pushState({
              ...(agent.state || {}),
              status: "STREAMING",
              agent_id: "agent.mobile-banking-assistant",
              pipeline_steps: pipelineRef.current.slice()
            });
          }
        }
        if (event.type === "TOOL_CALL_START") {
          const name = event.toolCallName || "tool";
          if (typeof window !== "undefined") {
            window.__mbaLiveTrace = liveTracePush(window.__mbaLiveTrace, {
              id: event.toolCallId,
              name,
              done: false
            });
            window.dispatchEvent(new CustomEvent("mba-live-trace"));
          }
          emitStatus({
            busy: true,
            label: name === "hitl.interaction" ? customerActivityLabel("HITL") : `正在${toolLabel(name)}`
          });
          if (event.toolCallName === "hitl.interaction") {
            if (typeof window !== "undefined") {
              window.__mbaPendingHitl = {
                ...(window.__mbaPendingHitl || {}),
                toolCallId: event.toolCallId,
                toolCallName: event.toolCallName
              };
              window.dispatchEvent(new CustomEvent("mba-hitl-pending"));
            }
            emitSnapshot({
              ...(agent.state || {}),
              pendingToolCall: {
                toolCallId: event.toolCallId,
                toolCallName: event.toolCallName
              }
            });
          }
        }
        if (event.type === "TOOL_CALL_END" || event.type === "TOOL_CALL_RESULT") {
          if (typeof window !== "undefined") {
            window.__mbaLiveTrace = liveTracePush(window.__mbaLiveTrace, {
              id: event.toolCallId,
              name: event.toolCallName || "",
              result: event.result ?? event.content,
              done: true
            });
            window.dispatchEvent(new CustomEvent("mba-live-trace"));
          }
        }
        if (event.type === "ACTIVITY_SNAPSHOT") {
          const activityType = String(event.activityType || "");
          const planLabel = activityType === "PLAN"
            ? progressingStepLabel(planTodosFrom({
                todos: Array.isArray(event.content?.todoItems) ? event.content.todoItems : [],
                steps: Array.isArray(event.content?.tasks) ? event.content.tasks : []
              }))
            : activityType === "PROCESS"
              ? processCurrentLabel(event.content)
              : activityType === "SKILL"
                ? skillWaitLabel(event.content, toolLabel)
                : "";
          if (activityType === "HITL") {
            const hitlContent = event.content || {};
            const resolved = hitlContent.resolved === true
              || String(hitlContent.status || "").toLowerCase() === "complete";
            if (typeof window !== "undefined") {
              if (resolved) {
                window.__mbaPendingHitl = null;
                if (hitlContent.interactionId) {
                  window.dispatchEvent(new CustomEvent("mba-hitl-resolved", {
                    detail: { interactionId: hitlContent.interactionId }
                  }));
                }
              } else {
                const prevId = String(window.__mbaPendingHitl?.interaction?.interactionId || "");
                const nextId = String(hitlContent.interactionId || "");
                if (prevId && nextId && prevId !== nextId) {
                  window.dispatchEvent(new CustomEvent("mba-hitl-resolved", {
                    detail: { interactionId: prevId }
                  }));
                }
                const receiptOpts = Array.isArray(hitlContent.options) ? hitlContent.options : [];
                if (looksLikeReceiptOptions(receiptOpts)) {
                  window.dispatchEvent(new CustomEvent("mba-hitl-resolved", {
                    detail: { settleConfirms: true }
                  }));
                }
                window.__mbaPendingHitl = {
                  ...(window.__mbaPendingHitl || {}),
                  interaction: hitlContent
                };
                window.dispatchEvent(new CustomEvent("mba-hitl-pending"));
              }
            }
            emitSnapshot({
              ...(agent.state || {}),
              interaction: resolved ? null : (hitlContent || agent.state?.interaction || null),
              status: resolved ? agent.state?.status : "NEED_USER"
            });
            emitStatus({ busy: false, label: customerActivityLabel("HITL") });
          } else {
            const currentTool = String(event.content?.currentTool || "").trim();
            if (currentTool && typeof window !== "undefined") {
              window.__mbaLiveTrace = liveTracePush(window.__mbaLiveTrace, {
                name: currentTool,
                done: false
              });
              window.dispatchEvent(new CustomEvent("mba-live-trace"));
            }
            emitStatus({
              busy: true,
              label: planLabel || customerActivityLabel(activityType)
            });
          }
        }
        if (event.type === "TEXT_MESSAGE_START" || event.type === "TEXT_MESSAGE_CONTENT") {
          emitStatus({ busy: true, label: "正在整理回复" });
        }
      }
    });
    return unsubscribe;
  }, [agent, isReady]);

  return null;
}

const LeadOutContext = React.createContext({
  leadOut: null,
  journeyDone: false,
  clearLeadOut: () => {}
});

function journeySettledStatus(snap) {
  const status = String(snap?.status || "").toUpperCase();
  return status === "COMPLETED" || status === "REJECTED" || status === "FAILED";
}

function snapshotInteraction(snap) {
  const direct = snap?.interaction;
  if (direct && typeof direct === "object") return direct;
  if (typeof window === "undefined") return null;
  const pending = window.__mbaPendingHitl?.interaction;
  return pending && typeof pending === "object" ? pending : null;
}

function snapshotInteractionOptions(interaction) {
  if (!interaction || typeof interaction !== "object") return [];
  if (Array.isArray(interaction.options)) return interaction.options;
  const first = Array.isArray(interaction.questions) ? interaction.questions[0] : null;
  return Array.isArray(first?.options) ? first.options : [];
}

function waitingChooser(snap) {
  const interaction = snapshotInteraction(snap);
  if (interaction?.resolved === true) return false;
  if (looksLikeReceiptOptions(snapshotInteractionOptions(interaction))) return false;
  const status = String(snap?.status || "").toUpperCase();
  if (status === "NEED_USER") return true;
  return Boolean(interaction && snapshotInteractionOptions(interaction).length > 0);
}

function openHitlChooser(messages) {
  for (const message of messages || []) {
    if (message?.role !== "activity") continue;
    const type = String(message.activityType || "");
    if (type !== "HITL" && type !== "interaction_required") continue;
    const content = message.content && typeof message.content === "object" ? message.content : {};
    if (content.resolved === true || String(content.status || "").toLowerCase() === "complete") continue;
    if (looksLikeReceiptOptions(snapshotInteractionOptions(content))) continue;
    if (snapshotInteractionOptions(content).length > 0) return true;
  }
  return false;
}

function parseLeadOutSnapshot(snap) {
  if (!snap || typeof snap !== "object") return null;
  const raw = snap.lead_out || snap.leadOut || snap.metadata?.leadOut;
  if (!raw || typeof raw !== "object") return null;
  const items = Array.isArray(raw.items) ? raw.items : [];
  const ids = Array.isArray(raw.capabilityIds) ? raw.capabilityIds : [];
  const names = Array.isArray(raw.names) ? raw.names : [];
  const cards = items.length
    ? items.map((item) => ({
        capabilityId: String(item.capabilityId || "").trim(),
        name: String(item.name || item.capabilityId || "").trim()
      })).filter((item) => item.capabilityId)
    : ids.map((id, index) => ({
        capabilityId: String(id).trim(),
        name: String(names[index] || id).trim()
      })).filter((item) => item.capabilityId);
  const type = String(raw.type || (cards.length ? "buttons" : "ask")).toLowerCase();
  if (!cards.length && type !== "ask") return null;
  return {
    type,
    hint: String(raw.hint || "").trim(),
    items: type === "ask" ? [] : cards
  };
}

function isLatestAssistantMessage(messages, messageId) {
  if (!messageId || !Array.isArray(messages)) return false;
  for (let i = messages.length - 1; i >= 0; i -= 1) {
    const role = String(messages[i]?.role || "").toLowerCase();
    if (role === "assistant") {
      return messages[i]?.id === messageId;
    }
  }
  return false;
}

function unwrapPolishedReply(text) {
  const raw = String(text || "").trim();
  if (!raw.startsWith("{") || !raw.endsWith("}")) return raw;
  try {
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object") {
      for (const key of ["reply", "content", "message", "text"]) {
        const value = parsed[key];
        if (typeof value === "string" && value.trim()) return value.trim();
      }
    }
  } catch {
    // not JSON
  }
  return raw;
}

function LeadOutProvider({ children }) {
  const [leadOut, setLeadOut] = useState(null);
  const [journeyDone, setJourneyDone] = useState(false);
  const lastSnapRef = useRef(null);
  const cachedLeadRef = useRef(null);
  const { agent } = useAgent({ agentId: AGENT_ID });

  const commitLeadOut = useCallback((snap, runEnded) => {
    const merged = { ...(agent?.state || {}), ...(snap || {}) };
    const fromSnap = parseLeadOutSnapshot(merged) || parseLeadOutSnapshot({ lead_out: cachedLeadRef.current });
    setLeadOut(fromSnap);
    setJourneyDone(Boolean(fromSnap)
      || journeySettledStatus(merged)
      || looksLikeReceiptOptions(snapshotInteractionOptions(snapshotInteraction(merged)))
      || (runEnded && !waitingChooser(merged)));
  }, [agent]);

  useEffect(() => {
    if (!agent) return undefined;
    const { unsubscribe } = agent.subscribe({
      onRunInitialized: () => {
        lastSnapRef.current = null;
        cachedLeadRef.current = null;
        setLeadOut(null);
        setJourneyDone(false);
      },
      onRunFinalized: () => {
        commitLeadOut(lastSnapRef.current || agent?.state, true);
      },
      onRunFailed: () => {
        commitLeadOut(lastSnapRef.current || agent?.state, true);
      }
    });
    return unsubscribe;
  }, [agent, commitLeadOut]);

  useEffect(() => {
    const onSnapshot = (event) => {
      const snap = event.detail || {};
      lastSnapRef.current = snap;
      const parsed = parseLeadOutSnapshot(snap);
      if (parsed) cachedLeadRef.current = snap.lead_out || snap.leadOut || snap.metadata?.leadOut;
      if (parsed || journeySettledStatus(snap)
          || looksLikeReceiptOptions(snapshotInteractionOptions(snapshotInteraction(snap)))) {
        commitLeadOut(snap, false);
      }
    };
    window.addEventListener("mba-agui-snapshot", onSnapshot);
    return () => window.removeEventListener("mba-agui-snapshot", onSnapshot);
  }, [commitLeadOut]);
  const value = useMemo(
    () => ({ leadOut, journeyDone, clearLeadOut: () => setLeadOut(null) }),
    [leadOut, journeyDone]
  );
  return (
    <LeadOutContext.Provider value={value}>
      {children}
    </LeadOutContext.Provider>
  );
}

function LeadOutPanel() {
  const { leadOut, clearLeadOut } = React.useContext(LeadOutContext);
  if (!leadOut) return null;
  const showButtons = leadOut.type !== "ask" && leadOut.items.length > 0;
  if (!leadOut.hint && !showButtons) return null;
  const suggestions = showButtons
    ? leadOut.items.map((item) => ({
        title: item.name || item.capabilityId,
        message: item.name || item.capabilityId,
        className: "mba-hitl-pill mba-lead-out__pill"
      }))
    : [];
  return (
    <div className="mba-lead-out" data-testid="mba-lead-out">
      {leadOut.hint ? (
        <div className="mba-lead-out__hint">{leadOut.hint}</div>
      ) : null}
      {showButtons ? (
        <CopilotChatSuggestionView
          className="mba-hitl-suggestions mba-lead-out__suggestions"
          suggestions={suggestions}
          onSelectSuggestion={async (suggestion) => {
            const item = leadOut.items.find(
              (row) => row.name === suggestion.title || row.name === suggestion.message
            );
            if (!item) return;
            clearLeadOut();
            if (typeof window.MbaCopilot?.send === "function") {
              await window.MbaCopilot.send(item.name || "好的", {
                targetCapabilityId: item.capabilityId
              });
            }
          }}
        />
      ) : null}
    </div>
  );
}

function MbaAssistantMessage(props) {
  const { agent } = useAgent({ agentId: AGENT_ID });
  const { leadOut, journeyDone } = React.useContext(LeadOutContext);
  const messages = liveMessages(agent);
  const isLatestAssistant = isLatestAssistantMessage(messages, props.message?.id);
  const running = Boolean(props.isRunning || agent?.isRunning);
  const showEndChrome = isLatestAssistant && !running && journeyDone
    && !openHitlChooser(messages)
    && !waitingChooser(agent?.state);
  const hitlOpen = openHitlChooser(messages);
  const displayMessage = React.useMemo(() => {
    const msg = props.message;
    if (!msg || typeof msg.content !== "string") return msg;
    const unwrapped = unwrapPolishedReply(msg.content);
    const copy = customerFacingCopy(unwrapped, {
      streaming: running && isLatestAssistant,
      hitlOpen
    });
    if (copy === msg.content) return msg;
    return { ...msg, content: copy };
  }, [props.message, running, isLatestAssistant, hitlOpen]);
  const copyBody = typeof displayMessage?.content === "string" ? displayMessage.content : "";
  return (
    <div className="mba-assistant-with-lead-out">
      <CopilotChatAssistantMessage
        {...props}
        message={displayMessage}
        toolCallsView={MbaToolCallsView}
      >
        {({ markdownRenderer, toolCallsView }) => (
          <>
            {isTraceHost(messages, props.message?.id)
              ? <MbaThinkTrace messageId={props.message?.id} />
              : null}
            {toolCallsView}
            <div className="mba-assistant-copy">
              <MbaToolAnswerCopy message={displayMessage} messages={messages} />
              {copyBody
                ? <MarkdownBlock text={copyBody} />
                : (hitlOpen
                  || isWorkNotes(unwrapPolishedReply(props.message?.content))
                  || isFrameworkDump(unwrapPolishedReply(props.message?.content))
                  ? null
                  : markdownRenderer)}
            </div>
            {null}
          </>
        )}
      </CopilotChatAssistantMessage>
      {showEndChrome ? (
        <div className="mba-end-chrome">
          {leadOut ? <LeadOutPanel /> : null}
        </div>
      ) : null}
    </div>
  );
}

/** Keep SKILL / MCP process cards ahead of the answer assistant text in the transcript. */
function MessageOrderBridge({ agentId }) {
  const { agent } = useAgent({ agentId });
  const applyingRef = useRef(false);
  useEffect(() => {
    if (!agent) return undefined;
    const sync = ({ messages }) => {
      if (applyingRef.current) return;
      const next = orderProcessBeforeAnswer(messages || []);
      if (next === messages) return;
      applyingRef.current = true;
      try {
        agent.setMessages(next);
      } finally {
        queueMicrotask(() => {
          applyingRef.current = false;
        });
      }
    };
    const { unsubscribe } = agent.subscribe({
      onMessagesChanged: sync,
      onRunFinalized: () => sync({ messages: agent.messages })
    });
    sync({ messages: agent.messages });
    return unsubscribe;
  }, [agent]);
  return null;
}

function threadHasDialogue(messages) {
  return (Array.isArray(messages) ? messages : []).some((message) => {
    const role = String(message?.role || "").toLowerCase();
    return role === "user" || role === "assistant";
  });
}

function SuggestionsBridge() {
  const { agent } = useAgent({ agentId: AGENT_ID });
  const { clearSuggestions } = useSuggestions({ agentId: AGENT_ID });
  const [hitlPending, setHitlPending] = useState(
    () => !!(typeof window !== "undefined" && window.__mbaPendingHitl?.interaction)
  );
  const [dialogueStarted, setDialogueStarted] = useState(
    () => threadHasDialogue(agent?.messages)
  );
  useEffect(() => {
    const sync = () => setHitlPending(!!(window.__mbaPendingHitl?.interaction));
    window.addEventListener("mba-hitl-pending", sync);
    window.addEventListener("mba-hitl-resolved", sync);
    return () => {
      window.removeEventListener("mba-hitl-pending", sync);
      window.removeEventListener("mba-hitl-resolved", sync);
    };
  }, []);
  useEffect(() => {
    if (!agent) return undefined;
    const sync = () => setDialogueStarted(threadHasDialogue(agent.messages));
    sync();
    const { unsubscribe } = agent.subscribe({
      onMessagesChanged: sync,
      onRunFinalized: sync
    });
    return unsubscribe;
  }, [agent]);
  const hideWelcome = hitlPending || dialogueStarted;
  useEffect(() => {
    if (hideWelcome) clearSuggestions();
  }, [hideWelcome, clearSuggestions]);
  useConfigureSuggestions({
    suggestions: hideWelcome ? [] : welcomeSuggestions(),
    available: hideWelcome ? "disabled" : "before-first-message",
    consumerAgentId: AGENT_ID
  });
  return null;
}

function MbaCopilotApp({ threadId, queryUrl, initialMessages }) {
  const seed = Array.isArray(initialMessages) ? initialMessages : [];
  const seedKey = seed.map((message) => message?.id || "").join("|");
  const agent = useMemo(
    () => createJiuwenAgent({
      url: queryUrl || "/v1/query",
      threadId,
      initialMessages: seed
    }),
    [threadId, queryUrl, seedKey]
  );

  useEffect(() => {
    if (agent && threadId && agent.threadId !== threadId) {
      agent.threadId = threadId;
    }
  }, [agent, threadId]);

  useEffect(() => {
    const open = seed.find((message) => {
      if (message?.role !== "activity") return false;
      const type = String(message.activityType || "");
      if (type !== "HITL" && type !== "interaction_required") return false;
      const content = message.content && typeof message.content === "object" ? message.content : {};
      return content.resolved !== true && String(content.status || "").toLowerCase() !== "complete";
    });
    if (typeof window === "undefined") return undefined;
    if (open) {
      window.__mbaPendingHitl = { interaction: open.content };
      window.dispatchEvent(new CustomEvent("mba-hitl-pending"));
    }
    return undefined;
  }, [seedKey]);

  // CopilotKit connectAgent() treats a new thread as a fresh restore and
  // calls agent.setMessages([]). Re-apply the last live transcript, not only mount seed
  // (HITL resume often mounts with [] and would otherwise blank the chat).
  useEffect(() => {
    if (!agent) return undefined;
    let cancelled = false;
    let lastGood = (agent.messages || []).length ? agent.messages.slice() : seed.slice();
    const applyIfEmpty = () => {
      if (cancelled) return;
      if ((agent.messages || []).length > 0) {
        lastGood = agent.messages.slice();
        return;
      }
      const fallback = lastGood.length ? lastGood : seed;
      if (!fallback.length) return;
      agent.setMessages(fallback);
    };
    const { unsubscribe } = agent.subscribe({
      onMessagesChanged: ({ messages }) => {
        if ((messages || []).length > 0) {
          lastGood = messages.slice();
          return;
        }
        queueMicrotask(applyIfEmpty);
      },
      onRunFinalized: applyIfEmpty,
      onRunFailed: applyIfEmpty
    });
    const timers = [0, 50, 200, 800].map((ms) => window.setTimeout(applyIfEmpty, ms));
    return () => {
      cancelled = true;
      unsubscribe();
      timers.forEach((id) => window.clearTimeout(id));
    };
  }, [agent, seedKey]);

  useEffect(() => {
    window.__mbaCopilotAgent = agent;
    return () => {
      if (window.__mbaCopilotAgent === agent) {
        window.__mbaCopilotAgent = null;
      }
    };
  }, [agent]);

  return (
    <CopilotKit
      agent={AGENT_ID}
      agents__unsafe_dev_only={{ [AGENT_ID]: agent }}
      showDevConsole={false}
      enableInspector={false}
      renderActivityMessages={ACTIVITY_RENDERERS}
    >
      <LeadOutProvider>
        <EvidenceBridge agentId={AGENT_ID} />
        <MessageOrderBridge agentId={AGENT_ID} />
        <SuggestionsBridge />
        <ToolUiBridge />
        <MbaRunIndicator />
        <CopilotChat
          agentId={AGENT_ID}
          threadId={threadId}
          className="mba-copilot-chat"
          labels={CHAT_LABELS}
          messageView={{
            reasoningMessage: MbaReasoningMessage,
            assistantMessage: MbaAssistantMessage
          }}
        />
      </LeadOutProvider>
    </CopilotKit>
  );
}

let root = null;
let mountEl = null;
let currentThreadId = "";
let currentQueryUrl = "/v1/query";
let currentInitialMessages = [];

function cloneJson(value) {
  try {
    return JSON.parse(JSON.stringify(value));
  } catch {
    return undefined;
  }
}

function sanitizeAgentMessages(messages) {
  if (!Array.isArray(messages)) return [];
  return messages.slice(-80).map((message, index) => {
    if (!message || typeof message !== "object") return null;
    const id = String(message.id || "").trim() || `restored-${index}-${Date.now()}`;
    const next = {
      id,
      role: String(message.role || "assistant")
    };
    if (typeof message.content === "string" || Array.isArray(message.content)) {
      next.content = message.content;
    } else if (message.content && typeof message.content === "object") {
      const cloned = cloneJson(message.content);
      if (cloned !== undefined) next.content = cloned;
    }
    const toolCallId = message.toolCallId || message.tool_call_id;
    if (toolCallId) next.toolCallId = String(toolCallId);
    if (Array.isArray(message.toolCalls)) next.toolCalls = cloneJson(message.toolCalls) || message.toolCalls;
    if (message.name) next.name = String(message.name);
    if (message.activityType) next.activityType = String(message.activityType);
    return next;
  }).filter(Boolean);
}

function getMessages() {
  const agent = window.__mbaCopilotAgent;
  const live = agent?.messages;
  return sanitizeAgentMessages(
    Array.isArray(live) && live.length ? live : currentInitialMessages
  );
}

function emitTranscript() {
  if (typeof window === "undefined") return;
  window.dispatchEvent(new CustomEvent("mba-agui-transcript", {
    detail: { threadId: currentThreadId, messages: getMessages() }
  }));
}

function renderApp() {
  if (!mountEl || !root) return;
  root.render(
    <MbaCopilotGuard>
      <MbaCopilotApp
        threadId={currentThreadId}
        queryUrl={currentQueryUrl}
        initialMessages={currentInitialMessages}
      />
    </MbaCopilotGuard>
  );
}

function mount(element, options = {}) {
  if (!element) throw new Error("MbaCopilot.mount requires a DOM element");
  if (root && mountEl && mountEl !== element) {
    unmount();
  }
  mountEl = element;
  currentThreadId = options.threadId || currentThreadId || "";
  currentQueryUrl = options.queryUrl || currentQueryUrl || "/v1/query";
  currentInitialMessages = sanitizeAgentMessages(options.messages);
  if (!root) {
    root = createRoot(element);
  }
  renderApp();
  return window.MbaCopilot;
}

function unmount() {
  if (window.__mbaSendInFlight) return;
  if (root) {
    root.unmount();
    root = null;
  }
  mountEl = null;
  window.__mbaCopilotAgent = null;
}

function setThreadId(threadId, options = {}) {
  currentThreadId = threadId || "";
  currentInitialMessages = sanitizeAgentMessages(options.messages);
  if (root && mountEl) {
    renderApp();
  }
}

function newMessageId(prefix = "msg") {
  if (globalThis.crypto && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `${prefix}-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

async function send(text, options = {}) {
  const content = String(text || "").trim();
  if (!content) return;
  if (window.__mbaSendInFlight) return;
  window.__mbaSendInFlight = true;
  const agent = window.__mbaCopilotAgent;
  if (!agent) {
    window.__mbaSendInFlight = false;
    const input = mountEl?.querySelector("textarea, [contenteditable='true']");
    if (input) {
      if (input.tagName === "TEXTAREA") {
        input.value = content;
        input.dispatchEvent(new Event("input", { bubbles: true }));
        input.focus();
      } else {
        input.textContent = content;
        input.dispatchEvent(new Event("input", { bubbles: true }));
        input.focus();
      }
    }
    return;
  }

  const toolResults = Array.isArray(options.toolResults) ? options.toolResults : [];
  toolResults.forEach((result) => {
    if (!result || !result.toolCallId) return;
    agent.addMessage({
      id: newMessageId("tool"),
      role: "tool",
      toolCallId: result.toolCallId,
      content: typeof result.content === "string"
        ? result.content
        : JSON.stringify(result.content ?? "")
    });
  });
  agent.addMessage({
    id: newMessageId("user"),
    role: "user",
    content
  });
  currentInitialMessages = sanitizeAgentMessages(agent.messages);
  emitStatus({ busy: true, label: "AG-UI · 运行中" });
  try {
    if (agent.isRunning && typeof agent.abortRun === "function") {
      try {
        agent.abortRun();
      } catch {
        // previous NEED_USER run may still look live; a new send must not stack
      }
    }
    const forwarded = {
      message: content,
      conversationId: agent.threadId || currentThreadId
    };
    if (options.resume && typeof options.resume === "object") {
      forwarded.resume = options.resume;
    }
    if (options.targetCapabilityId) {
      forwarded.targetCapabilityId = String(options.targetCapabilityId).trim();
    }
    if (options.hitlPassthrough || options.hitl_passthrough) {
      forwarded.hitl_passthrough = true;
    }
    if (options.arguments && typeof options.arguments === "object") {
      forwarded.arguments = options.arguments;
    }
    await agent.runAgent({
      runId: `run-${Date.now()}`,
      forwardedProps: forwarded
    });
  } catch (error) {
    const raw = String(error?.message || error || "");
    window.dispatchEvent(new CustomEvent("mba-toast", {
      detail: {
        message: /failed to invoke|invocation failed|already running/i.test(raw)
          ? "刚才没接上，请再选一次。"
          : "发送失败，请重试。"
      }
    }));
  } finally {
    window.__mbaSendInFlight = false;
    emitStatus({ busy: false, label: "就绪" });
    emitTranscript();
  }
}

const api = {
  mount,
  unmount,
  setThreadId,
  getMessages,
  send,
  createJiuwenAgent,
  JiuwenHttpAgent,
  EventType,
  HttpAgent
};

if (typeof window !== "undefined") {
  window.MbaCopilot = api;
  window.JiuwenAgUi = {
    createJiuwenAgent,
    JiuwenHttpAgent,
    EventType,
    HttpAgent
  };
}

export {
  mount,
  unmount,
  setThreadId,
  getMessages,
  send,
  createJiuwenAgent,
  JiuwenHttpAgent,
  EventType,
  HttpAgent
};
