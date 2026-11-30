/* prototypes/agent-switch/shared.js  (v3: openJiuwen 岗位智能体平台)
 *
 * 评审标注——v3 调整：
 * 1. 品牌 openJiuwen，侧边栏"新对话"+"智能体"两项
 * 2. AGENTS 加 skills/mcp/tools 静态能力字段（评审 #3）
 * 3. 角色名统一「投行分析师」（id 仍 ib_researcher，避免 localStorage churn）
 * 4. 每个工作台右栏都有对话框（投价=对话+溯源+COT，信贷/资产配置=单对话 tab）
 * 5. 溯源仅 reports 走 overlay（renderSourcesPanel + SOURCES_MOCK.ivr）；credit/allocation 右栏单对话，无溯源
 * 6. renderTaskItem 主行加 ⚙ 配置按钮（hover 可见），formOps 补 setup（评审 #3 后半）
 * 7. COT 待细化（评审 #6）：reports 保留可选 toggle，不扩展到其他工作台
 */

// ── agent 定义（DB 动态加载 + 前端 UI 属性映射 两层）──
// AGENTS 运行时由 initAppData() 从 GET /api/user/agents?role=xxx 加载，key=DB agentId。
// UI 属性（route/color/icon/form/starters/keywords）是设计数据，DB 不存，前端用 AGENT_UI 映射表补。
const AGENT_UI = {
  credit_report_v1: {
    route: "credit.html",
    color_family: "credit",
    color: "var(--credit)",
    icon: "💰",
    short_desc: "信贷业务助手，贷前评估、贷中审查、贷后管理全流程咨询支持",
    form: "workflow-only",
    starters: ["评估示例家电公司的信贷风险", "示例家电公司贷前审视", "这个企业的偿债能力如何"],
    keywords: ["信贷", "授信", "贷款", "贷前", "贷中", "贷后", "信用评级", "偿债", "资信", "额度评估", "征信", "贷前分析", "信贷风险"],
  },
  investment_report_v1: {
    route: "reports.html",
    color_family: "invest",
    color: "var(--invest)",
    icon: "📄",
    short_desc: "投价报告写作 Agent",
    form: "prepare-then-write",
    starters: ["帮我写投价报告", "分析一家 IPO 公司估值"],
    keywords: ["投价", "投价值", "招股书", "估值", "盈利预测", "募投", "风险提示", "ipo", "IPO"],
  },
  asset_allocation_v1: {
    route: "allocation.html",
    color_family: "wealth",
    color: "var(--wealth)",
    icon: "📊",
    short_desc: "个人资产配置顾问",
    form: "chat-search",
    starters: ["帮我做稳健型资产配置", "分析我的当前组合"],
    keywords: ["资产配置", "投资组合", "仓位", "大类资产", "调仓", "配置建议"],
  },
};
// DB agent → UI 属性合并视图（DB 数据优先，UI 映射补缺）
function agentWithUi(dbAgent) {
  if (!dbAgent) return null;
  const ui = AGENT_UI[dbAgent.agentId] || {};
  return Object.assign({}, ui, {
    agent_type: dbAgent.agentId,          // 兼容现有 AGENTS[agentType] 调用点
    agentId: dbAgent.agentId,
    lead_agent_name: dbAgent.displayName, // 兼容 thread.agent_name
    display_name: dbAgent.displayName,
    role: dbAgent.role,
    tags: dbAgent.tags || [],
    skills: [],
    mcps: [],
    tools: [],
    status: dbAgent.status,
    description: dbAgent.description,
  });
}
// 运行时填充：登录后 initAppData() 加载当前岗位可见 agents
let AGENTS = {};
let AGENT_LIST = [];
function setAgents(dbAgents) {
  AGENTS = {};
  for (const a of dbAgents) {
    const merged = agentWithUi(a);
    if (merged) AGENTS[a.agentId] = merged;
  }
  AGENT_LIST = Object.values(AGENTS);
}
window.setAgents = setAgents;

// ── 能力注册表（DB 动态加载，position.html 用）──
// SKILLS_REG/MCPS_REG 运行时由 initAppData() 从 /api/user/skills|mcps 加载。
// TOOLS_REG 暂无 DB 表，保留空数组（position.html 工具视图显空）。
let SKILLS_REG = [];
let MCPS_REG = [];
const TOOLS_REG = [];
// id → 中文名 / 对象 解析器
const skillName = (id) => (SKILLS_REG.find((s) => s.id === id) || {}).name || id;
const mcpName = (id) => (MCPS_REG.find((m) => m.id === id) || {}).name || id;
const toolName = (id) => (TOOLS_REG.find((t) => t.id === id) || {}).name || id;

// ── 岗位（DB 动态加载，key=DB role id）──
// ROLES 运行时由 initAppData() 从 GET /api/user/roles 加载。
// role 字段对齐：id/name/desc/icon/agentIds/isSystem（DB） + color_family（UI 映射）
const ROLE_COLOR = { credit_analyst: "credit", research_analyst: "invest", portfolio_manager: "wealth", admin: "data" };
const DEFAULT_ROLE_ICON = "👤";
const ROLE_KEY = "agent-switch-current-role"; // 兼容残留（岗位由登录决定，不再读写）
let ROLES = {};
let ROLE_LIST = [];
function setRoles(dbRoles) {
  ROLES = {};
  for (const r of dbRoles) {
    ROLES[r.id] = Object.assign({}, r, {
      display_name: r.name,            // 兼容现有 role.display_name 调用点
      role_desc: r.desc,               // 兼容现有 role.role_desc 调用点
      agents: r.agentIds || [],        // 兼容现有 role.agents 调用点（主用）
      agentsSecondary: [],             // DB 无主用/协同区分，协同置空
      color_family: ROLE_COLOR[r.id] || "data",
      icon: r.icon || DEFAULT_ROLE_ICON,
    });
  }
  ROLE_LIST = Object.values(ROLES);
}
window.setRoles = setRoles;

// ── DB 数据加载（登录后调一次，缓存到 ROLES/AGENTS/SKILLS_REG/MCPS_REG）──
async function initAppData() {
  const session = getSession();
  if (!session) return; // 未登录不加载
  // 1. 岗位列表（全量）
  const roles = await apiGet("/api/user/roles");
  if (Array.isArray(roles)) setRoles(roles);
  // 2. 当前岗位可见智能体（admin 看全部：role 不传）
  const roleParam = session.roleId && session.roleId !== "admin" ? "?role=" + encodeURIComponent(session.roleId) : "";
  const agents = await apiGet("/api/user/agents" + roleParam);
  if (Array.isArray(agents)) setAgents(agents);
  // 3. 技能/MCP（当前岗位可见；admin 看全部）
  const skills = await apiGet("/api/user/skills" + roleParam);
  if (Array.isArray(skills)) SKILLS_REG = skills.map((s) => ({ id: s.name, name: s.name, icon: "🛠", desc: s.description || "", status: s.status, agentIds: s.agentIds }));
  const mcps = await apiGet("/api/user/mcps" + roleParam);
  if (Array.isArray(mcps)) MCPS_REG = mcps.map((m) => ({ id: m.name, name: m.name, type: m.transport, status: m.enabled ? "connected" : "off", desc: m.description || "" }));
  return { roles, agents, skills, mcps };
}
window.initAppData = initAppData;

// 管理员判定（isAdmin 用来在 skill/mcp/tool 视图跳过过滤，看全部）
function isAdmin() {
  try { return getCurrentRole().id === "admin"; } catch { return false; }
}
window.isAdmin = isAdmin;
// 当前岗位：从 session.roleId 取（登录决定，不手动切）
function getCurrentRole() {
  try {
    const session = getSession();
    const id = session && session.roleId;
    if (id && ROLES[id]) return ROLES[id];
    // ROLES 未加载时返回临时对象（避免页面初始化早于 initAppData 报错）
    return ROLES[Object.keys(ROLES)[0]] || { id: id || "unknown", display_name: "加载中", role_desc: "", agents: [], agentsSecondary: [], color_family: "data", icon: DEFAULT_ROLE_ICON };
  } catch { return { id: "unknown", display_name: "加载中", role_desc: "", agents: [], agentsSecondary: [], color_family: "data", icon: DEFAULT_ROLE_ICON }; }
}
// 兼容：position.html 等页面调 setCurrentRole（DB 化后岗位由登录决定，此函数仅兼容不实际切换）
function setCurrentRole(roleId) { /* no-op: 岗位由登录决定 */ }
window.setCurrentRole = setCurrentRole;

