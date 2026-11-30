(() => {
const state = { config: null, runId: null, timer: null, wireAfter: 0, wire: [] };
const $ = (id) => document.getElementById(id);

async function request(url, options) {
  const response = await fetch(url, options);
  const text = await response.text();
  let body;
  try { body = JSON.parse(text); } catch { body = { error: text }; }
  if (!response.ok) throw new Error(body.error || `HTTP ${response.status}`);
  return body;
}

async function boot() {
  state.config = await request('/api/runtime/config');
  $('runtimeUrl').value = state.config.runtimeUrl;
  $('scenario').innerHTML = state.config.scenarios.map(s => `<option value="${s.id}">${s.title}</option>`).join('');
  updateScenario();
  await health();
  setInterval(health, 4000);
}

function updateScenario() {
  const selected = state.config.scenarios.find(s => s.id === $('scenario').value);
  $('scenarioCopy').textContent = selected?.description || '';
  if (selected?.mode) {
    $('mode').value = selected.mode;
    $('mode').disabled = true;
    $('scenarioCopy').textContent += ` Required mode: ${selected.mode}.`;
  } else {
    $('mode').disabled = false;
  }
  $('continueWrap').hidden = $('scenario').value !== 'input-linear';
}

async function health() {
  try {
    const value = await request(`/api/runtime/health?url=${encodeURIComponent($('runtimeUrl').value)}`);
    $('healthDot').className = 'ok';
    $('healthText').textContent = value.status;
    $('connectionText').textContent = `${value.service} · ${$('runtimeUrl').value}`;
  } catch (error) {
    $('healthDot').className = 'bad';
    $('healthText').textContent = 'OFFLINE';
    $('connectionText').textContent = error.message;
  }
}

async function run(event) {
  event.preventDefault();
  resetView();
  setRunControlsDisabled(true);
  $('runStatus').textContent = 'STARTING';
  try {
    const result = await request('/api/runtime/run', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ runtimeUrl: $('runtimeUrl').value, scenario: $('scenario').value,
        mode: $('mode').value, input: $('input').value, continueInput: $('continueInput').value })
    });
    state.runId = result.runId;
    state.timer = setInterval(pollRun, 350);
    await pollRun();
  } catch (error) {
    $('runStatus').textContent = 'FAILED';
    renderDiagnostics([{ at: new Date().toISOString(), message: error.message }]);
    setRunControlsDisabled(false);
  }
}

async function pollRun() {
  if (!state.runId) return;
  try {
    const value = await request(`/api/runtime/runs/${encodeURIComponent(state.runId)}`);
    renderRun(value);
    if (!['QUEUED', 'RUNNING'].includes(value.status)) {
      clearInterval(state.timer); state.timer = null; setRunControlsDisabled(false);
      await refreshWire();
    }
  } catch (error) {
    clearInterval(state.timer); setRunControlsDisabled(false);
    renderDiagnostics([{ at: new Date().toISOString(), message: error.message }]);
  }
}

function renderRun(run) {
  $('runStatus').textContent = run.status;
  $('runStatus').style.color = ['COMPLETED', 'VERIFIED'].includes(run.status) ? '#147d64' : run.status === 'FAILED' ? '#b23a3a' : '#9b6512';
  $('invocationRef').textContent = run.invocationRef || '-';
  $('recoveryContract').textContent = run.recoveryContract || '-';
  $('toolExecutions').textContent = run.toolExecutions ?? 0;
  renderEvents(run.events || []);
  renderDiagnostics(run.diagnostics || []);
  renderHistory(run.treeHistory || []);
  renderTree(run.tree);
  $('snapshotJson').textContent = run.snapshot ? pretty(run.snapshot) : (run.error || 'Waiting for completion.');
}

function renderEvents(events) {
  $('eventCount').textContent = events.length;
  if (!events.length) { $('eventList').className = 'timeline empty-state'; $('eventList').textContent = 'No SDK events yet.'; return; }
  $('eventList').className = 'timeline';
  $('eventList').innerHTML = events.map(event => `<article class="event"><time>${clock(event.at)}</time>` +
    `<span class="event-type">${escapeHtml(event.type)}</span><pre>${escapeHtml(pretty(event.value))}</pre></article>`).join('');
}

function renderDiagnostics(items) {
  if (!items.length) { $('diagnostics').className = 'diagnostics empty-state'; $('diagnostics').textContent = 'Lifecycle and recovery diagnostics appear here.'; return; }
  $('diagnostics').className = 'diagnostics';
  $('diagnostics').innerHTML = items.slice().reverse().map(item => `<div class="diag"><time>${clock(item.at)}</time>${escapeHtml(item.message)}</div>`).join('');
}

function renderHistory(items) {
  $('historyCount').textContent = items.length;
  if (!items.length) { $('treeHistory').className = 'revision-list empty-state'; $('treeHistory').textContent = 'No revisions.'; return; }
  $('treeHistory').className = 'revision-list';
  $('treeHistory').innerHTML = items.slice().reverse().map(item => `<div class="revision"><strong>r${item.revision}</strong>` +
    `<span>${escapeHtml(item.completeness)} · ${escapeHtml(item.speakingPhase)} · active ${escapeHtml(item.activeSpeakers ?? 0)}</span></div>`).join('');
}

