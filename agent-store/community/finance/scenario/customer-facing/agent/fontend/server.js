'use strict';

/**
 * MBA 前端静态托管 + AG-UI ↔ L1 MOA Agent 协议桥接。
 *
 * 前端（app.js / mba-copilot.js）使用 AG-UI 事件流访问 `/v1/query`；
 * L1 MOA Agent 对外是「custom-rest + SSE」，事件体在 `custom_rsp_data` 中。
 * 本服务负责：
 *   1. 静态文件托管（index.html / app.js / styles.css / agui/*）
 *   2. HTTP 侧兼容接口：/health、/demo-cases.json、/v1/reset_conversation
 *   3. /v1/query：入方向把 AG-UI 请求翻译成 L1 请求；出方向把 L1 SSE 翻译成 AG-UI 事件
 *
 * 仅使用 Node 内置模块，无需安装依赖。Node >= 18（需要全局 fetch）。
 */

const http = require('node:http');
const net = require('node:net');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');

const ROOT = __dirname;
const PORT = Number(process.env.PORT || 18080);
const HOST = process.env.HOST || '0.0.0.0';

const L1_BASE = (process.env.L1_BASE_URL || 'http://127.0.0.1:18092').replace(/\/+$/, '');
const L1_AGENT_ID = process.env.L1_AGENT_ID || 'l1-moa-agent';
const L1_PROJECT_ID = process.env.L1_PROJECT_ID || 'mock_project_id';
const L1_WORKSPACE_ID = process.env.L1_WORKSPACE_ID || '12';
const L1_INTENT = process.env.L1_INTENT || 'LATEST';
const L1_TIMEOUT_SECONDS = process.env.L1_TIMEOUT_SECONDS || '180';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.map': 'application/json; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8'
};

const conversations = new Map();

// ---------------------------------------------------------------------------
// 通用工具
// ---------------------------------------------------------------------------

function log(...args) {
  console.log(`[${new Date().toISOString()}]`, ...args);
}

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store'
  });
  res.end(body);
}

function readBody(req, limit = 4 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > limit) {
        reject(new Error('request body too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8');
      if (!raw) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch (error) {
        reject(new Error(`invalid JSON: ${error.message}`));
      }
    });
    req.on('error', reject);
  });
}

function probeUpstream() {
  return new Promise((resolve) => {
    let settled = false;
    const done = (value) => {
      if (settled) return;
      settled = true;
      resolve(value);
    };
    let url;
    try {
      url = new URL(L1_BASE);
    } catch {
      return done(false);
    }
    const socket = net.createConnection({
      host: url.hostname,
      port: Number(url.port || 80)
    });
    socket.setTimeout(800);
    socket.once('connect', () => {
      socket.destroy();
      done(true);
    });
    socket.once('timeout', () => {
      socket.destroy();
      done(false);
    });
    socket.once('error', () => {
      socket.destroy();
      done(false);
    });
  });
}

let healthCache = { at: 0, value: false };
async function upstreamAlive() {
  const now = Date.now();
  if (now - healthCache.at < 3000) return healthCache.value;
  const value = await probeUpstream();
  healthCache = { at: now, value };
  return value;
}

// ---------------------------------------------------------------------------
// 静态资源
// ---------------------------------------------------------------------------

async function serveStatic(req, res, pathname) {
  let relative = decodeURIComponent(pathname);
  if (relative === '/' || relative === '') relative = '/index.html';
  if (relative.endsWith('/')) relative += 'index.html';

  const target = path.resolve(ROOT, '.' + relative);
  if (target !== ROOT && !target.startsWith(ROOT + path.sep)) {
    res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Forbidden');
    return;
  }

  let stat;
  try {
    stat = await fsp.stat(target);
  } catch {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Not Found');
    return;
  }
  if (!stat.isFile()) {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Not Found');
    return;
  }

  const ext = path.extname(target).toLowerCase();
  res.writeHead(200, {
    'Content-Type': MIME[ext] || 'application/octet-stream',
    'Content-Length': stat.size,
    'Cache-Control': 'no-cache'
  });
  if (req.method === 'HEAD') {
    res.end();
    return;
  }
  fs.createReadStream(target).pipe(res);
}

