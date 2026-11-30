/** Customer-facing wait copy. Internal stage ids stay out of the indicator. */

const STAGE_COPY = {
  load_session: "正在恢复会话",
  resume_gate: "正在接上一次办理",
  intent_switch: "正在切换办理目标",
  intent_recognition: "正在理解您的目标",
  task_cardinality: "正在判断办理范围",
  goal_decompose: "正在拆解您的目标",
  capability_match: "正在匹配办理能力",
  planning: "正在安排步骤",
  planning_gate: "正在安排步骤",
  reflection: "正在核对结果",
  reflection_gate: "正在核对结果",
  slot_fill: "还需要补充信息",
  required_inputs: "还需要补充信息",
  schema_validation: "正在核对办理信息",
  confirmation_gate: "等待您确认",
  execution: "正在办理",
  reply: "正在整理回复",
  polish: "正在整理回复",
  response_generation: "正在整理回复"
};

const ACTIVITY_COPY = {
  PROCESS: "正在准备办理",
  PLAN: "正在安排步骤",
  SLOT_FILL: "还需要补充信息",
  HITL: "等待您确认",
  interaction_required: "等待您确认",
  REFLECTION: "正在核对结果",
  POLISH: "正在整理回复",
  SKILL: "正在办理"
};

export function customerStageLabel(stepName) {
  const key = String(stepName || "").trim();
  if (!key) return "正在办理";
  if (STAGE_COPY[key]) return STAGE_COPY[key];
  const leaf = key.includes(".") ? key.slice(key.lastIndexOf(".") + 1) : key;
  return STAGE_COPY[leaf] || "正在办理";
}

export function customerActivityLabel(activityType) {
  const key = String(activityType || "").trim();
  return ACTIVITY_COPY[key] || "正在办理";
}

export function progressingStepLabel(items) {
  const list = Array.isArray(items) ? items : [];
  const active = list.find((item) => {
    const status = String(item?.status || "").toUpperCase();
    return status === "IN_PROGRESS" || status === "ACTIVE";
  });
  const query = String(active?.query || "").trim();
  if (!query) return "";
  // The whole user sentence is not a step title; the todo line names who is working.
  if (query.length > 20) return "正在办理";
  return query.startsWith("正在") ? query : `正在${query}`;
}

const PROCESS_PHASE_COPY = {
  task_cardinality: { running: "正在判断办理范围", done: "已判断办理范围" },
  goal_decompose: { running: "正在拆解您的目标", done: "已拆解您的目标" },
  capability_match: { running: "正在匹配办理能力", done: "已匹配办理能力" },
  planning: { running: "正在安排步骤", done: "已安排步骤" }
};

function isMachineLabel(value) {
  const text = String(value || "").trim();
  if (!text) return true;
  if (/[\u4e00-\u9fff]/.test(text)) return false;
  return /^[A-Za-z][\w./-]*$/.test(text) && /[._/-]/.test(text);
}

export function processPhaseLabel(id, status, label) {
  const custom = String(label || "").trim();
  const done = String(status || "").toLowerCase() === "done";
  if (custom && !isMachineLabel(custom)) {
    const body = custom.replace(/^正在/, "").replace(/^已/, "");
    return done ? `已${body}` : (custom.startsWith("正在") ? custom : `正在${body}`);
  }
  const key = String(id || "").trim();
  const leaf = key.includes(".") ? key.slice(key.lastIndexOf(".") + 1) : key;
  const row = PROCESS_PHASE_COPY[key] || PROCESS_PHASE_COPY[leaf];
  if (!row) return done ? "已完成" : "正在办理";
  return done ? row.done : row.running;
}

export function processCurrentLabel(content) {
  const phases = Array.isArray(content?.phases) ? content.phases : [];
  const currentId = String(content?.current || "").trim();
  const current = phases.find((phase) => String(phase?.id || "") === currentId)
    || phases.find((phase) => String(phase?.status || "").toLowerCase() === "running");
  if (!current) return "";
  return processPhaseLabel(current.id, current.status, current.label);
}

function isGenericPhaseCopy(text) {
  return text === "已完成" || text === "正在办理";
}

/** Keep named planning steps; drop empty 「已完成 / 正在办理」 rows. */
export function isProcessVisible(content) {
  const phases = Array.isArray(content?.phases) ? content.phases : [];
  return phases.some((phase) => !isGenericPhaseCopy(
    processPhaseLabel(phase?.id, phase?.status, phase?.label)
  ));
}

/** Hide polish chrome after the replacement is already in the chat bubble. */
export function isPolishVisible(content) {
  const status = String(content?.status || "").toLowerCase();
  return status !== "applied";
}

/** Live wait copy for a SKILL activity; resolveTool turns capability ids into customer names. */
export function skillWaitLabel(content, resolveTool) {
  const current = String(content?.currentTool || "").trim();
  if (!current) {
    const status = String(content?.status || "").toLowerCase();
    if (status === "executing" || status === "loaded" || status === "advertised") {
      return "正在办理";
    }
    return "";
  }
  const named = typeof resolveTool === "function" ? String(resolveTool(current) || current) : current;
  const shown = isMachineLabel(named) ? "办理" : named;
  return shown.startsWith("正在") ? shown : `正在${shown}`;
}