// ── 登录会话（根路径 / index.html 无 session → 自动跳 login.html）──
const SESSION_KEY = "agent-switch-session";
function getSession() { try { return JSON.parse(localStorage.getItem(SESSION_KEY) || "null"); } catch { return null; } }
function setSession(s) { try { localStorage.setItem(SESSION_KEY, JSON.stringify(s)); } catch {} }
function clearSession() { try { localStorage.removeItem(SESSION_KEY); } catch {} }
function logout() {
  // 清 session + role（避免上次登录残留）
  try { localStorage.removeItem(SESSION_KEY); localStorage.removeItem(ROLE_KEY); } catch {}
  location.replace("login.html");
}
window.getSession = getSession;
window.setSession = setSession;
window.clearSession = clearSession;
window.logout = logout;
// 返回当前角色可用的 agent 列表（主用 + 协同）
function getAvailableAgents() {
  const role = getCurrentRole();
  return [...role.agents, ...role.agentsSecondary];
}
// 返回当前角色下用户可见的 agent 列表（主用在前，协同在后；admin 看全部）
function getCurrentAgentList() {
  if (isAdmin()) return AGENT_LIST;
  const available = getAvailableAgents();
  return available.map((t) => AGENTS[t]).filter(Boolean);
}

// 返回角色下拉每项的"主用/协同 agent 摘要"（如"投价报告+资产配置"）
// 检查 agent 是否在当前角色池
function isAgentInRole(agentType) {
  const role = getCurrentRole();
  return isAdmin() || role.agents.includes(agentType) || role.agentsSecondary.includes(agentType);
}

// 角色详情弹窗（点侧栏"角色详情"按钮触发）
function openRoleDetail() {
  const role = getCurrentRole();
  const mainAgents = role.agents.map((t) => AGENTS[t]).filter(Boolean);
  const secAgents = role.agentsSecondary.map((t) => AGENTS[t]).filter(Boolean);
  const renderAgentBlock = (a, kind) => `
    <div class="role-detail-agent">
      <span class="agent-dot" style="background:${a.color}"></span>
      <span class="role-detail-agent-name">${a.display_name}</span>
      <span class="role-detail-agent-kind">${kind}</span>
      <span class="role-detail-agent-role">${a.role}</span>
    </div>`;
  const startersHtml = mainAgents.flatMap((a) => (a.starters || []).slice(0, 1))
    .map((s) => `<li>${s}</li>`).join("");
  const overlay = document.createElement("div");
  overlay.className = "cmdk-overlay";
  overlay.id = "roleDetailOverlay";
  overlay.style.display = "flex";
  overlay.onclick = (e) => { if (e.target === overlay) overlay.remove(); };
  overlay.innerHTML = `
    <div class="cmdk" style="max-width:480px;padding:0;">
      <div style="padding:1rem 1.25rem;border-bottom:1px solid var(--border);display:flex;align-items:center;justify-content:space-between;">
        <div>
          <div style="font-weight:600;font-size:0.95rem;">${role.icon} ${role.display_name}</div>
          <div class="text-xs text-muted" style="margin-top:0.125rem;">${escapeHtml(role.role_desc)}</div>
        </div>
        <button class="btn" onclick="document.getElementById('roleDetailOverlay').remove()">关闭</button>
      </div>
      <div style="padding:1rem 1.25rem;">
        <div class="text-xs font-medium" style="margin-bottom:0.5rem;">主用智能体（${mainAgents.length}）</div>
        <div style="display:flex;flex-direction:column;gap:0.375rem;margin-bottom:0.875rem;">
          ${mainAgents.length ? mainAgents.map((a) => renderAgentBlock(a, "主用")).join("") : '<div class="text-xs text-muted">无</div>'}
        </div>
        <div class="text-xs font-medium" style="margin-bottom:0.5rem;">协同智能体（${secAgents.length}）</div>
        <div style="display:flex;flex-direction:column;gap:0.375rem;margin-bottom:0.875rem;">
          ${secAgents.length ? secAgents.map((a) => renderAgentBlock(a, "协同")).join("") : '<div class="text-xs text-muted">无</div>'}
        </div>
        <div class="text-xs font-medium" style="margin-bottom:0.5rem;">典型任务</div>
        <ul class="text-xs" style="margin:0;padding-left:1.25rem;color:var(--muted-foreground);line-height:1.7;">
          ${startersHtml || '<li class="text-muted">（全角色无典型任务）</li>'}
        </ul>
      </div>
    </div>`;
  document.body.appendChild(overlay);
}

// ── router（关键词匹配，DB agentId）──
function routeMessage(message, manualOverride = null) {
  if (manualOverride && AGENTS[manualOverride]) {
    return { agent_type: manualOverride, ...AGENTS[manualOverride], confidence: 1.0, reason: "@手动指定", should_switch: true };
  }
  if (!AGENT_LIST.length) return { agent_type: "none", confidence: 0, reason: "当前岗位无可用智能体", should_switch: false };
  const scores = {};
  for (const a of AGENT_LIST) scores[a.agent_type] = (a.keywords || []).filter((k) => message.includes(k)).length;
  const maxType = Object.keys(scores).reduce((m, k) => (scores[k] > scores[m] ? k : m), AGENT_LIST[0].agent_type);
  const max = scores[maxType];
  if (max === 0) return { agent_type: "none", confidence: 0, reason: "无关键词命中", should_switch: false };
  return { agent_type: maxType, ...AGENTS[maxType], confidence: Math.min(0.6 + max * 0.15, 0.95), reason: `关键词命中 ${max} 个`, should_switch: true };
}

// ── thread 存储（localStorage → 后端 /api/conversations，内存 cache 保原型同步语义）──
// 设计：内存 cache 作 UI 单一数据源（同步读，原型所有同步调用点不变）；API 作持久化层异步同步。
// createThread 仅本地 cache（首条消息经 /api/chat/stream 时后端 ensureConversation 自动建会话，id 对齐）。
const API_BASE = ""; // 同源：前端打包进 lead-agent static/，8080 即完整访问入口
let _threadsCache = {};
let _threadsLoaded = false;

function apiUserId() {
  const s = getSession();
  return (s && (s.id || s.username)) || "anonymous";
}
async function apiGet(path) {
  try { const r = await fetch(API_BASE + path); return r.ok ? await r.json() : null; }
  catch (e) { console.warn("apiGet", path, e); return null; }
}
async function apiPost(path, body) {
  try {
    const r = await fetch(API_BASE + path, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body || {}) });
    return r.ok ? await r.json() : null;
  } catch (e) { console.warn("apiPost", path, e); return null; }
}
async function apiPut(path, body) {
  try {
    const r = await fetch(API_BASE + path, { method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body || {}) });
    return r.ok ? await r.json() : null;
  } catch (e) { console.warn("apiPut", path, e); return null; }
}
async function apiDelete(path) {
  try { const r = await fetch(API_BASE + path, { method: "DELETE" }); return r.ok; }
  catch (e) { console.warn("apiDelete", path, e); return false; }
}

// 页面加载时拉会话列表到 cache（不含 messages，侧栏够用；messages 懒加载）
async function initThreads() {
  if (_threadsLoaded) return _threadsCache;
  const list = await apiGet("/api/conversations?userId=" + encodeURIComponent(apiUserId()));
  if (Array.isArray(list)) {
    for (const c of list) _threadsCache[c.id] = threadFromApi(c);
  }
  _threadsLoaded = true;
  return _threadsCache;
}
// API 视图 → 原型 thread 结构（字段名对齐：agent_type/agent_name/created_at/pinned/title）
function threadFromApi(c) {
  return {
    id: c.id,
    messages: c.messages || [],
    agent_name: c.agent_name || null,
    agent_type: c.agent_type || null,
    created_at: c.created_at,
    title: c.title || null,
    pinned: c.pinned || false,
  };
}
// 懒加载单个会话完整 messages（打开会话/chat 流结束后拉最新）
async function loadThreadMessages(id) {
  const c = await apiGet("/api/conversations/" + encodeURIComponent(id));
  if (c) _threadsCache[id] = threadFromApi(c);
  return _threadsCache[id] || null;
}
// chat 流结束后刷新会话到 cache（拉后端权威消息，覆盖本地乐观渲染）
async function refreshThread(id) {
  return loadThreadMessages(id);
}