// ---------------------------------------------------------------------------
// AG-UI 事件发射
// ---------------------------------------------------------------------------

function createEmitter(res) {
  let closed = false;
  res.on('close', () => { closed = true; });
  return function emit(event) {
    if (closed || res.writableEnded) return;
    res.write(`data: ${JSON.stringify(event)}\n\n`);
  };
}

const AGENT_ID = 'agent.l1-moa-agent';

function initialSnapshot() {
  return {
    status: 'STREAMING',
    agent_id: AGENT_ID,
    intent: null,
    plan: null,
    pendingToolCall: null,
    interaction: null,
    assistant: { content: '' },
    children: {},
    pipeline_steps: [],
    execution_evidence: []
  };
}

function toPhaseStatus(raw) {
  switch (String(raw || '').toUpperCase()) {
    case 'RUNNING':
    case 'IN_PROGRESS':
    case 'ACTIVE':
      return 'running';
    case 'SUCCEEDED':
    case 'SUCCESS':
    case 'COMPLETE':
    case 'COMPLETED':
    case 'DONE':
      return 'done';
    case 'FAILED':
    case 'ERROR':
      return 'failed';
    case 'SKIPPED':
    case 'CANCELED':
    case 'CANCELLED':
      return 'done';
    default:
      return 'pending';
  }
}

function phaseLabelOf(item) {
  const candidateName = String(
    (Array.isArray(item?.candidates) && item.candidates[0] && item.candidates[0].name)
      || item?.execution_strategy?.name
      || ''
  ).trim();
  const content = String(item?.content || '').trim();
  const name = candidateName || content;
  if (!name) return '办理理财购买';
  const short = name.length > 12 ? name.slice(0, 12) : name;
  return `办理${short}`;
}

/**
 * 将一次 L1 SSE 响应翻译成 AG-UI 事件流。
 * 只消费顶层 `custom_rsp_data`，忽略 `controller_output` 里的回放，避免双份渲染。
 */