function renderTree(tree) {
  if (!tree?.root) {
    $('treeCanvas').className = 'tree-canvas empty-state'; $('treeCanvas').textContent = 'No call tree snapshot available.';
    ['completeness','speakingPhase','lastObservedSpeaker','activeSpeakers'].forEach(id => $(id).textContent = '-'); $('treeRevision').textContent = 'rev -'; return;
  }
  const lastObserved = tree.lastObservedSpeaker || tree.currentSpeaker;
  const activeSpeakers = tree.activeSpeakers || (tree.currentSpeaker ? [tree.currentSpeaker] : []);
  const activeKeys = new Set(activeSpeakers.map(keyId));
  $('treeCanvas').className = 'tree-canvas';
  $('treeCanvas').innerHTML = nodeHtml(tree.root, activeKeys, lastObserved, true);
  $('completeness').textContent = tree.completeness;
  $('speakingPhase').textContent = tree.speakingPhase;
  $('lastObservedSpeaker').textContent = speakerText(lastObserved);
  $('activeSpeakers').textContent = activeSpeakers.length ? activeSpeakers.map(speakerText).join(', ') : '-';
  $('treeRevision').textContent = `rev ${tree.revision}`;
}

function nodeHtml(node, activeKeys, lastObserved, root) {
  const active = activeKeys.has(keyId(node.key));
  const current = lastObserved && lastObserved.taskId === node.key.taskId && lastObserved.agentId === node.key.agentId;
  const artifacts = (node.artifacts || []).map(a => `<div class="artifact"><strong>${escapeHtml(a.artifactId)} · ${a.complete ? 'complete' : 'open'}</strong>` +
    `<pre>${escapeHtml(a.parts.map(part => part.text ?? pretty(part.data)).join('\n'))}</pre></div>`).join('');
  const children = (node.children || []).map(child => nodeHtml(child, activeKeys, lastObserved, false)).join('');
  return `<div class="tree-node ${root ? 'tree-root' : ''}"><div class="node-head ${active ? 'current' : ''} ${current ? 'last-observed' : ''}">` +
    `<span class="node-id">${escapeHtml(node.key.taskId)}</span><span class="node-state">${escapeHtml(node.state || 'unknown')}</span>` +
    `<span class="node-agent">${escapeHtml(node.key.agentId || 'root agent unknown')}</span>` +
    `${node.delegationIntent ? `<span class="node-intent">${escapeHtml(node.delegationIntent)}</span>` : ''}</div>${artifacts}${children}</div>`;
}

async function refreshWire() {
  try {
    const items = await request(`/api/runtime/requests?url=${encodeURIComponent($('runtimeUrl').value)}&after=0`);
    state.wire = items; $('wireCount').textContent = items.length;
    if (!items.length) { $('wireList').className = 'wire-list empty-state'; $('wireList').textContent = 'No A2A requests yet.'; return; }
    $('wireList').className = 'wire-list';
    $('wireList').innerHTML = items.slice().reverse().map(item => `<article class="wire-item"><div class="wire-head">` +
      `<strong>#${item.sequence} ${escapeHtml(item.method)}</strong><span>${clock(item.receivedAt)}</span></div>` +
      `<pre>${escapeHtml(pretty(item.body))}</pre></article>`).join('');
  } catch (error) {
    $('wireList').className = 'wire-list empty-state'; $('wireList').textContent = error.message;
  }
}

function resetView() {
  state.runId = null;
  if (state.timer) clearInterval(state.timer);
  $('eventList').className = 'timeline empty-state'; $('eventList').textContent = 'Waiting for SDK events.';
  $('treeCanvas').className = 'tree-canvas empty-state'; $('treeCanvas').textContent = 'Waiting for call tree snapshots.';
  $('snapshotJson').textContent = 'Waiting for completion.';
  $('recoveryContract').textContent = '-';
  renderDiagnostics([]); renderHistory([]); $('eventCount').textContent = '0';
}

function setRunControlsDisabled(disabled) {
  ['runButton', 'runtimeUrl', 'scenario', 'input', 'continueInput'].forEach(id => $(id).disabled = disabled);
  if (disabled) {
    $('mode').disabled = true;
  } else {
    updateScenario();
  }
}

function activateTab(button) {
  document.querySelectorAll('#runtime-debug .tab').forEach(tab => tab.classList.toggle('active', tab === button));
  document.querySelectorAll('#runtime-debug .view').forEach(view => view.classList.toggle('active', view.id === `view-${button.dataset.view}`));
}
function pretty(value) { return JSON.stringify(value, null, 2); }
function clock(value) { return value ? new Date(value).toLocaleTimeString('zh-CN', { hour12: false }) : '-'; }
function escapeHtml(value) { return String(value ?? '').replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])); }
function keyId(speaker) { return `${speaker?.agentId || ''}/${speaker?.taskId || ''}`; }
function speakerText(speaker) { return speaker ? `${speaker.agentId || '?'} / ${speaker.taskId}` : '-'; }

$('runForm').addEventListener('submit', run);
$('scenario').addEventListener('change', updateScenario);
$('refreshWire').addEventListener('click', refreshWire);
document.querySelectorAll('#runtime-debug .tab').forEach(button => button.addEventListener('click', () => activateTab(button)));
boot().catch(error => { $('connectionText').textContent = error.message; });

})();