const THREAD_STORE_KEY = "agent-switch-threads"; // 保留常量兼容（不再读写 localStorage）
const TRASH_KEY = "agent-switch-trash";
function genThreadId() { return "t_" + Date.now().toString(36) + Math.random().toString(36).slice(2, 6); }
// 同步返回 cache（排除软删除项，保原型 loadThreads 语义）
function loadThreads() {
  const out = {};
  for (const id in _threadsCache) { if (!_threadsCache[id]._deleted_at) out[id] = _threadsCache[id]; }
  return out;
}
function getThread(id) { return _threadsCache[id] || null; }
function upsertThread(t) {
  if (!t || !t.id) return;
  _threadsCache[t.id] = t;
  // 异步同步 title/pinned/agent_type/agent_name 到后端
  apiPut("/api/conversations/" + encodeURIComponent(t.id), {
    title: t.title, pinned: t.pinned, agentType: t.agent_type, agentName: t.agent_name,
  });
}
function createThread() {
  const t = { id: genThreadId(), messages: [], agent_name: null, agent_type: null, created_at: Date.now(), title: null, pinned: false };
  _threadsCache[t.id] = t;
  // 不立即落库：首条消息经 /api/chat/stream 时后端 ensureConversation 自动建（id 对齐）
  return t;
}
// 软删除：cache 标记 + 后端 DELETE（5s 内可撤销 → PUT {deleted:false}）
function softDeleteThread(id) {
  const t = _threadsCache[id];
  if (!t) return;
  t._deleted_at = Date.now();
  apiDelete("/api/conversations/" + encodeURIComponent(id));
}
function restoreThread(id) {
  const t = _threadsCache[id];
  if (!t) return;
  delete t._deleted_at;
  apiPut("/api/conversations/" + encodeURIComponent(id), { deleted: false });
}
function hardDeleteThread(id) {
  // 后端已是软删除；hardDelete 仅清 cache（彻底物理删 MVP 不做）
  delete _threadsCache[id];
}
function renameThread(id, title) { const t = getThread(id); if (!t) return; t.title = title; upsertThread(t); }
function togglePinThread(id) { const t = getThread(id); if (!t) return; t.pinned = !t.pinned; upsertThread(t); }
function getQueryThread() { return new URLSearchParams(location.search).get("thread"); }
function getQueryAgent() { return new URLSearchParams(location.search).get("agent"); }
function getQueryCompany() { return new URLSearchParams(location.search).get("company"); }

// 本地追加消息（仅 cache，不持久化）。
// 真实聊天消息由后端 /api/chat/stream 落库，前端流式渲染后 refreshThread 拉最新覆盖。
// 本函数用于非聊天场景的系统提示（冲突卡/角色约束等）+ 聊天中的乐观用户消息。
function appendMessage(threadId, role, content, agent) {
  const thread = getThread(threadId);
  if (!thread) return;
  thread.messages.push({ role, content, agent, ts: Date.now() });
}
window.initThreads = initThreads;
window.loadThreadMessages = loadThreadMessages;
window.refreshThread = refreshThread;

// 页面加载后异步拉会话列表，完成后刷侧栏（若当前页有 sidebar）
function _autoInitThreads() {
  initThreads().then(() => { if (typeof refreshSidebar === "function") refreshSidebar(); });
}
if (document.readyState !== "loading") _autoInitThreads();
else document.addEventListener("DOMContentLoaded", _autoInitThreads);

// 任务标题（优先 title，其次首条用户消息）
function threadTitle(t) {
  if (t.title) return t.title;
  const firstUser = (t.messages || []).find((m) => m.role === "user");
  return firstUser ? firstUser.content : "(空会话)";
}

// ── toast + 跳转（点3：加取消链接，1.5s 窗口；乐观写 agent_name，取消回滚）──
function showToast(text, minMs = 200, onCancel = null) {
  const toast = document.createElement("div");
  toast.className = "toast";
  let cancelled = false;
  toast.innerHTML = `<div class="toast-spinner"></div><span>${text}</span>`
    + (onCancel ? `<span class="toast-cancel" id="toastCancel">取消</span>` : "")
    + (onCancel ? `<div class="toast-progress run"></div>` : "");
  document.body.appendChild(toast);
  const start = performance.now();
  return new Promise((resolve) => {
    if (onCancel) {
      const cancelEl = toast.querySelector("#toastCancel");
      cancelEl.onclick = () => { cancelled = true; toast.remove(); resolve({ cancelled: true }); };
    }
    setTimeout(() => {
      const elapsed = performance.now() - start;
      if (elapsed < minMs) {
        setTimeout(() => { toast.remove(); resolve({ cancelled }); }, minMs - elapsed);
      } else {
        toast.remove();
        resolve({ cancelled });
      }
    }, minMs);
  });
}

// skeleton 骨架屏 HTML（目标页加载历史消息前闪现）
function renderSkeleton(count = 3) {
  let html = "";
  for (let i = 0; i < count; i++) {
    html += `<div class="msg assistant" style="opacity:0.7;"><div class="skeleton skeleton-line" style="width:${60 + (i % 3) * 10}%;"></div><div class="skeleton skeleton-line" style="width:40%;"></div></div>`;
  }
  return html;
}

// 对话流内跳转卡片（跳转取消提示 inline 到对话，用户注意力所在处）
function jumpCardInto(container, text, ms, onCancel) {
  const card = document.createElement("div");
  card.className = "msg assistant jump-msg";
  card.innerHTML = `<div class="jump-card">
    <div class="jump-progress"></div>
    <span class="toast-spinner" style="border-color:rgba(255,255,255,0.3);border-top-color:white;"></span>
    <span>${text}</span>
    <button class="btn jump-cancel">取消</button>
  </div>`;
  container.appendChild(card);
  container.scrollTop = container.scrollHeight;
  return new Promise((resolve) => {
    let cancelled = false;
    const cancelBtn = card.querySelector(".jump-cancel");
    cancelBtn.onclick = () => {
      cancelled = true;
      card.classList.add("jump-cancelled");
      card.querySelector(".jump-progress").style.animation = "none";
      cancelBtn.remove();
      setTimeout(() => card.remove(), 1200);
      resolve({ cancelled: true });
      if (onCancel) onCancel();
    };
    setTimeout(() => {
      if (!cancelled) { card.remove(); resolve({ cancelled: false }); }
    }, ms);
  });
}

// 通用悬浮过渡卡片（agents 直接调用 / mismatch 重定向，不依赖对话流容器，居中底部）
function transitionThenGo(text, url, opts = {}) {
  const { ms = 1200, cancelable = true, kind = "forward", onCancel = null } = opts;
  const card = document.createElement("div");
  card.className = "transition-card " + kind;
  card.innerHTML = `<div class="transition-progress"></div>
    <span class="toast-spinner" style="border-color:rgba(255,255,255,0.3);border-top-color:currentColor;"></span>
    <span>${text}</span>
    ${cancelable ? '<button class="btn transition-cancel">取消</button>' : ""}`;
  document.body.appendChild(card);
  return new Promise((resolve) => {
    let done = false;
    if (cancelable) {
      card.querySelector(".transition-cancel").onclick = () => { done = true; card.remove(); resolve({ cancelled: true }); if (onCancel) onCancel(); };
    }
    setTimeout(() => { if (!done) { done = true; card.remove(); location.href = url; } }, ms);
  });
}

// agents.html"直接调用"用前进过渡（带 jump-card，跟聊天页跳转一致）
function directCallAgent(agentType) {
  const agent = AGENTS[agentType];
  if (!agent) return;
  if (!isAgentInRole(agentType)) {
    const role = getCurrentRole();
    showToast(`当前角色「${role.display_name}」不可用「${agent.display_name}」，请切换角色或选"全角色"`, 2500);
    return;
  }
  transitionThenGo(`正在进入「${agent.display_name}」…`, `${agent.route}?agent=${agent.agent_type}`, { ms: 1200, kind: "forward" });
}

// 返回聊天页过渡（工作台"← 聊天" / 撤销条用，方向感"返回"）
function returnToChat(threadId) {
  const url = threadId ? `index.html?thread=${threadId}` : "index.html";
  transitionThenGo("返回聊天页…", url, { ms: 1000, kind: "redirect", cancelable: false });
}

