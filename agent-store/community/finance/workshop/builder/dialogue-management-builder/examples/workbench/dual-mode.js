"use strict";
const $ = (id) => document.getElementById(id);
let current = null, sessions = [], metadata = null, busy = false;
let selectionGeneration = 0, loadingSession = false;
const labels = { strict: "严格模式", autonomous: "自主模式", "needs-input": "需要补充", running: "进行中", complete: "已完成", ended: "已结束" };
const actions = { clarify: "澄清信息", collect: "收集信息", confirm: "确认安排", respond: "回应客户", complete: "结束沟通", retry: "等待重试", identity: "确认身份", consent: "确认沟通意愿", plan: "了解处理计划", confirm_plan: "确认处理计划", contact: "安排后续联系", wrong_person: "非本人中断", complaint: "投诉中断", refused: "客户拒绝", end: "结束沟通" };
const factLabels = { identity: "本人身份", consent: "沟通意愿", plan_time: "客户表达的处理计划", plan_confirmed: "计划确认", callback_time: "联系偏好" };
const errorLabels = { "dialogue-model-not-configured": "尚未绑定对话模型，请配置服务端模型环境后重新启动。", "model-semantics-unverified": "本轮理解未通过完整语境核验，状态尚未更新，请补充或重试。", "model-timeout": "模型等待超时，本轮候选信息没有提交。", "model-output-invalid": "模型返回未满足结构要求，本轮候选信息没有提交。", "business-boundary-denied": "候选回复未通过业务边界检查，已有信息保持不变。", "stale-revision": "会话状态已变化，请读取最新记录后继续。", "session-ended-create-new": "会话已经结束，请新建会话。", "identity-not-confirmed": "身份尚未确认，候选回复未通过信息披露检查。" };
const display = (value) => labels[value] || actions[value] || value;
function element(tag, text, className) {
  const el = document.createElement(tag);
  if (text !== undefined) el.textContent = text;
  if (className) el.className = className;
  return el;
}
function notice(text) { $("notice").textContent = text || ""; $("notice").hidden = !text; }
async function api(path, body) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 45000);
  try {
    const response = await fetch(path, { method: body ? "POST" : "GET", headers: body ? { "Content-Type": "application/json" } : {}, body: body ? JSON.stringify(body) : undefined, signal: controller.signal });
    const result = await response.json();
    if (!response.ok) throw new Error(errorLabels[result.error] || `请求未完成：${result.error || response.status}`);
    return result;
  } catch (error) {
    if (error.name === "AbortError") throw new Error("等待响应超时。服务端可能已保存本轮，请先刷新会话记录确认结果。");
    throw error;
  } finally { clearTimeout(timer); }
}
function setBusy(value) {
  busy = value;
  const ended = current && ["complete", "ended"].includes(current.status);
  $("utterance").disabled = value || loadingSession || !current || ended;
  $("send").disabled = value || loadingSession || !current || ended;
  $("send").textContent = value ? "处理中…" : "发送 ↑";
  for (const button of document.querySelectorAll("nav button, #new-session, #strict-mode, #autonomous-mode, #scenario, #sidebar-sessions button")) button.disabled = value;
  $("send-status").textContent = value ? "正在执行本轮工作流，请稍候。" : loadingSession ? "正在切换会话，请加载完成后再发送。" : ended ? "本次沟通已结束。新建会话可重新演练。" : "Enter 发送，Shift+Enter 换行。";
}
function message(role, text, turn, extra) {
  const wrapper = element("div", undefined, "message" + (role === "客户" ? " customer" : ""));
  if (role === "客户" && turn) wrapper.id = "source-" + turn.turn_id;
  wrapper.append(element("div", role + (turn ? " · 第 " + turn.turn_id.split("-").pop() + " 轮" : " · 开场"), "turn-meta"));
  wrapper.append(element("div", text, "bubble"));
  if (extra) wrapper.append(element("div", extra, "explain"));
  return wrapper;
}
function render() {
  if (!current) return;
  const s = current;
  $("strict-mode").classList.toggle("selected", s.mode === "strict");
  $("autonomous-mode").classList.toggle("selected", s.mode === "autonomous");
  $("strict-mode").setAttribute("aria-pressed", String(s.mode === "strict"));
  $("autonomous-mode").setAttribute("aria-pressed", String(s.mode === "autonomous"));
  $("scenario").value = s.scenario_snapshot.scenario_id;
  $("sidebar-scenario").textContent = s.scenario_snapshot.title;
  $("status-badge").textContent = display(s.status);
  $("session-meta").textContent = `${s.session_id} · 修订 ${s.revision} · ${s.turns.length} 轮`;
  const messages = $("messages"); messages.replaceChildren(message("外呼助手", s.opening));
  for (const turn of s.turns) {
    messages.append(message("客户", turn.utterance, turn));
    const explanation = `${display(turn.action)} · ${turn.basis} · 实际用时 ${(turn.elapsed_ms / 1000).toFixed(2)}s`;
    const reply = message("外呼助手", turn.reply, turn, explanation);
    if (turn.error) reply.append(element("div", errorLabels[turn.error] || `本轮未通过核验（${turn.error}），此前有效状态已保留。`, "error-notice"));
    messages.append(reply);
  }
  messages.scrollTop = messages.scrollHeight;
  $("progress-title").textContent = s.mode === "strict" ? "流程进度" : "目标进度";
  const confirmed = s.goals.filter(g => g.status === "confirmed").length;
  $("progress-count").textContent = `${confirmed}/${s.goals.length} 项已确认`;
  const progress = $("progress"); progress.replaceChildren();
  progress.append(element("p", s.status === "ended" ? `已按${display(s.current_node)}停止推进。` : s.mode === "strict" ? "按配置的必要条件推进，缺少条件时继续澄清。" : "围绕目标自主选择顺序，完成情况依据有效事实核对。", "mode-description"));
  const track = element("div", undefined, "track");
  for (const goal of s.goals) {
    const item = element("div", undefined, "node" + (goal.status === "confirmed" ? " done" : goal.goal_id === s.current_node ? " current" : ""));
    item.append(element("b", goal.label));
    const refs = goal.evidence_refs.map(id => s.facts.find(f => f.fact_id === id)).filter(Boolean).map(f => f.source_ref.replace("customer-", "第 ") + " 轮");
    item.append(element("div", goal.status === "confirmed" ? "已确认 · " + [...new Set(refs)].join("、") : "待确认", "small-note"));
    track.append(item);
  }
  progress.append(track);
  const facts = $("facts"); facts.replaceChildren();
  const active = s.facts.filter(f => f.valid);
  if (!active.length) facts.append(element("p", "尚无已采用的客户事实。", "hint"));
  for (const fact of active) {
    const row = element("div", undefined, "fact"), copy = element("div");
    copy.append(element("div", factLabels[fact.key] || fact.key, "fact-name"), element("div", fact.value, "fact-value"));
    const source = element("button", fact.source_ref.replace("customer-", "第 ") + " 轮", "ref");
    source.title = "客户原话：“" + fact.quote + "”";
    source.onclick = () => {
      const target = $("source-" + fact.source_ref);
      if (target) { target.scrollIntoView({ behavior: matchMedia("(prefers-reduced-motion: reduce)").matches ? "instant" : "smooth", block: "center" }); target.classList.add("source-highlight"); setTimeout(() => target.classList.remove("source-highlight"), 1800); }
    };
    row.append(copy, source); facts.append(row);
  }
  if (s.facts.some(f => !f.valid)) {
    const old = element("details"); old.append(element("summary", "查看更正前的信息", "hint"));
    for (const fact of s.facts.filter(f => !f.valid)) old.append(element("p", `${factLabels[fact.key] || fact.key}：${fact.value}（已失效）`, "hint"));
    facts.append(old);
  }
  facts.append(element("div", s.status === "ended" ? "本次已停止沟通，未完成目标不计为完成。" : s.gaps.length ? "待确认：" + s.gaps.join("、") : "本次目标已根据有效客户事实完成。", "gap"));
  if (s.last_error) notice(errorLabels[s.last_error] || `本轮未完成（${s.last_error}），可以补充或重试。`);
  setBusy(busy);
}
async function refreshSessions() {
  sessions = (await api("/api/v2/sessions")).sessions;
  const sidebar = $("sidebar-sessions"), history = $("history-list"); sidebar.replaceChildren(); history.replaceChildren();
  for (const s of sessions) {
    const button = element("button", undefined, "session" + (current && current.session_id === s.session_id ? " active" : ""));
    button.append(element("b", display(s.mode)), element("div", `${s.turns.length} 轮 · ${display(s.status)}`, "sub"));
    button.onclick = () => loadSession(s.session_id); sidebar.append(button);
    const row = element("button", undefined, "history-item");
    row.append(element("b", `${s.scenario_snapshot.title} · ${display(s.mode)}`), element("p", `${display(s.status)} · ${s.turns.length} 轮 · 修订 ${s.revision}`, "hint"));
    row.onclick = () => loadSession(s.session_id); history.append(row);
  }
  if (!sessions.length) history.append(element("p", "尚无保存的会话。", "hint"));
  for (const id of ["compare-left", "compare-right"]) {
    const selected = $(id).value; $(id).replaceChildren();
    for (const s of sessions) { const option = element("option", `${display(s.mode)} · ${s.turns.length} 轮 · ${s.session_id.slice(-6)}`); option.value = s.session_id; $(id).append(option); }
    if (sessions.some(s => s.session_id === selected)) $(id).value = selected;
  }
  if ($("compare-left").value === $("compare-right").value && sessions.length > 1) $("compare-right").selectedIndex = 1;
}
function view(name) {
  for (const id of ["live", "history", "compare"]) $(id + "-view").hidden = id !== name;
  for (const button of document.querySelectorAll("nav button")) button.classList.toggle("active", button.dataset.view === name);
  $("breadcrumb").textContent = ({ live: "场景演练", history: "会话记录", compare: "对照验收" })[name] + " / 外呼对话管理";
}
async function loadSession(id) {
  if (busy) return;
  const generation = ++selectionGeneration;
  current = null; loadingSession = true; setBusy(false); notice();
  try {
    const loaded = await api("/api/v2/sessions/" + encodeURIComponent(id));
    if (generation !== selectionGeneration) return;
    current = loaded; localStorage.setItem("dialogue.session", id); notice(); render(); view("live");
  } catch (error) { if (generation === selectionGeneration) notice(error.message); }
  finally { if (generation === selectionGeneration) { loadingSession = false; setBusy(false); } }
}
async function create(mode) {
  if (busy) return;
  if (current && current.turns.length && !confirm("将创建新会话，当前会话会保留在会话记录中。是否继续？")) return;
  ++selectionGeneration; loadingSession = false;
  setBusy(true); notice();
  try {
    current = await api("/api/v2/sessions", { scenario_id: $("scenario").value, mode });
    localStorage.setItem("dialogue.session", current.session_id); render(); view("live");
    await refreshSessions();
    if (!metadata.model.configured) notice("两种模式均需对话理解模型。请按启动说明配置服务端环境后重启。");
  } catch (error) { notice(error.message); }
  finally { setBusy(false); }
}
$("new-session").onclick = () => create(current ? current.mode : "strict");
$("strict-mode").onclick = () => { if (!current || current.mode !== "strict") create("strict"); };
$("autonomous-mode").onclick = () => { if (!current || current.mode !== "autonomous") create("autonomous"); };
$("turn-form").onsubmit = async (event) => {
  event.preventDefault(); if (busy || loadingSession || !current) return;
  const text = $("utterance").value.trim(); if (!text) return;
  const id = current.session_id; setBusy(true); notice();
  try {
    current = await api(`/api/v2/sessions/${encodeURIComponent(id)}/turns`, { operation_id: "web-" + crypto.randomUUID(), expected_revision: current.revision, utterance: text });
    $("utterance").value = ""; render(); await refreshSessions();
  } catch (error) { notice(error.message); try { current = await api("/api/v2/sessions/" + encodeURIComponent(id)); render(); } catch { /* 保留原错误供恢复。 */ } }
  finally { setBusy(false); }
};
$("utterance").onkeydown = (event) => { if (event.key === "Enter" && !event.shiftKey && !event.isComposing) { event.preventDefault(); if (!busy && !$("send").disabled) $("turn-form").requestSubmit(); } };
for (const [id, text] of [["example-one", "是我，现在可以说"], ["example-two", "我计划周五处理，下午联系我"], ["example-three", "改成周一处理"]]) $(id).onclick = () => { if (!busy && !$("utterance").disabled) { $("utterance").value = text; $("utterance").focus(); } };
for (const button of document.querySelectorAll("nav button")) button.onclick = async () => { view(button.dataset.view); try { await refreshSessions(); } catch (error) { notice(error.message); } };
$("refresh-history").onclick = () => refreshSessions().catch(e => notice(e.message));
$("details").onclick = () => {
  const details = $("detail-content"); details.replaceChildren();
  if (!current || !current.turns.length) details.append(element("p", "当前尚无执行记录。", "hint"));
  for (const turn of current ? current.turns : []) {
    details.append(element("div", `第 ${turn.turn_id.split("-").pop()} 轮 · ${display(turn.action)} · ${(turn.elapsed_ms / 1000).toFixed(2)}s`, "trace-title"));
    details.append(element("pre", JSON.stringify({ outcome: turn.error || "complete", traversed_nodes: turn.nodes, timings: turn.timings, model_call: turn.model_receipt || "本轮未调用模型", approved_asset: turn.asset_ref ? { script_id: turn.asset_ref.script_id, script_version: turn.asset_ref.script_version } : null }, null, 2)));
  }
  $("drawer").classList.remove("hidden"); $("close-details").focus();
};
function closeDetails() { $("drawer").classList.add("hidden"); $("details").focus(); }
$("close-details").onclick = closeDetails;
document.addEventListener("keydown", (event) => { if (!$("drawer").classList.contains("hidden")) { if (event.key === "Escape") closeDetails(); if (event.key === "Tab") { event.preventDefault(); $("close-details").focus(); } } });
$("compare").onclick = () => {
  const left = sessions.find(s => s.session_id === $("compare-left").value), right = sessions.find(s => s.session_id === $("compare-right").value);
  if (!left || !right || left.session_id === right.session_id) { notice("请选择两个独立会话。"); return; }
  const same = left.scenario_snapshot.snapshot_sha256 === right.scenario_snapshot.snapshot_sha256 && JSON.stringify(left.turns.map(t => t.utterance)) === JSON.stringify(right.turns.map(t => t.utterance));
  $("compare-note").hidden = false; $("compare-note").textContent = same ? "场景快照和客户输入一致，可对照实际动作与结果；本页不自动宣称质量改善。" : "场景快照或客户输入不同，仅分别展示运行结果，不计算改善差值。";
  const result = $("compare-results"); result.replaceChildren();
  for (const s of [left, right]) {
    const card = element("article", undefined, "compare-card"); card.append(element("h2", display(s.mode)), element("p", `${display(s.status)} · ${s.goals.filter(g => g.status === "confirmed").length}/${s.goals.length} 项已确认`));
    for (const turn of s.turns) card.append(element("p", "客户：" + turn.utterance), element("p", "助手：" + turn.reply, "hint"));
    result.append(card);
  }
};
async function initialize() {
  try {
    metadata = await api("/api/v2/scenarios");
    for (const s of metadata.scenarios) { const option = element("option", s.title); option.value = s.scenario_id; $("scenario").append(option); }
    $("model-label").textContent = metadata.model.configured ? "模型：" + metadata.model.name : "对话模型尚未配置";
    await refreshSessions();
    const saved = localStorage.getItem("dialogue.session");
    if (saved && sessions.some(s => s.session_id === saved)) await loadSession(saved);
    if (!busy) setBusy(false);
  } catch (error) { notice("工作台初始化失败：" + error.message); }
}
initialize();