async function bridgeL1ToAgUi(res, conversationId, queryText, signal) {
  const emit = createEmitter(res);
  const runId = `run-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
  const threadId = conversationId;
  const processMessageId = `activity-process-${runId}`;

  let runStarted = false;
  let runFinished = false;
  let textOpen = false;
  const textMessageId = `assistant-${runId}`;

  const phases = [];
  const phaseIndex = new Map();
  let currentPhaseId = '';

  let hitlSent = false;
  let pendingHitl = null;

  // 会话级未解决 HITL：前端 openHitlChooser 会扫描全量历史，
  // 只要存在一条未 resolved 的 HITL 就会抑制所有助手文本，
  // 因此每轮开始时必须把上一轮已作答的 HITL 标记为已解决。
  const conversation = conversations.get(conversationId) || { updatedAt: Date.now() };
  if (!Array.isArray(conversation.outstandingHitls)) conversation.outstandingHitls = [];
  conversations.set(conversationId, conversation);

  function resolveOutstandingHitls() {
    if (!conversation.outstandingHitls.length) return;
    const answered = conversation.outstandingHitls.splice(0);
    for (const item of answered) {
      emit({
        type: 'ACTIVITY_SNAPSHOT',
        messageId: `activity-hitl-${item.interactionId}`,
        activityType: 'HITL',
        replace: true,
        content: { ...item.interaction, resolved: true, status: 'complete' }
      });
    }
  }

  function startRun() {
    if (runStarted) return;
    runStarted = true;
    emit({ type: 'RUN_STARTED', threadId, runId });
    emit({ type: 'STATE_SNAPSHOT', snapshot: initialSnapshot() });
    resolveOutstandingHitls();
  }

  function emitProcess() {
    if (!phases.length) return;
    const running = phases.filter((phase) => phase.status === 'running');
    const current = running.length ? running[running.length - 1].id : (currentPhaseId || phases[phases.length - 1].id);
    const pending = phases.some((phase) => phase.status === 'pending');
    emit({
      type: 'ACTIVITY_SNAPSHOT',
      messageId: processMessageId,
      activityType: 'PROCESS',
      replace: true,
      content: {
        status: running.length || pending ? 'running' : 'done',
        current,
        phases: phases.map((phase) => ({ id: phase.id, label: phase.label, status: phase.status }))
      }
    });
  }

  function upsertPhase(item, status) {
    const id = String(item?.id || '').trim();
    if (!id) return;
    const label = phaseLabelOf(item);
    const mapped = status || toPhaseStatus(item?.status);
    const existing = phaseIndex.get(id);
    if (existing) {
      existing.status = mapped;
      if (label) existing.label = label;
    } else {
      const phase = { id, label, status: mapped };
      phaseIndex.set(id, phase);
      phases.push(phase);
    }
    if (mapped === 'running') currentPhaseId = id;
    else if (!currentPhaseId) currentPhaseId = id;
  }

  function openText() {
    if (textOpen) return;
    textOpen = true;
    emit({ type: 'TEXT_MESSAGE_START', messageId: textMessageId, role: 'assistant' });
  }

  function closeText() {
    if (!textOpen) return;
    textOpen = false;
    emit({ type: 'TEXT_MESSAGE_END', messageId: textMessageId });
  }

  function buildInteraction(event) {
    const questions = Array.isArray(event?.questions) ? event.questions : [];
    const first = questions[0] || {};
    const options = (Array.isArray(first.options) ? first.options : [])
      .map((option) => {
        if (typeof option === 'string') {
          const label = option.trim();
          return { optionId: label, label, description: '' };
        }
        const label = String(option?.label || option?.optionId || '').trim();
        return { optionId: label, label, description: String(option?.description || '') };
      })
      .filter((option) => option.optionId);

    const promptParts = questions
      .map((question) => {
        const header = String(question?.header || '').trim();
        const text = String(question?.question || '').trim();
        if (!text) return '';
        return header ? `【${header}】${text}` : text;
      })
      .filter(Boolean);
    const prompt = promptParts.join('\n') || String(event?.content || '').trim();

    return {
      interactionId: String(event?.interrupt_id || `hitl-${Date.now()}`),
      prompt,
      title: String(first.header || '').trim(),
      clarificationKind: '',
      type: '',
      mode: 'SINGLE_SELECT',
      minSelections: 1,
      maxSelections: 1,
      resolved: false,
      status: 'pending',
      options,
      questions
    };
  }

  function emitHitl(event) {
    if (hitlSent) return;
    hitlSent = true;
    closeText();

    const interaction = buildInteraction(event);
    const toolCallId = `hitl-${interaction.interactionId}`;
    pendingHitl = {
      toolCallId,
      toolCallName: 'hitl.interaction',
      interactionId: interaction.interactionId
    };
    conversation.outstandingHitls.push({
      interactionId: interaction.interactionId,
      interaction
    });

    emit({ type: 'TOOL_CALL_START', toolCallId, toolCallName: 'hitl.interaction' });
    emit({ type: 'TOOL_CALL_ARGS', toolCallId, delta: JSON.stringify(interaction) });
    emit({ type: 'TOOL_CALL_END', toolCallId });
    emit({
      type: 'ACTIVITY_SNAPSHOT',
      messageId: `activity-hitl-${interaction.interactionId}`,
      activityType: 'HITL',
      replace: true,
      content: interaction
    });
    emit({
      type: 'STATE_SNAPSHOT',
      snapshot: {
        ...initialSnapshot(),
        status: 'NEED_USER',
        interaction,
        pendingToolCall: pendingHitl
      }
    });
  }

  function finish(status, result) {
    if (runFinished) return;
    runFinished = true;
    closeText();
    emit({ type: 'RUN_FINISHED', threadId, runId, result: result || { status } });
  }

  function handleEvent(event) {
    const name = String(event?.event || '').trim();
    if (!name) return;

    switch (name) {
      case 'task_submitted':
        startRun();
        break;
      case 'task_working':
        startRun();
        break;
      case 'todolist_item':
        startRun();
        upsertPhase(event.data, null);
        emitProcess();
        break;
      case 'todo_start':
        startRun();
        upsertPhase(event.data, 'running');
        emitProcess();
        break;
      case 'todo_end':
        startRun();
        upsertPhase(event.data, null);
        emitProcess();
        break;
      case 'final_answer_chunk': {
        startRun();
        const content = String(event.content || '');
        if (content) {
          openText();
          emit({ type: 'TEXT_MESSAGE_CONTENT', messageId: textMessageId, delta: content });
        }
        break;
      }
      case 'interrupt_start':
        startRun();
        emitHitl(event);
        break;
      case 'task_input_required':
        startRun();
        finish('INPUT_REQUIRED', { status: 'INPUT_REQUIRED' });
        break;
      default:
        // todolist_start / todolist_end / think_* / task_output / summary /
        // controller_output / __interaction__ 等均不直接上屏。
        break;
    }
  }

  try {
    await consumeL1(conversationId, queryText, handleEvent, signal);
    if (!runStarted) startRun();
    finish('COMPLETED', { status: 'COMPLETED' });
  } catch (error) {
    if (error && error.name === 'AbortError') {
      // 客户端主动取消，不再回写
      runFinished = true;
      return;
    }
    log('L1 stream error:', error && error.message ? error.message : error);
    if (!runStarted) startRun();
    if (!runFinished) {
      closeText();
      runFinished = true;
      emit({ type: 'RUN_ERROR', message: String((error && error.message) || error) });
    }
  }
}

// ---------------------------------------------------------------------------
// L1 调用
// ---------------------------------------------------------------------------

function buildL1Payload(conversationId, queryText) {
  return {
    role_name: 'user',
    input: { query: queryText },
    agent_id: L1_AGENT_ID,
    role_id: 'user',
    stream: true,
    conversation_id: conversationId,
    timeout: L1_TIMEOUT_SECONDS,
    custom_data: {
      inputs: {
        query: queryText,
        intent: L1_INTENT,
        clientIP: '127.0.0.1',
        userAgent: 'XXMobilePhone',
        wap_sessionId: 'COEWRAND',
        wapbCookieList: 'XXWAPB_BETA_VER=betea',
        wap_grayFlag: 'XXGRAY',
        wap_userName: 'test'
      }
    }
  };
}

function l1Endpoint(conversationId) {
  const url = new URL(
    `${L1_BASE}/v1/${encodeURIComponent(L1_PROJECT_ID)}/agents/${encodeURIComponent(L1_AGENT_ID)}`
    + `/conversations/${encodeURIComponent(conversationId)}`
  );
  url.searchParams.set('type', 'controller');
  url.searchParams.set('workspace_id', L1_WORKSPACE_ID);
  return url.toString();
}

async function consumeL1(conversationId, queryText, onEvent, signal) {
  const response = await fetch(l1Endpoint(conversationId), {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      Accept: 'text/event-stream'
    },
    body: JSON.stringify(buildL1Payload(conversationId, queryText)),
    signal
  });

  if (!response.ok) {
    const detail = await response.text().catch(() => '');
    throw new Error(`L1 HTTP ${response.status}${detail ? `: ${detail.slice(0, 300)}` : ''}`);
  }
  if (!response.body) throw new Error('L1 response has no body');

  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  const separator = /\r?\n\r?\n/;

  const handleBlock = (block) => {
    const dataLines = block
      .split(/\r?\n/)
      .filter((line) => line.startsWith('data:'))
      .map((line) => line.slice(5).replace(/^ /, ''));
    if (!dataLines.length) return;
    let envelope;
    try {
      envelope = JSON.parse(dataLines.join('\n'));
    } catch {
      return;
    }
    const event = envelope && envelope.custom_rsp_data;
    if (event && typeof event === 'object') onEvent(event);
  };

  for await (const chunk of response.body) {
    buffer += decoder.decode(chunk, { stream: true });
    let match;
    while ((match = separator.exec(buffer)) !== null) {
      const block = buffer.slice(0, match.index);
      buffer = buffer.slice(match.index + match[0].length);
      handleBlock(block);
    }
  }
  buffer += decoder.decode();
  if (buffer.trim()) handleBlock(buffer);
}

// ---------------------------------------------------------------------------
// 请求解析
// ---------------------------------------------------------------------------

function lastUserText(body) {
  const messages = Array.isArray(body?.messages) ? body.messages : [];
  for (let i = messages.length - 1; i >= 0; i -= 1) {
    const message = messages[i];
    if (message && message.role === 'user') {
      if (typeof message.content === 'string') return message.content;
      if (message.content != null) return String(message.content);
    }
  }
  return String(body?.message || '');
}

function conversationIdOf(body) {
  const id = String(body?.conversation_id || body?.threadId || '').trim();
  if (id) return id;
  return `mba-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
}