async function switchToWorkbench(agentType, threadId, extra = {}) {
  const agent = AGENTS[agentType];
  const thread = getThread(threadId);
  // 乐观写 agent_name（跳转前），取消时回滚
  let prevAgentName = null, prevAgentType = null;
  if (thread && !thread.agent_name) {
    prevAgentName = thread.agent_name;
    prevAgentType = thread.agent_type;
    thread.agent_name = agent.lead_agent_name;
    thread.agent_type = agentType;
    upsertThread(thread);
  }
  // 对话流内跳转卡片（inline，注意力所在处；1.5s 可取消）
  const container = document.querySelector(".chat-messages") || document.querySelector("#msgList") || document.body;
  const { cancelled } = await jumpCardInto(container, `正在进入「${agent.display_name}」工作台…`, 1500, () => {
    if (thread) { thread.agent_name = prevAgentName; thread.agent_type = prevAgentType; upsertThread(thread); }
  });
  if (cancelled) return false;
  const params = new URLSearchParams({ thread: threadId, ...extra });
  location.href = `${agent.route}?${params}`;
  return true;
}

// ── 跳转后撤销条（评审二轮：跳转后 3 秒内可撤销，回聊天页 + 回滚 agent_name）──
function renderUndoBanner(thread, agentType) {
  const wrap = document.createElement("div");
  wrap.className = "undo-banner";
  const agent = AGENTS[agentType] || AGENT_LIST[0];
  wrap.innerHTML = `<span>已进入「${agent.display_name}」工作台</span><button class="btn" id="undoJump">撤销</button>`;
  document.body.appendChild(wrap);
  const undo = () => {
    if (thread) {
      // 撤销只清 agent_name（标记"当前无活跃 agent，可重新路由"），保留 agent_type（侧栏显正确 agent 色/标签 + taskGoto 跳对工作台），不清 thread.stage（业务进度不能丢）
      thread.agent_name = null;
      upsertThread(thread);
      returnToChat(thread.id);
    } else {
      returnToChat(null);
    }
  };
  document.getElementById("undoJump").onclick = undo;
  setTimeout(() => wrap.remove(), 5000);
}
function renderIntentBanner(thread, agentParam = null) {
  // 优先：thread 有来自聊天的用户原话
  const firstUser = (thread.messages || []).find((m) => m.role === "user");
  if (firstUser) {
    const agent = AGENTS[thread.agent_type] || AGENT_LIST[0];
    return `<div class="intent-banner">
      <span>${agent.icon}</span>
      <span>本次任务来自聊天：</span>
      <span class="intent-quote">${escapeHtml(firstUser.content)}</span>
      <a href="index.html?thread=${thread.id}" style="margin-left:auto;color:var(--primary);font-size:0.75rem;text-decoration:none;" onclick="event.preventDefault();returnToChat('${thread.id}')">查看完整对话 →</a>
    </div>`;
  }
  // 其次：?agent= 从智能体页直接调用进来（无聊天历史）
  if (agentParam && AGENTS[agentParam]) {
    const agent = AGENTS[agentParam];
    return `<div class="intent-banner">
      <span>${agent.icon}</span>
      <span>来自智能体页 · 直接调用</span>
      <strong style="color:var(--foreground);">${agent.display_name}</strong>
      <span style="margin-left:auto;font-size:0.7rem;">未关联聊天会话</span>
    </div>`;
  }
  return "";
}

