from pathlib import Path
import shutil
import subprocess

import pytest
from dialogue_management_builder.scenario_loader import load_scenarios
from dialogue_management_builder.session_models import SessionConflict
from dialogue_management_builder.session_service import SessionService
from dialogue_management_builder.session_store import SessionStore
from dialogue_management_builder.web_projection import WebProjection
from test_autonomous_sessions import JourneyModel


def test_page_projection_recovery_and_correction(tmp_path):
    store = SessionStore(tmp_path / "journey.db")
    page = WebProjection(SessionService(store, load_scenarios(), JourneyModel()))
    s = page.create({"scenario_id": "repayment-reminder", "mode": "strict"})
    sid = s["session_id"]
    s = page.turn(
        sid,
        {
            "operation_id": "first",
            "expected_revision": 0,
            "utterance": "是我，现在可以说，周五处理",
        },
    )
    assert s["current_node"] == "confirm_plan"
    s = page.turn(
        sid, {"operation_id": "confirm", "expected_revision": 1, "utterance": "对的"}
    )
    assert s["current_node"] == "contact"
    restored = WebProjection(
        SessionService(SessionStore(store.path), load_scenarios(), JourneyModel())
    )
    s = restored.get(sid)
    s = restored.turn(
        sid,
        {
            "operation_id": "correct",
            "expected_revision": s["revision"],
            "utterance": "改成周一处理，下午联系我",
        },
    )
    assert s["current_node"] == "confirm_plan"
    assert any(not f["valid"] and f["key"] == "plan_confirmed" for f in s["facts"])
    s = restored.turn(
        sid,
        {
            "operation_id": "confirm-new",
            "expected_revision": s["revision"],
            "utterance": "对的",
        },
    )
    assert s["status"] == "complete"
    with pytest.raises(SessionConflict):
        restored.turn(
            sid,
            {
                "operation_id": "after-end",
                "expected_revision": s["revision"],
                "utterance": "再聊聊",
            },
        )


def test_snapshot_does_not_drift_between_sessions(tmp_path):
    scenarios = load_scenarios()
    service = SessionService(SessionStore(tmp_path / "snapshots.db"), scenarios)
    first = service.create("repayment-reminder", "strict")
    scenarios["repayment-reminder"]["title"] = "新配置标题"
    assert (
        service.store.get(first["session_id"]).scenario_snapshot["title"] == "还款提醒"
    )