// ---------------------------------------------------------------------------
// /v1/query
// ---------------------------------------------------------------------------

async function handleStreamQuery(req, res, body) {
  const conversationId = conversationIdOf(body);
  const queryText = lastUserText(body).trim();
  if (!queryText) {
    sendJson(res, 400, { success: false, error: 'empty query' });
    return;
  }
  const record = conversations.get(conversationId) || {};
  record.updatedAt = Date.now();
  record.query = queryText;
  conversations.set(conversationId, record);

  const controller = new AbortController();
  req.on('close', () => {
    if (!res.writableEnded) controller.abort();
  });

  res.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-cache, no-transform',
    Connection: 'keep-alive',
    'X-Accel-Buffering': 'no'
  });
  res.flushHeaders?.();

  log('query', { conversationId, query: queryText });
  await bridgeL1ToAgUi(res, conversationId, queryText, controller.signal);
  if (!res.writableEnded) res.end();
}

async function handleNonStreamQuery(res, body) {
  const conversationId = conversationIdOf(body);
  const queryText = lastUserText(body).trim();
  if (!queryText) {
    sendJson(res, 400, { success: false, error: 'empty query' });
    return;
  }

  const parts = [];
  let interruptText = '';
  await consumeL1(conversationId, queryText, (event) => {
    const name = String(event?.event || '');
    if (name === 'final_answer_chunk' && event.content) parts.push(String(event.content));
    if (name === 'interrupt_start' && event.content) interruptText = String(event.content);
  });

  const answer = parts.join('\n') || interruptText;
  sendJson(res, 200, {
    success: true,
    result: { result_data: { answer, accounts: [], items: [] }, answer },
    data: { answer }
  });
}