// ── @mention 解析（动态从 AGENT_LIST 生成正则，加 agent 不用改这里）──
function parseMention(text) {
  // 动态拼正则：@display_name 或 @agent_type，支持显示名简写（去掉"报告/评估/顾问"后缀也能匹配）
  const names = AGENT_LIST.flatMap((a) => {
    const alts = [a.display_name, a.agent_type];
    const short = a.display_name.replace(/(报告|评估|顾问)$/, "");
    if (short !== a.display_name) alts.push(short);
    return alts;
  });
  const re = new RegExp("@(" + names.map((n) => n.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|") + ")\\s*");
  const m = text.match(re);
  if (!m) return { override: null, cleanText: text };
  // 名字 → agent_type 映射（动态）
  const map = {};
  for (const a of AGENT_LIST) {
    map[a.display_name] = a.agent_type;
    map[a.display_name.replace(/(报告|评估|顾问)$/, "")] = a.agent_type;
    map[a.agent_type] = a.agent_type;
  }
  return { override: map[m[1]], cleanText: text.replace(m[0], "").trimStart() };
}

// ── 侧边栏（评审点 1/2：openJiuwen，只两项）──
// 最近任务筛选状态（N 个 agent 可扩展：加 agent 自动进下拉）
let _recentFilter = "role";
let _recentCollapsed = false; // 历史会话折叠状态
let _sidebarRoute = "index.html";
let _sidebarThreadId = null;

function renderSidebar(currentRoute, currentThreadId = null) {
  _sidebarRoute = currentRoute;
  _sidebarThreadId = currentThreadId;
  const navItems = [
    { href: "index.html", label: "聊天", icon: "💬", route: "index.html" },
    { href: "index.html?view=agents", label: "智能体", icon: "🤖", route: "agents" },
    { href: "position.html#skill", label: "技能", icon: "⚙", route: "skill" },
    { href: "position.html#mcp", label: "MCP", icon: "🔌", route: "mcp" },
    { href: "position.html#tool", label: "工具", icon: "🔧", route: "tool" },
  ];
  const filterOptions = [
    { v: "role", label: "当前角色" },
    { v: "all", label: "全部" },
    ...getCurrentAgentList().map((a) => ({ v: a.agent_type, label: a.display_name })),
  ];
  const currentRole = getCurrentRole();
  return `
    <aside class="sidebar">
      <div class="sidebar-header">
        <div style="display:flex;align-items:center;justify-content:space-between;">
          <div style="display:flex;align-items:center;gap:0.5rem;">
            <div class="role-dot-lg" style="background:${getCurrentRoleColor(currentRole)};"></div>
            <div>
              <div style="font-weight:700;font-size:0.95rem;letter-spacing:-0.01em;">岗位智能体-金融研调报告</div>
              <div class="text-xs text-muted" style="margin-top:1px;display:flex;align-items:center;gap:0.25rem;"><span class="agent-dot" style="background:${getCurrentRoleColor(currentRole)};"></span>${escapeHtml(currentRole.display_name)}<span style="opacity:0.6;">· powered by openJiuwen</span></div>
            </div>
          </div>
          <button class="role-detail-btn" onclick="openRoleDetail()" title="查看完整 SOP" style="width:auto;padding:0.25rem;background:transparent;border:none;color:var(--muted-foreground);">⊟</button>
        </div>
      </div>
      <div class="role-switcher" title="当前登录角色（要切换请退出重新登录）" hidden>
        <div class="role-current"><span class="role-current-icon">${currentRole.icon}</span><span class="role-current-name">${escapeHtml(currentRole.display_name)}</span></div>
        <div class="role-desc">${escapeHtml(currentRole.role_desc)}</div>
        <button class="role-detail-btn" onclick="openRoleDetail()" title="查看完整 SOP">📋 角色详情</button>
      </div>
      <nav class="sidebar-nav">
        ${navItems.map((it) => {
          // currentRoute 可能是 "index.html" / "position.html#skill" / "index.html?view=agents"；
          // 匹配 it.route（如 "skill"/"agents"/"index.html"），同时支持 hash/query 形式
          const routeMatch = currentRoute === it.href || currentRoute === it.route
            || currentRoute.startsWith(it.href.replace(/\?.*$/, "")) && (it.href.includes(it.route) || it.route === "index.html")
            || currentRoute.endsWith("#" + it.route);
          return `<a class="nav-item ${routeMatch ? "active" : ""}" href="${it.href}">
            <span class="nav-icon">${it.icon}</span>
            <span>${it.label}</span>
          </a>`;
        }).join("")}
        <div class="recent-header" onclick="_recentCollapsed = !_recentCollapsed; refreshSidebar();" style="cursor:pointer;">
          <span class="recent-title">▸ 历史会话</span>
          <select class="recent-filter" onchange="setRecentFilter(this.value);event.stopPropagation();" onclick="event.stopPropagation()">
            ${filterOptions.map((o) => `<option value="${o.v}" ${_recentFilter === o.v ? "selected" : ""}>${o.label}</option>`).join("")}
          </select>
        </div>
        <div class="recent-body" ${_recentCollapsed ? "hidden" : ""}>
          ${renderRecentThreads(currentThreadId, _recentFilter)}
        </div>
      </nav>
      <div style="padding:0.75rem;border-top:1px solid var(--sidebar-border);font-size:0.8rem;color:var(--muted-foreground);display:flex;align-items:center;justify-content:space-between;cursor:pointer;" onclick="openCmdk()">
        <span>⚙ 设置和更多</span>
        <span class="kbd">⌘K</span>
      </div>
      <div style="padding:0.5rem 0.75rem;border-top:1px solid var(--sidebar-border);display:flex;flex-direction:column;gap:0.25rem;">
        <a href="position.html" style="font-size:0.7rem;color:var(--muted-foreground);text-decoration:none;padding:0.25rem 0;${isAdmin() ? "" : "display:none;"}" title="管理后台（岗位 / SOP / 智能体 / 技能 / MCP / 工具 / 权限）">🛠 管理后台</a>
        <button onclick="logout()" style="display:block;width:100%;border:none;background:transparent;padding:0.25rem 0;font-size:0.7rem;color:var(--muted-foreground);cursor:pointer;text-align:left;" title="退出登录">↩ 退出登录</button>
      </div>
    </aside>
  `;
}
function setRecentFilter(v) {
  _recentFilter = v;
  const sb = document.getElementById("sidebar");
  if (sb) sb.innerHTML = renderSidebar(_sidebarRoute, _sidebarThreadId);
}

function renderRecentThreads(currentThreadId = null, filterAgent = "role") {
  let list = Object.values(loadThreads()).sort((a, b) => b.created_at - a.created_at).slice(0, 12);
  // 默认按当前角色过滤（只显该角色涉及智能体的任务）；admin 看全部；"all" 显全部；指定 agent_type 显单个
  if (filterAgent === "role") {
    if (isAdmin()) {
      // admin 不过滤
    } else {
      const roleAgentTypes = new Set([...getCurrentRole().agents, ...getCurrentRole().agentsSecondary]);
      list = list.filter((t) => roleAgentTypes.has(t.agent_type));
    }
  } else if (filterAgent && filterAgent !== "all") {
    list = list.filter((t) => (t.agent_type || "ivr") === filterAgent);
  }
  if (!list.length) {
    return `<div class="text-xs text-muted" style="padding:0.5rem 0.75rem;">${filterAgent !== "all" ? "当前角色暂无任务" : "还没有任务，从下方输入开始"}</div>`;
  }
  // 置顶组 + 时间分组（ChatGPT pin 式：置顶永远在最上）
  const pinned = list.filter((t) => t.pinned);
  const others = list.filter((t) => !t.pinned);
  const dayMs = 86400000;
  const startOfToday = new Date();
  startOfToday.setHours(0, 0, 0, 0);
  const timeGroups = { "今天": [], "昨天": [], "更早": [] };
  for (const t of others) {
    const d = new Date(t.created_at);
    if (d >= startOfToday) timeGroups["今天"].push(t);
    else if (d >= new Date(startOfToday.getTime() - dayMs)) timeGroups["昨天"].push(t);
    else timeGroups["更早"].push(t);
  }
  const renderGroup = (label, items) => {
    if (!items.length) return "";
    let h = `<div style="padding:0.375rem 0.75rem;font-size:0.65rem;color:var(--muted-foreground);font-weight:600;text-transform:uppercase;letter-spacing:0.05em;">${label}</div>`;
    for (const t of items) h += renderTaskItem(t, currentThreadId);
    return h;
  };
  let html = "";
  if (pinned.length) html += renderGroup("📌 置顶", pinned);
  html += renderGroup("今天", timeGroups["今天"]);
  html += renderGroup("昨天", timeGroups["昨天"]);
  html += renderGroup("更早", timeGroups["更早"]);
  return html;
}

// 单个任务项（hover 出 ⚙ 配置 + ⋯ 菜单；按 agent 形态差异化"继续"操作）
function renderTaskItem(t, currentThreadId) {
  const at = t.agent_type || "ivr";
  const agent = AGENTS[at] || AGENT_LIST[0];
  const title = threadTitle(t);
  const label = title.slice(0, 14) + (title.length > 14 ? "…" : "");
  const isCurrent = t.id === currentThreadId;
  // ⋯ 菜单里的"继续"操作（"修改配置"已提到主行 ⚙ 按钮，去重——评审 #3 优化）
  const formOps = {
    "prepare-then-write": `<div class="task-menu-item" onclick="taskGoto('${t.id}','write')">📝 继续写作</div>`,
    "workflow-only": `<div class="task-menu-item" onclick="taskGoto('${t.id}','')">🔄 查看工作流</div>`,
    "chat-search": `<div class="task-menu-item" onclick="taskGoto('${t.id}','')">💬 继续对话</div>`,
  };
  const extra = formOps[agent.form] || "";
  return `<div class="nav-item nav-item-task ${isCurrent ? "active" : ""} ${t.pinned ? "pinned" : ""}" data-tid="${t.id}" onclick="taskGoto('${t.id}','')" style="cursor:pointer;">
    <span class="agent-dot" style="background:${agent.color}"></span>
    <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1;">${escapeHtml(label)}</span>
    ${t.pinned ? '<span class="task-pin">📌</span>' : ""}
    <span class="agent-tag">${agent.display_name}</span>
    <button class="task-config-btn" title="修改配置" onclick="event.preventDefault();event.stopPropagation();taskGoto('${t.id}','setup')">⚙</button>
    <button class="task-more" onclick="event.preventDefault();event.stopPropagation();toggleTaskMenu('${t.id}')">⋯</button>
  </div>`;
}

// 任务菜单（动态插入，避免每个 item 都带一个隐藏菜单 DOM）
let _openTaskMenu = null;
function toggleTaskMenu(tid) {
  if (_openTaskMenu) { _openTaskMenu.remove(); _openTaskMenu = null; }
  const t = getThread(tid);
  if (!t) return;
  const at = t.agent_type || "ivr";
  const agent = AGENTS[at] || AGENT_LIST[0];
  const itemEl = document.querySelector(`.nav-item-task[data-tid="${tid}"]`);
  if (!itemEl) return;
  // ⋯ 菜单项（参考样例顺序：置顶/重命名/修改配置/继续/复制链接/删除；"继续"按 form 差异化）
  const formOps = {
    "prepare-then-write": `<div class="task-menu-item" onclick="taskGoto('${tid}','write')">📝 继续写作</div>`,
    "workflow-only": `<div class="task-menu-item" onclick="taskGoto('${tid}','')">🔄 查看工作流</div>`,
    "chat-search": `<div class="task-menu-item" onclick="taskGoto('${tid}','')">💬 继续对话</div>`,
  };
  const menu = document.createElement("div");
  menu.className = "task-menu";
  menu.innerHTML = `
    <div class="task-menu-item" onclick="taskTogglePin('${tid}')">${t.pinned ? "取消置顶" : "📌 置顶"}</div>
    <div class="task-menu-item" onclick="taskRename('${tid}')">✎ 重命名</div>
    <div class="task-menu-item" onclick="taskGoto('${tid}','setup')">⚙ 修改配置</div>
    ${formOps[agent.form] || ""}
    <div class="task-menu-item" onclick="taskCopyLink('${tid}')">🔗 复制链接</div>
    <div class="task-menu-sep"></div>
    <div class="task-menu-item danger" onclick="taskDelete('${tid}')">🗑 删除任务</div>`;
  itemEl.appendChild(menu);
  _openTaskMenu = menu;
  setTimeout(() => {
    document.addEventListener("click", function close(e) {
      if (!menu.contains(e.target)) { menu.remove(); _openTaskMenu = null; document.removeEventListener("click", close); }
    });
  }, 0);
}
function taskRename(tid) {
  const t = getThread(tid); if (!t) return;
  const name = window.prompt("重命名任务", threadTitle(t));
  if (name && name.trim()) { renameThread(tid, name.trim()); refreshSidebar(); }
}
function taskTogglePin(tid) { togglePinThread(tid); refreshSidebar(); }
function taskDelete(tid) {
  const t = getThread(tid); if (!t) return;
  const title = threadTitle(t);
  // 软删除 + 5s 撤销条（不弹 confirm 打断流，ChatGPT/Linear 式）
  softDeleteThread(tid);
  refreshSidebar();
  const wrap = document.createElement("div");
  wrap.className = "undo-banner";
  wrap.innerHTML = `<span>已删除「${title.slice(0, 16)}」</span><button class="btn" id="undoDelete">撤销</button>`;
  document.body.appendChild(wrap);
  let timer = setTimeout(() => { wrap.remove(); hardDeleteThread(tid); }, 5000);
  document.getElementById("undoDelete").onclick = () => {
    clearTimeout(timer);
    restoreThread(tid);
    wrap.remove();
    refreshSidebar();
  };
}
function taskCopyLink(tid) {
  const t = getThread(tid); if (!t) return;
  const at = t.agent_type || "ivr";
  const agent = AGENTS[at] || AGENT_LIST[0];
  const url = `${location.origin}${location.pathname.replace(/[^/]*$/, "")}${agent.route}?thread=${tid}`;
  navigator.clipboard?.writeText(url).catch(() => {});
  showToast("链接已复制", 1200);
}
function taskGoto(tid, stage) {
  const t = getThread(tid); if (!t) return;
  const at = t.agent_type || "ivr";
  const agent = AGENTS[at] || AGENT_LIST[0];
  const params = new URLSearchParams({ thread: tid });
  if (stage) params.set("stage", stage);
  location.href = `${agent.route}?${params}`;
}
function refreshSidebar() {
  const sb = document.getElementById("sidebar");
  if (sb) sb.innerHTML = renderSidebar(_sidebarRoute, _sidebarThreadId);
}

// 新建会话并带入一句话（@切换 agent 时单 thread 单 agent 约束的一键解决）
function newThreadWithMessage(text, agentType) {
  const t = createThread();
  t.agent_name = AGENTS[agentType].lead_agent_name;
  t.agent_type = agentType;
  appendMessage(t.id, "user", text);
  upsertThread(t);
  const params = new URLSearchParams({ thread: t.id });
  location.href = `${AGENTS[agentType].route}?${params}`;
}

// ── 消息列表 ──
function renderMessages(messages) {
  if (!messages.length) return "";
  return messages.map((m) => `
    <div class="msg ${m.role}">
      <div class="msg-bubble">${escapeHtml(m.content)}</div>
      <div class="msg-meta">${m.role === "user" ? "你" : (m.agent || "assistant")} · ${formatTime(m.ts)}</div>
    </div>
  `).join("");
}
function escapeHtml(s) { return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c])); }
function formatTime(ts) { const d = new Date(ts); return `${d.getHours().toString().padStart(2,"0")}:${d.getMinutes().toString().padStart(2,"0")}`; }