def test_latest_session_selection_wins_with_reordered_fetches():
    """执行完整发布JS；控制网络返回顺序，核对页面状态及后续提交目标。"""
    node = shutil.which("node")
    assert node, "Node.js is required for the shipped UI regression"
    source = Path(__file__).resolve().parents[1] / "examples/workbench/dual-mode.js"
    probe = r"""
const vm = require('node:vm'), fs = require('node:fs'), assert = require('node:assert/strict');
const elements = new Map(), storage = new Map(), pending = [];
function el(id = '') {
  return { id, value: id === 'scenario' ? 'synthetic' : '', disabled: false,
    textContent: '', hidden: false, dataset: {}, children: [],
    classList: { toggle() {}, add() {}, remove() {}, contains() { return true; } },
    append(...items) { this.children.push(...items); },
    replaceChildren(...items) { this.children = items; }, setAttribute() {}, focus() {} };
}
const byId = id => { if (!elements.has(id)) elements.set(id, el(id)); return elements.get(id); };
const response = body => ({ ok: true, json: async () => body });
const state = id => ({ session_id: id, mode: 'strict', revision: 0, status: 'needs-input',
  scenario_snapshot: { scenario_id: 'synthetic', title: '合成场景' },
  turns: [], goals: [], facts: [], gaps: [], opening: '合成开场' });
const context = vm.createContext({ console, AbortController,
  document: { getElementById: byId, createElement: () => el(),
    querySelectorAll: () => [], addEventListener() {} },
  localStorage: { setItem: (k,v) => storage.set(k,v), getItem: k => storage.get(k) },
  setTimeout: () => 1, clearTimeout() {}, confirm: () => true,
  crypto: { randomUUID: () => 'synthetic-operation' },
  fetch: (path, options) => {
    if (path === '/api/v2/scenarios') return Promise.resolve(response({
      scenarios: [], model: { configured: true, name: 'synthetic' } }));
    if (path === '/api/v2/sessions' && options.method === 'GET')
      return Promise.resolve(response({ sessions: [] }));
    return new Promise((resolve,reject) => pending.push({ path, options, resolve, reject }));
  }
});
const run = code => vm.runInContext(code, context);
const take = path => { const index = pending.findIndex(x => x.path === path);
  assert.notEqual(index, -1, 'expected request ' + path); return pending.splice(index,1)[0]; };
const select = id => run('loadSession(' + JSON.stringify(id) + ')');
const selected = () => run('current && current.session_id');
const assertSelected = id => {
  assert.equal(selected(), id); assert.equal(storage.get('dialogue.session'), id);
  assert.ok(byId('session-meta').textContent.startsWith(id + ' ·'));
};
(async () => {
  vm.runInContext(fs.readFileSync(process.argv[1], 'utf8'), context);
  await new Promise(resolve => setImmediate(resolve));

  // B是最后一次选择；A晚到不得覆盖B、存储、显示和composer状态。
  const a = select('A'), b = select('B');
  assert.equal(byId('send').disabled, true);
  assert.equal(byId('utterance').disabled, true);
  const beforeSubmit = pending.length;
  await byId('turn-form').onsubmit({ preventDefault() {} });
  assert.equal(pending.length, beforeSubmit);
  take('/api/v2/sessions/B').resolve(response(state('B'))); await b;
  assertSelected('B'); assert.equal(byId('send').disabled, false);
  take('/api/v2/sessions/A').resolve(response(state('A'))); await a;
  assertSelected('B');

  // 旧读取失败也不得覆盖新会话的提示或状态。
  const staleError = select('old-error'), fresh = select('fresh');
  take('/api/v2/sessions/fresh').resolve(response(state('fresh'))); await fresh;
  take('/api/v2/sessions/old-error').reject(new Error('stale error')); await staleError;
  assertSelected('fresh'); assert.equal(byId('notice').textContent, '');

  // 新建会话使此前所有读取过期；旧finally不能解除创建中的busy。
  const old = select('before-create'), created = run('create("strict")');
  take('/api/v2/sessions/before-create').reject(new Error('obsolete'));
  await old; assert.equal(run('busy'), true); assert.equal(byId('send').disabled, true);
  const noExtraLoad = pending.length; await select('ignored-while-creating');
  assert.equal(pending.length, noExtraLoad);
  take('/api/v2/sessions').resolve(response(state('created'))); await created;
  assertSelected('created'); assert.equal(run('busy'), false);

  // 新建完成后才到达的旧成功响应同样被拒绝。
  const delayed = select('delayed'), newer = run('create("strict")');
  take('/api/v2/sessions').resolve(response(state('newest'))); await newer;
  take('/api/v2/sessions/delayed').resolve(response(state('delayed'))); await delayed;
  assertSelected('newest');

  // 最新选择失败时不允许继续向之前会话发送。
  const failed = select('missing');
  take('/api/v2/sessions/missing').reject(new Error('not found')); await failed;
  assert.equal(selected(), null); assert.equal(byId('send').disabled, true);
  assert.equal(byId('utterance').disabled, true);
  assert.equal(byId('notice').textContent, 'not found');
  assert.equal(storage.get('dialogue.session'), 'newest');
  assert.equal(pending.length, 0);
  console.log('PASS: five session selection race scenarios');
})().catch(error => { console.error(error); process.exitCode = 1; });
"""
    result = subprocess.run(
        [node, "-e", probe, str(source)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=15,
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert "five session selection race scenarios" in result.stdout