// ---------------------------------------------------------------------------
// 路由
// ---------------------------------------------------------------------------

const server = http.createServer(async (req, res) => {
  let url;
  try {
    url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  } catch {
    res.writeHead(400).end('Bad Request');
    return;
  }
  const pathname = url.pathname;

  try {
    if (pathname === '/health' && (req.method === 'GET' || req.method === 'HEAD')) {
      const alive = await upstreamAlive();
      sendJson(res, 200, {
        agent_loaded: alive,
        version: alive ? `bridge → ${L1_AGENT_ID}` : 'L1 不可达',
        upstream: L1_BASE,
        agent_id: L1_AGENT_ID
      });
      return;
    }

    if (pathname === '/v1/reset_conversation' && req.method === 'POST') {
      const body = await readBody(req).catch(() => ({}));
      const id = String(body?.conversation_id || '').trim();
      if (id) conversations.delete(id);
      sendJson(res, 200, { ok: true });
      return;
    }

    if (pathname === '/v1/query' && req.method === 'POST') {
      const body = await readBody(req);
      if (body && body.stream === false) {
        await handleNonStreamQuery(res, body);
      } else {
        await handleStreamQuery(req, res, body || {});
      }
      return;
    }

    if (req.method === 'GET' || req.method === 'HEAD') {
      if (pathname === '/favicon.ico') {
        res.writeHead(204).end();
        return;
      }
      await serveStatic(req, res, pathname);
      return;
    }

    res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Method Not Allowed');
  } catch (error) {
    log('request failed:', req.method, pathname, error && error.message ? error.message : error);
    if (!res.headersSent) {
      sendJson(res, 500, { success: false, error: String((error && error.message) || error) });
    } else if (!res.writableEnded) {
      res.end();
    }
  }
});

server.listen(PORT, HOST, () => {
  log(`MBA bridge listening on http://127.0.0.1:${PORT}`);
  log(`static root: ${ROOT}`);
  log(`L1 upstream: ${L1_BASE} (agent=${L1_AGENT_ID})`);
});