// ── 输入框 ──
function renderInputBox(opts = {}) {
  const { placeholder = "今天我能为你做些什么？", showAgentChips = true } = opts;
  return `
    <div class="input-box" id="inputBox">
      <div class="input-row">
        <textarea id="msgInput" placeholder="${placeholder}" rows="1"></textarea>
        <button class="btn btn-primary" id="sendBtn">发送</button>
      </div>
      ${showAgentChips ? `<div class="input-tools">
        ${AGENT_LIST.map((a) => `
          <button class="btn agent-quick-btn" data-agent="${a.agent_type}">
            <span class="agent-dot" style="background:${a.color}"></span>${a.display_name}
          </button>
        `).join("")}
        <span class="text-xs text-muted" style="margin-left:auto;">@ 选择智能体 · Enter 发送</span>
      </div>` : ""}
      <div id="mentionDropdown" class="dropdown" style="display:none;"></div>
    </div>
  `;
}

function bindInputBox(onSend) {
  const input = document.getElementById("msgInput");
  const sendBtn = document.getElementById("sendBtn");
  const dropdown = document.getElementById("mentionDropdown");
  if (!input) return;

  input.addEventListener("input", () => {
    input.style.height = "auto";
    input.style.height = Math.min(input.scrollHeight, 120) + "px";
    const val = input.value;
    const atMatch = val.slice(0, input.selectionStart).match(/@([^@\s]*)$/);
    if (atMatch) {
      const q = atMatch[1];
      const matches = getCurrentAgentList().filter((a) => a.display_name.includes(q) || a.agent_type.includes(q));
      if (matches.length) {
        dropdown.innerHTML = matches.map((a) => `
          <div class="dropdown-item" data-agent="${a.agent_type}">
            <span class="agent-dot" style="background:${a.color}"></span>
            <span>@${a.display_name}</span>
            <span class="text-xs text-muted" style="margin-left:auto;">${a.agent_type}</span>
          </div>`).join("");
        dropdown.style.display = "block";
        dropdown.querySelectorAll(".dropdown-item").forEach((el) => {
          el.onclick = () => {
            const at = el.getAttribute("data-agent");
            input.value = val.slice(0, input.selectionStart - atMatch[0].length) + "@" + AGENTS[at].display_name + " " + val.slice(input.selectionStart);
            dropdown.style.display = "none";
            input.focus();
          };
        });
      } else dropdown.style.display = "none";
    } else dropdown.style.display = "none";
  });

  document.querySelectorAll(".agent-quick-btn").forEach((btn) => {
    btn.onclick = () => {
      const at = btn.getAttribute("data-agent");
      input.value = "@" + AGENTS[at].display_name + " " + input.value;
      input.focus();
      input.dispatchEvent(new Event("input"));
    };
  });

  const doSend = () => {
    const raw = input.value.trim();
    if (!raw) return;
    const { override, cleanText } = parseMention(raw);
    input.value = "";
    input.style.height = "auto";
    if (dropdown) dropdown.style.display = "none";
    onSend(cleanText, override);
  };
  sendBtn.onclick = doSend;
  input.addEventListener("keydown", (e) => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); doSend(); } });
}

// ── mismatch ──
function checkMismatch(expected, threadId) {
  const thread = getThread(threadId);
  if (!thread) return null;
  const threadAgent = thread.agent_type || "ivr";
  if (threadAgent !== expected) return { expected, actual: threadAgent, actualAgent: AGENTS[threadAgent] };
  return null;
}
function renderMismatchBanner(mismatch) {
  const url = `${mismatch.actualAgent.route}?thread=${getQueryThread()}`;
  return `<div class="mismatch-banner">
    <span style="font-size:1.1rem;">⚠️</span>
    <span>该会话属于「${mismatch.actualAgent.display_name}」，与当前工作台不匹配。</span>
    <button class="btn btn-primary" style="margin-left:auto;" onclick="redirectTo('${url}', '正在前往「${mismatch.actualAgent.display_name}」…')">前往 ${mismatch.actualAgent.display_name}</button>
  </div>`;
}
// mismatch 重定向用过渡卡片
function redirectTo(url, text) {
  transitionThenGo(text, url, { ms: 1200, kind: "redirect", cancelable: true });
}

// ── 消息操作 ──
function appendMessage(threadId, role, content, agent) {
  const thread = getThread(threadId);
  if (!thread) return;
  thread.messages.push({ role, content, agent, ts: Date.now() });
  upsertThread(thread);
}
function mockAgentReply(agentType, userMsg) {
  const replies = {
    ivr: `好的，进入投价报告流程。已收到："${userMsg.slice(0, 30)}…"。请先在准备阶段完成配置，再开始写作。`,
    credit: `收到信贷评估请求："${userMsg.slice(0, 30)}…"。正在调取企业征信数据，执行工作流。`,
    allocation: `收到："${userMsg.slice(0, 30)}…"。让我搜索当前市场数据，为你制定配置方案。`,
  };
  return replies[agentType] || `已收到："${userMsg}"`;
}

