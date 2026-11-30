const $ = (selector) => document.querySelector(selector);
const $$ = (selector) => [...document.querySelectorAll(selector)];
const genuinelyTerminal = new Set(["INPUT_REQUIRED", "READY_FOR_EVALUATION", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED", "WAITING_INPUT"]);
let activeSession = null;
let eventSource = null;

const statusText = {
  QUEUED: "等待执行", RUNNING: "正在构建", READY_FOR_EVALUATION: "可进入评估",
  INPUT_REQUIRED: "需要补充输入", PARTIAL: "部分完成", FAILED: "构建失败",
  COMPLETED: "构建与评测完成", CANCELLED: "已取消", WAITING_INPUT: "等待人工输入"
};
const actionText = {
  RUN_EVALUATION: "运行 Evaluation，验证适配效果", FIX_INPUT: "修正输入后重新构建",
  ARCHITECTURE_REVIEW: "进行架构评审并处理 Solution Gap", RETRY_DEVELOPER: "重试 Developer",
  NONE: "无需后续动作", call_data_factory: "生成 Evaluation 数据",
  call_developer: "适配并打包 Candidate", launch_candidate: "启动 Candidate Runtime",
  call_evaluation: "运行 Evaluation", ask_user: "等待人工输入", finish: "完成任务"
};

function values(selector) {
  return $$(selector).filter((node) => node.checked).map((node) => node.value);
}
function csv(id) {
  return $(id).value.split(",").map((value) => value.trim()).filter(Boolean);
}
function lines(id) {
  return $(id).value.split("\n").map((value) => value.trim()).filter(Boolean);
}
function payload() {
  const checks = ["COMPILE"];
  if ($("#unit-test").checked) checks.push("UNIT_TEST");
  return {
    build_goal: $("#build-goal").value.trim(),
    knowledge_service: {
      base_url: $("#knowledge-url").value.trim(), schema_ref: $("#knowledge-schema").value.trim(),
      scope_keys: csv("#scope-keys"), capabilities: csv("#knowledge-capabilities")
    },
    schedule_service: {
      base_url: $("#schedule-url").value.trim(), contract_mode: $("#contract-mode").value,
      operations: ["query_schedules", "get_schedule", "create_schedule", "update_schedule", "delete_schedule"],
      adapter_factory: $("#contract-mode").value === "ADAPTER_REQUIRED" ? $("#adapter-factory").value.trim() : null
    },
    business_rules: lines("#business-rules"), editable_areas: values('input[name="editable"]'),
    validation_checks: checks, validation_timeout_seconds: 120,
    verify_service_connectivity: $("#verify-services").checked,
    acceptance_threshold: Number($("#acceptance-threshold").value),
    evaluation_case_count: Number($("#evaluation-case-count").value),
    evaluation_scenarios: values('input[name="evaluation-scenario"]'),
    max_evaluation_rounds: Number($("#max-evaluation-rounds").value),
    correction_budget: Number($("#correction-budget").value)
  };
}
function tone(status) {
  if (["READY_FOR_EVALUATION", "COMPLETED"].includes(status)) return "good";
  if (["INPUT_REQUIRED", "PARTIAL"].includes(status)) return "warn";
  if (["FAILED", "CANCELLED"].includes(status)) return "bad";
  return "";
}
function shortId(value) { return value ? `${value.slice(0, 8)}…${value.slice(-4)}` : "—"; }
function safeDate(value) { try { return new Intl.DateTimeFormat("zh-CN", {month:"numeric", day:"numeric", hour:"2-digit", minute:"2-digit"}).format(new Date(value)); } catch { return ""; } }

async function request(url, options) {
  const response = await fetch(url, options);
  if (!response.ok) {
    let message = `请求失败 (${response.status})`;
    try {
      const body = await response.json();
      if (Array.isArray(body.detail)) message = body.detail.map((item) => `${item.loc?.at(-1) || "字段"}: ${item.msg}`).join("\n");
      else if (body.detail) message = body.detail;
    } catch {}
    throw new Error(message);
  }
  return response.json();
}

async function loadHistory() {
  try {
    const data = await request("/api/v1/builds");
    const list = $("#build-list");
    if (!data.items.length) { list.innerHTML = '<p class="empty-side">还没有构建记录</p>'; return; }
    list.innerHTML = data.items.map((item) => `<button class="history-item ${item.web_session_id === activeSession ? "selected" : ""}" data-id="${item.web_session_id}" type="button"><span class="state-dot ${tone(item.status)}"></span><span><strong>${escapeHtml(item.build_goal)}</strong><small>${statusText[item.status] || item.status} · ${safeDate(item.created_at)}</small></span></button>`).join("");
    $$(".history-item").forEach((button) => button.addEventListener("click", () => openBuild(button.dataset.id)));
  } catch {}
}

function escapeHtml(value) {
  const node = document.createElement("span"); node.textContent = String(value ?? ""); return node.innerHTML;
}
function setList(section, list, items) {
  $(section).hidden = !items.length;
  $(list).innerHTML = items.map((item) => `<div class="result-item ${item.tone || ""}"><b>${item.icon}</b><span>${escapeHtml(item.text)}</span></div>`).join("");
}
async function loadArtifacts(id) {
  const section = $("#artifact-section");
  try {
    const data = await request(`/api/v1/builds/${id}/artifacts`);
    const files = data.items.filter((item) => item.kind === "file");
    section.hidden = !files.length;
    $("#artifact-list").innerHTML = files.map((item) => {
      const encoded = item.path.split("/").map(encodeURIComponent).join("/");
      return `<div class="artifact-item"><b>⌑</b><span>${escapeHtml(`${item.root}/${item.path}`)}</span><a href="/api/v1/builds/${id}/artifacts/${encodeURIComponent(item.root)}/${encoded}">下载</a></div>`;
    }).join("");
  } catch { section.hidden = true; }
}

function render(record) {
  activeSession = record.web_session_id;
  $("#result-empty").hidden = true; $("#result-content").hidden = false;
  $("#web-session-id").textContent = shortId(record.web_session_id);
  $("#builder-session-id").textContent = record.task_id ? shortId(record.task_id) : (record.builder_session_id ? shortId(record.builder_session_id) : "等待创建");
  const status = record.status;
  $("#result-status").textContent = status;
  $("#result-status").className = `status-pill ${tone(status)}`;
  $("#result-title").textContent = statusText[status] || status;
  const stages = $$("#progress-rail li");
  stages.forEach((item) => item.className = "");
  const phaseOrder = ["CREATED", "DATA_READY", "SOLUTION_READY", "CANDIDATE_READY", "EVALUATED", "COMPLETED"];
  const phaseIndex = Math.max(0, phaseOrder.indexOf(record.phase || "CREATED"));
  stages.forEach((item, index) => {
    if (status === "QUEUED" && index === 0) item.className = "active";
    else if (index < phaseIndex || status === "COMPLETED") item.className = "done";
    else if (index === phaseIndex) item.className = "active";
  });

  const result = record.result;
  if (!result) {
    $("#next-action").textContent = record.error ? "Orchestrator 未能返回结果" : "正在等待编排结果";
    $("#result-summary").textContent = record.error?.message || "构建在后台运行；关闭此页面不会取消任务。";
    ["#validation-section", "#finding-section", "#evaluation-section", "#change-section", "#artifact-section"].forEach((id) => $(id).hidden = true);
  } else {
    $("#next-action").textContent = actionText[result.recommended_next_action] || result.recommended_next_action;
    const evaluation = result.evaluation;
    const delivery = result.data_factory;
    $("#result-summary").textContent = evaluation
      ? `Evaluation ${evaluation.conclusion}，完成 ${evaluation.progress.completed}/${evaluation.progress.total} 个 Case。`
      : (delivery ? `Data Factory 已生成 ${delivery.case_count} 个 Case；当前阶段 ${result.phase || result.status}。` : "任务正在按受控动作推进，不会将部分结果标记为成功。");
    const validations = result.validations || [];
    $("#validation-count").textContent = `${validations.filter((item) => item.passed).length}/${validations.length} PASS`;
    setList("#validation-section", "#validation-list", validations.map((item) => ({ icon: item.passed ? "✓" : "×", tone: item.passed ? "" : "bad", text: `${item.check} · ${item.summary} (${item.duration_ms}ms)` })));
    const findings = [
      ...(result.input_issues || []).map((item) => ({ icon: "!", tone: "warn", text: `${item.code}: ${item.message}` })),
      ...(result.solution_gaps || []).map((item) => ({ icon: "△", tone: "warn", text: `${item.code}: ${item.message}` })),
      ...(result.risks || []).map((text) => ({ icon: "!", tone: "bad", text })),
      ...(result.unverified_items || []).map((text) => ({ icon: "?", tone: "warn", text })),
      ...((evaluation?.findings) || []).map((item) => ({ icon: "!", tone: item.severity === "error" ? "bad" : "warn", text: `${item.category}: ${item.summary}` }))
    ];
    setList("#finding-section", "#finding-list", findings);
    setList("#change-section", "#change-list", (result.changes || []).map((text) => ({ icon: "+", text })));
    const history = result.evaluation_history || [];
    const metrics = history.length
      ? history.flatMap((round, index) => (round.metrics || []).map((item) => ({ icon: "◎", text: `第 ${index + 1} 轮 · ${item.name}: ${item.value ?? "N/A"} (${item.numerator}/${item.denominator})` })))
      : (evaluation?.metrics || []).map((item) => ({ icon: "◎", text: `${item.name}: ${item.value ?? "N/A"} (${item.numerator}/${item.denominator})` }));
    const target = record.request?.acceptance_threshold;
    const rounds = result.evaluation_round_count;
    $("#evaluation-target").textContent = target == null ? "" : `目标 ≥ ${(target * 100).toFixed(0)}% · ${rounds ?? 0} 轮`;
    setList("#evaluation-section", "#evaluation-list", metrics);
    loadArtifacts(record.web_session_id);
  }
  loadHistory();
}

function watch(id) {
  if (eventSource) eventSource.close();
  eventSource = new EventSource(`/api/v1/builds/${id}/events`);
  const receive = (event) => { const record = JSON.parse(event.data); render(record); if (genuinelyTerminal.has(record.status)) eventSource.close(); };
  eventSource.addEventListener("snapshot", receive); eventSource.addEventListener("terminal", receive);
  eventSource.onerror = () => { if (eventSource?.readyState === EventSource.CLOSED) return; };
}
async function openBuild(id) {
  try { const record = await request(`/api/v1/builds/${id}`); render(record); if (!genuinelyTerminal.has(record.status)) watch(id); }
  catch (error) { showError(error.message); }
}
function showError(message) { const box = $("#form-error"); box.textContent = message; box.hidden = false; }

$("#contract-mode").addEventListener("change", (event) => {
  const required = event.target.value === "ADAPTER_REQUIRED";
  $("#adapter-factory").disabled = !required; $("#adapter-factory").required = required;
  if (!required) $("#adapter-factory").value = "";
});
$("#build-form").addEventListener("submit", async (event) => {
  event.preventDefault(); $("#form-error").hidden = true;
  if (!values('input[name="editable"]').length) { showError("至少选择一个允许 Developer 修改的区域。"); return; }
  if (!values('input[name="evaluation-scenario"]').length) { showError("至少选择一个 Evaluation 场景。"); return; }
  const button = $("#submit-button"); button.disabled = true; button.querySelector("span").textContent = "正在提交";
  try {
    const record = await request("/api/v1/builds", { method: "POST", headers: {"Content-Type": "application/json"}, body: JSON.stringify(payload()) });
    render(record); watch(record.web_session_id);
  } catch (error) { showError(error.message); }
  finally { button.disabled = false; button.querySelector("span").textContent = "开始构建"; }
});
$("#new-build").addEventListener("click", () => { activeSession = null; $("#result-content").hidden = true; $("#result-empty").hidden = false; window.scrollTo({top: 0, behavior: "smooth"}); loadHistory(); });

async function init() {
  try { await request("/api/v1/health"); $("#health-dot").classList.add("ok"); $("#health-text").textContent = "Builder 服务就绪"; }
  catch { $("#health-text").textContent = "Builder 服务异常"; }
  await loadHistory();
}
init();
