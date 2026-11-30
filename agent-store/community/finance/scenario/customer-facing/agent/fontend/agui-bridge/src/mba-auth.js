/** Demo step-up code used by non-ai-banking / BankingTaskAdapter. */
export const DEMO_STEP_UP_CODE = "000000";

export function isSecondaryConfirm(interaction) {
  const kind = String(interaction?.clarificationKind || "").toUpperCase();
  if (kind === "MULTI_PLAN_BIND") return false;
  if (kind === "CONFIRM") return true;
  return String(interaction?.type || "").toLowerCase() === "confirm";
}

/**
 * How an ask_user / HITL payload is painted.
 * choice = real options (click resumes this task).
 * open = no options (question only; the user types a reply).
 * plan / confirm / receipt are not choice menus.
 */
export function hitlShape(interaction, options) {
  const opts = Array.isArray(options) ? options : [];
  const kind = String(interaction?.clarificationKind || "").toUpperCase();
  const title = String(interaction?.title || "");
  const prompt = String(interaction?.prompt || "");
  if (kind === "MULTI_PLAN_BIND" || title.includes("办理计划") || prompt.includes("请确认办理计划")) {
    return "plan";
  }
  if (looksLikeReceiptOptions(opts)) return "receipt";
  if (isSecondaryConfirm(interaction)) return "confirm";
  if (opts.length > 0) return "choice";
  return "open";
}

export function isConfirmChoice(option) {
  const id = String(option?.optionId || "").toLowerCase();
  const label = String(option?.label || "");
  if (id === "cancel" || id.includes("cancel") || label.includes("取消")) return false;
  return id === "confirm" || id.includes("confirm") || label.includes("确认");
}

export function verifyDemoAuthCode(code) {
  return String(code || "").replace(/\D/g, "") === DEMO_STEP_UP_CODE;
}

function factOptionKey(text) {
  const raw = String(text || "");
  const cn = raw.indexOf("：");
  const en = raw.indexOf(":");
  const cut = cn < 0 ? en : (en < 0 ? cn : Math.min(cn, en));
  return cut <= 0 ? "" : raw.slice(0, cut).trim();
}

/** Skill dumps a fact sheet as ask_user (different keys). Same-key rows stay a chooser. */
export function looksLikeReceiptOptions(options) {
  const list = Array.isArray(options) ? options : [];
  if (list.length < 2) return false;
  const keys = new Set();
  for (const opt of list) {
    const key = factOptionKey(opt?.label || opt?.optionId || "");
    if (!key) return false;
    keys.add(key);
  }
  return keys.size >= 2;
}

export function sanitizeHitlPrompt(text) {
  let next = String(text || "");
  next = next.replace(/^【本轮客户回复：[^\]]+】\s*/g, "");
  next = next.replace(/\b(?:classIMax|reachableMax|liquidMax(?:Single)?|earlyWithdrawCapacity)\s*=\s*[\d.]+/gi, "");
  next = next.replace(/\b(?:agent|skill|cap)\.[\w./-]+/g, "");
  next = next.replace(/[ \t]{2,}/g, " ").replace(/\n{3,}/g, "\n\n").trim();
  return next;
}

/** LLM often omits 提前支取 when 降额/中止 are present. Surface the missing path. */
export function ensureFundingOptions(options, prompt) {
  const list = Array.isArray(options) ? options.map((opt) => ({ ...opt })) : [];
  const blob = [prompt, ...list.map((opt) => opt.label || opt.optionId || "")].join(" ");
  const shortfall = /不够|不足|降额|classIMax|可用[\d.]+元/.test(blob);
  const hasReduce = list.some((opt) => /降额/.test(String(opt.label || opt.optionId || "")));
  const hasAbort = list.some((opt) => /中止/.test(String(opt.label || opt.optionId || "")));
  const hasEarly = list.some((opt) => /提前支取/.test(String(opt.label || opt.optionId || "")));
  if (shortfall && (hasReduce || hasAbort) && !hasEarly) {
    list.unshift({
      optionId: "提前支取定期后继续申购",
      label: "提前支取定期后继续申购"
    });
  }
  return list;
}