// ── 流式对话（POST /api/chat/stream，SSE 逐 token 渲染）──
// 后端自动 ensureConversation + 落库用户消息与 Agent 回复；前端只渲染 + 流后 refreshThread。
// onToken(token, fullText) 每个 token 回调；onDone(data) 流结束；onError(msg) 出错。
async function streamChat(conversationId, message, agentType, onToken, onDone, onError) {
  const session = getSession() || {};
  let resp;
  try {
    resp = await fetch(API_BASE + "/api/chat/stream", {
      method: "POST",
      headers: { "Content-Type": "application/json", "Accept": "text/event-stream" },
      body: JSON.stringify({
        sessionId: conversationId,
        userId: session.id || session.username || "anonymous",  // 优先 sys_user.id
        role: session.roleId || null,                           // DB role id
        tenantId: session.tenantId || null,
        message: message,
        agentType: agentType || null,
      }),
    });
  } catch (e) {
    if (onError) onError(e.message || String(e));
    return;
  }
  if (!resp.ok || !resp.body) {
    const text = await resp.text().catch(() => "");
    if (onError) onError(text || ("HTTP " + resp.status));
    return;
  }
  const reader = resp.body.getReader();
  const decoder = new TextDecoder("utf-8");
  let buffer = "";
  let assistantText = "";
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let idx;
      // SSE 事件块以空行分隔
      while ((idx = buffer.indexOf("\n\n")) !== -1) {
        const block = buffer.slice(0, idx);
        buffer = buffer.slice(idx + 2);
        const ev = parseSseBlock(block);
        if (!ev) continue;
        if (ev.event === "token" && ev.data && ev.data.text != null) {
          assistantText += ev.data.text;
          if (onToken) onToken(ev.data.text, assistantText);
        } else if (ev.event === "done") {
          if (onDone) onDone(ev.data || {});
        } else if (ev.event === "error") {
          if (onError) onError((ev.data && ev.data.message) || "流式错误");
          return;
        } else if (ev.event === "interaction_pending") {
          // HITL 中断：MVP 简单提示，后续可弹确认表单
          assistantText += "\n[需确认]";
          if (onToken) onToken("\n[需确认]", assistantText);
        }
      }
    }
  } catch (e) {
    if (onError) onError(e.message || String(e));
  }
}
// 解析一个 SSE 事件块（event:xxx\ndata:{...}，可能多行 data）
function parseSseBlock(block) {
  let event = "message";
  const dataLines = [];
  for (const line of block.split("\n")) {
    if (line.startsWith("event:")) event = line.slice(6).trim();
    else if (line.startsWith("data:")) dataLines.push(line.slice(5));
  }
  if (!dataLines.length) return null;
  const dataStr = dataLines.join("\n").trim();
  try { return { event, data: JSON.parse(dataStr) }; }
  catch { return { event, data: dataStr }; }
}
window.streamChat = streamChat;

// ── 智能体卡片（agents.html 用）──
function getAgentLastUsed(agentType) {
  const agentThreads = Object.values(loadThreads()).filter((t) => (t.agent_type || "ivr") === agentType);
  if (!agentThreads.length) return null;
  return Math.max(...agentThreads.map((t) => t.created_at));
}
function formatTimeAgo(ts) {
  if (!ts) return "从未使用";
  const diff = Date.now() - ts;
  const min = Math.floor(diff / 60000);
  if (min < 1) return "刚刚使用";
  if (min < 60) return min + " 分钟前使用";
  const hr = Math.floor(min / 60);
  if (hr < 24) return hr + " 小时前使用";
  const day = Math.floor(hr / 24);
  return day + " 天前使用";
}
const FAV_KEY = "agent-switch-favorites";
function getFavorites() { try { return JSON.parse(localStorage.getItem(FAV_KEY) || "[]"); } catch { return []; } }
function toggleFavorite(agentType) {
  const favs = getFavorites();
  const i = favs.indexOf(agentType);
  if (i >= 0) favs.splice(i, 1); else favs.push(agentType);
  localStorage.setItem(FAV_KEY, JSON.stringify(favs));
}
function isFavorite(agentType) { return getFavorites().includes(agentType); }

function renderAgentCard(agent) {
  const fav = isFavorite(agent.agent_type);
  const lastUsed = getAgentLastUsed(agent.agent_type);
  // tag tint 从 color_family 大类读（invest→250 蓝 / credit→145 绿 / wealth→60 橙 / risk→25 红 / data→295 紫）
  const familyHue = { invest: "250", credit: "145", wealth: "60", risk: "25", data: "295" }[agent.color_family] || "250";
  return `
    <div class="agent-card">
      <div class="agent-card-header">
        <div class="agent-card-icon" style="background:${agent.color}1a;">${agent.icon}</div>
        <div style="flex:1;min-width:0;">
          <div class="agent-card-title">${agent.display_name}</div>
          <div class="text-xs text-muted" style="margin-top:1px;">${agent.role}</div>
        </div>
        <button class="fav-btn ${fav ? "active" : ""}" data-fav="${agent.agent_type}" title="${fav ? "取消收藏" : "收藏置顶"}">${fav ? "★" : "☆"}</button>
      </div>
      <div class="agent-card-desc">${agent.short_desc}</div>
      ${renderAgentCapabilities(agent, { compact: true })}
      <div class="agent-card-meta"><span class="agent-dot" style="background:${agent.color}"></span>${formatTimeAgo(lastUsed)}</div>
      <div class="agent-card-tags">${agent.tags.map((t) => `<span class="tag" style="background:oklch(0.94 0.03 ${familyHue});color:oklch(0.4 0.1 ${familyHue});">${t}</span>`).join("")}</div>
      <div class="starter-chips" style="display:flex;flex-wrap:wrap;gap:0.25rem;margin-bottom:0.75rem;">
        ${(agent.starters || []).map((s) => `<span class="starter-chip" onclick="event.stopPropagation();location.href='index.html?agent=${agent.agent_type}'">${s}</span>`).join("")}
      </div>
      <div class="agent-card-actions">
        <button class="btn btn-primary" onclick="location.href='index.html?agent=${agent.agent_type}'">
          <span>对话</span>
        </button>
        <button class="btn" onclick="directCallAgent('${agent.agent_type}')">
          <span>直接调用</span>
        </button>
      </div>
    </div>
  `;
}

// ── Cmd+K 命令面板（C：Claude Code/Linear 标配，全局快速切换 agent/新对话/最近会话 + 键盘导航）──
let _cmdkItems = [];
let _cmdkIndex = -1;

function initCommandPalette() {
  if (document.getElementById("cmdkOverlay")) return;
  const overlay = document.createElement("div");
  overlay.id = "cmdkOverlay";
  overlay.className = "cmdk-overlay";
  overlay.style.display = "none";
  overlay.innerHTML = `
    <div class="cmdk" onclick="event.stopPropagation()">
      <input class="cmdk-input" id="cmdkInput" placeholder="输入命令或搜索 agent / 最近会话…" />
      <div class="cmdk-list" id="cmdkList"></div>
    </div>`;
  overlay.onclick = () => closeCmdk();
  document.body.appendChild(overlay);
  const input = overlay.querySelector("#cmdkInput");
  input.addEventListener("input", () => { renderCmdkList(input.value); _cmdkIndex = -1; });
  input.addEventListener("keydown", (e) => {
    if (e.key === "Escape") { closeCmdk(); return; }
    const items = _cmdkItems;
    if (!items.length) return;
    if (e.key === "ArrowDown") {
      e.preventDefault();
      _cmdkIndex = (_cmdkIndex + 1) % items.length;
      highlightCmdk();
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      _cmdkIndex = (_cmdkIndex - 1 + items.length) % items.length;
      highlightCmdk();
    } else if (e.key === "Enter") {
      e.preventDefault();
      const it = items[_cmdkIndex >= 0 ? _cmdkIndex : 0];
      if (it) { location.href = it.href; closeCmdk(); }
    }
  });
  document.addEventListener("keydown", (e) => {
    if ((e.metaKey || e.ctrlKey) && (e.key === "k" || e.key === "K")) { e.preventDefault(); openCmdk(); }
  });
}
function highlightCmdk() {
  document.querySelectorAll("#cmdkList .cmdk-item").forEach((el, i) => {
    el.classList.toggle("cmdk-active", i === _cmdkIndex);
    if (i === _cmdkIndex) el.scrollIntoView({ block: "nearest" });
  });
}
function openCmdk() {
  const o = document.getElementById("cmdkOverlay");
  if (!o) return;
  o.style.display = "flex";
  _cmdkIndex = -1;
  renderCmdkList("");
  setTimeout(() => document.getElementById("cmdkInput").focus(), 10);
}
function closeCmdk() {
  const o = document.getElementById("cmdkOverlay");
  if (o) o.style.display = "none";
}
function renderCmdkList(q) {
  q = q.trim().toLowerCase();
  const list = document.getElementById("cmdkList");
  if (!list) return;
  const groups = [
    { label: "操作", items: [{ icon: "✚", title: "新对话", hint: "→", href: "index.html" }] },
    { label: "智能体", items: getCurrentAgentList().map((a) => ({ icon: a.icon, title: a.display_name, hint: a.role, href: a.route + "?agent=" + a.agent_type })) },
    { label: "最近会话", items: Object.values(loadThreads()).sort((a, b) => b.created_at - a.created_at).slice(0, 5).map((t) => {
      const at = t.agent_type || "ivr";
      const a = AGENTS[at] || AGENT_LIST[0];
      const title = (t.messages[0] && t.messages[0].content) || "(空会话)";
      return { icon: a.icon, title: title.slice(0, 28), hint: a.display_name, href: a.route + "?thread=" + t.id };
    }) },
  ];
  _cmdkItems = [];
  let html = "";
  for (const g of groups) {
    const items = q ? g.items.filter((i) => i.title.toLowerCase().includes(q) || i.hint.toLowerCase().includes(q)) : g.items;
    if (!items.length) continue;
    html += `<div class="cmdk-group">${g.label}</div>`;
    for (const i of items) {
      _cmdkItems.push(i);
      html += `<div class="cmdk-item" data-idx="${_cmdkItems.length - 1}" onclick="location.href='${i.href}'; closeCmdk();"><span class="cmdk-icon">${i.icon}</span><span class="cmdk-title">${escapeHtml(i.title)}</span><span class="cmdk-hint">${escapeHtml(i.hint)}</span></div>`;
    }
  }
  list.innerHTML = html || `<div class="text-xs text-muted" style="padding:1rem;text-align:center;">无匹配</div>`;
}
// 自动初始化
if (document.readyState !== "loading") initCommandPalette();
else document.addEventListener("DOMContentLoaded", initCommandPalette);

// 常驻 SOP 卡片（index.html 欢迎区）：角色头 + 典型任务（介绍用法，不显智能体列表）
function renderSOPCard() {
  const role = getCurrentRole();
  // 管理员看全部智能体的典型任务；业务角色看自己涉及智能体的任务
  const agents = isAdmin() ? Object.values(AGENTS) : [...role.agents, ...role.agentsSecondary].map((t) => AGENTS[t]).filter(Boolean);
  const tasks = agents.flatMap((a) => (a.starters || []).slice(0, 1)).slice(0, 4);
  return `
    <div class="dashboard-role-row">
      <div class="dashboard-role-name">
        <span class="agent-dot" style="background:${getCurrentRoleColor(role)}"></span>
        <span>${role.icon} ${escapeHtml(role.display_name)} · 标准操作流程</span>
      </div>
      <button class="role-detail-btn" onclick="openRoleDetail()" style="width:auto;margin-top:0;padding:0.25rem 0.5rem;">查看完整 SOP →</button>
    </div>
    <div class="dashboard-role-desc">${escapeHtml(role.role_desc)}</div>
    <div class="dashboard-section">
      <div class="dashboard-section-label">典型任务（点击填入输入框，开始使用）</div>
      <div class="dashboard-tasks">
        ${tasks.map((t) => `<div class="dashboard-task-row" onclick="fillExampleText('${encodeURIComponent(t).replace(/'/g, "'")}')">${escapeHtml(t)}</div>`).join("")}
      </div>
    </div>
  `;
}
// 返回角色色（color_family → oklch 变量）
function getCurrentRoleColor(role) {
  return `var(--${role.color_family || "invest"})`;
}
// 点 SOP 任务填入输入框（用 unescape 解码 escapeHtml/escape-URI 过的文本）
function fillExampleText(encoded) {
  const t = decodeURIComponent(encoded);
  const input = document.getElementById("msgInput");
  input.value = t;
  input.focus();
  input.dispatchEvent(new InputEvent("input", { bubbles: true }));
}
// 暴露 fillExampleText（让 inline onclick 能用）
window.fillExampleText = fillExampleText;


// ── 智能体能力静态展示（评审 #3：只读 chip，无编辑）──
// 模式：brief（agents.html 卡片，只显技能 chip + MCP/工具数量）/ compact（index dashboard，三行全显）
// 主要展示在 index dashboard（compact）；agents.html 简略（brief），避免多页重复详情
function renderAgentCapabilities(agent, opts = {}) {
  const mode = opts.compact ? "compact" : (opts.brief ? "brief" : "full");
  if (mode === "brief") {
    const skillCount = (agent.skills || []).length;
    const mcpCount = (agent.mcps || []).length;
    const toolCount = (agent.tools || []).length;
    return `<div class="agent-caps brief">
      <div class="cap-row">
        <span class="cap-label">🛠 技能</span>
        <div class="cap-chips">${(agent.skills || []).slice(0, 3).map((n) => `<span class="cap-chip">${escapeHtml(skillName(n))}</span>`).join("")}${skillCount > 3 ? `<span class="cap-chip more">+${skillCount - 3}</span>` : ""}</div>
      </div>
      <div class="cap-brief-meta">🔌 MCP ${mcpCount} · ⚙️ 工具 ${toolCount}</div>
    </div>`;
  }
  const row = (icon, label, items, nameFn) =>
    items && items.length
      ? `<div class="cap-row">
           <span class="cap-label">${icon} ${label}</span>
           <div class="cap-chips">${items.map((n) => `<span class="cap-chip">${escapeHtml(nameFn(n))}</span>`).join("")}</div>
         </div>`
      : "";
  return `<div class="agent-caps compact">
    ${row("🛠", "技能", agent.skills, skillName)}
    ${row("🔌", "MCP", agent.mcps, mcpName)}
    ${row("⚙️", "工具", agent.tools, toolName)}
  </div>`;
}
window.renderAgentCapabilities = renderAgentCapabilities;

// ── 溯源通用组件（评审 #5：reports 走 overlay，credit/allocation 走右侧抽屉）──
// 溯源 mock 数据（仅 ivr 用，reports.html 调；credit/allocation 无溯源）
const SOURCES_MOCK = {
  ivr: [
    { title: "📄 招股说明书 P88", source: "示例生物医药公司_招股说明书.pdf", snippet: "本次募资 8.5 亿元，其中 5 亿用于年产 500 万支重组蛋白药物生产基地建设…", link: "#p88" },
    { title: "📄 招股说明书 P92", source: "示例生物医药公司_招股说明书.pdf", snippet: "公司 2024 年营收 4.2 亿，净利润 0.9 亿，毛利率 78%…", link: "#p92" },
    { title: "📊 行业研报 · 生物制品 2025", source: "示例知识库", snippet: "重组蛋白药物市场 CAGR 18%，国产替代加速…", link: "#r1" },
  ],
};
// 渲染溯源卡片列表（thread 决定 agent_type，context.chapter 可选）
function renderSourcesPanel(thread, context = {}) {
  const at = (thread && thread.agent_type) || "ivr";
  const items = SOURCES_MOCK[at] || [];
  const heading = context.chapter ? "当前章节：" + context.chapter : "本会话关联溯源";
  return `<div class="sources-head text-xs text-muted" style="margin-bottom:0.375rem;">${escapeHtml(heading)} — 关联溯源（${items.length}）</div>
    <div class="sources-list">${items
      .map(
        (c) => `<div class="citation-card">
        <div class="citation-title">${escapeHtml(c.title)}</div>
        <div class="citation-source">${escapeHtml(c.source)}</div>
        <div class="citation-snippet">${escapeHtml(c.snippet)}</div>
        <a class="citation-link" href="${c.link}">查看原文 →</a>
      </div>`
      )
      .join("")}</div>`;
}
window.renderSourcesPanel = renderSourcesPanel;

// ── reports.html 右栏叠加层 toggle（评审 #4：对话常驻 + 溯源/COT 可选 overlay）──
function toggleOverlay(name) {
  const layer = document.getElementById(name + "Layer");
  if (!layer) return;
  const open = !layer.hidden;
  layer.hidden = open;
  const tab = document.querySelector('.panel-tab[data-ptab="' + name + '"]');
  if (tab) tab.classList.toggle("active", !open);
  const chatLayer = document.getElementById("chatLayer");
  if (chatLayer) chatLayer.style.flex = open ? "1" : "1 1 55%";
}
function closeOverlay(name) {
  const layer = document.getElementById(name + "Layer");
  if (!layer) return;
  layer.hidden = true;
  const tab = document.querySelector('.panel-tab[data-ptab="' + name + '"]');
  if (tab) tab.classList.remove("active");
  const chatLayer = document.getElementById("chatLayer");
  if (chatLayer) chatLayer.style.flex = "1";
}
window.toggleOverlay = toggleOverlay;
window.closeOverlay = closeOverlay;

// ── 溯源抽屉已移除（credit/allocation 右栏只显对话，无溯源；仅 reports 走 overlay）──
