(() => {
  const $ = id => document.getElementById(id);
  let scenarios = [], targets = [], results = {}, modes = {}, focused = null;
  let running = false, connected = false, requesting = false, runId = 0, seq = 0, outcome;
  const checked = new Set();
  const labels = { idle: '未测试', running: '测试中', pass: '通过', fail: '失败', blocked: '环境不可用' };
  const element = (tag, className, text) => {
    const node = document.createElement(tag);
    node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  };
  function reset() {
    results = Object.fromEntries(scenarios.map(s => [s.id, { checks: [], info: [], state: 'idle' }]));
    modes = {}; outcome = undefined; seq = 0;
  }
  function accept({ runId: incoming, seq: index, event }) {
    if (incoming < runId) return;
    if (incoming !== runId) { runId = incoming; reset(); }
    if (index <= seq) return;
    seq = index;
    const row = results[event.scenarioId];
    switch (event.kind) {
      case 'RUN_START': running = true; break;
      case 'SUITE_START': modes[event.mode] = { state: 'running', message: event.message }; break;
      case 'SUITE_END': modes[event.mode] = { state: event.ok ? 'pass' : 'fail', message: event.message }; break;
      case 'SCENARIO_START': if (row) row.state = 'running'; break;
      case 'DETAIL': if (row) row.detail = event.run; break;
      case 'INFO': if (row) row.info.push(event.message); break;
      case 'CHECK': if (row) row.checks.push(event); break;
      case 'SCENARIO_END': if (row) row.state = event.blocked ? 'blocked' : event.ok ? 'pass' : 'fail'; break;
      case 'RUN_END': outcome = event; running = false; break;
    }
    if (event.message) $('footerStatus').textContent = event.message;
  }
  function render() {
    const disabled = !connected || running || requesting;
    $('runAllBtn').disabled = disabled;
    $('runSelectedBtn').disabled = disabled;
    $('statusBadge').className = `badge ${running ? 'running' : outcome ? outcome.ok ? 'pass' : 'fail' : 'idle'}`;
    $('statusBadge').textContent = !connected ? '连接中' : running ? '运行中' : outcome ? outcome.ok ? '本批次通过' : '本批次有失败' : '待命';
    $('targets').replaceChildren(...targets.map(target => {
      const value = modes[target.mode] ?? { state: 'idle', message: '点击按钮测试此模式的全部场景' };
      const card = element('article', 'target');
      const heading = element('div', 'target-heading');
      heading.append(element('h2', '', `直连 ${target.mode}`), element('span', `badge ${value.state}`, labels[value.state]));
      const button = element('button', '', `仅测试 ${target.mode}`);
      button.type = 'button'; button.disabled = disabled;
      button.onclick = () => run([], target.mode.toLowerCase());
      card.append(heading, element('code', 'endpoint', target.endpoint), element('p', 'muted', value.message), button);
      return card;
    }));
    $('scenarioList').replaceChildren(...scenarios.map(s => {
      const result = results[s.id];
      const row = element('div', `scenario ${result.state}${focused === s.id ? ' active' : ''}`);
      const cb = element('input', ''); cb.type = 'checkbox'; cb.checked = checked.has(s.id);
      cb.setAttribute('aria-label', `选择 ${s.mode} ${s.title}`);
      cb.onchange = () => cb.checked ? checked.add(s.id) : checked.delete(s.id);
      const body = element('button', 'scenario-body');
      body.type = 'button'; body.setAttribute('aria-pressed', String(focused === s.id));
      body.append(element('span', 'scenario-id', `${s.mode} · ${s.title}`), element('span', 'scenario-summary', s.summary));
      body.onclick = () => { focused = focused === s.id ? null : s.id; render(); };
      row.append(cb, body, element('span', `scenario-counts ${result.state}`, labels[result.state]));
      return row;
    }));
    const shown = focused ? scenarios.filter(s => s.id === focused) : scenarios;
    const checks = shown.flatMap(s => results[s.id].checks);
    const passed = checks.filter(c => c.ok).length;
    $('summaryBar').textContent = checks.length ? `${focused ? '当前场景' : '本批次'}：${checks.length} 条断言 · ${passed} 通过 · ${checks.length - passed} 失败`
      : running ? '正在运行，请等待断言结果…' : '尚无断言。可以测试全部、单个模式，或勾选场景。';
    $('clearFocusBtn').hidden = !focused;
    $('assertionList').replaceChildren(...shown.flatMap(s => {
      const row = results[s.id];
      if (!row.checks.length) return [];
      const detail = [];
      if (row.detail) {
        const item = element('li', '');
        const expand = element('details', '');
        expand.append(element('summary', '', '查看运行记录：快照、调用树、事件与诊断'),
          element('pre', '', JSON.stringify(row.detail, null, 2)));
        item.append(expand); detail.push(item);
      }
      return [element('li', 'marker', `${s.mode} · ${s.title}`), ...row.checks.map(c => element('li', c.ok ? 'ok' : 'fail', c.message)),
        ...row.info.map(message => element('li', 'info', message)), ...detail];
    }));
  }
  async function run(ids = [], mode = 'all') {
    requesting = true; render();
    try {
      const query = new URLSearchParams({ mode });
      if (ids.length) query.set('ids', ids.join(','));
      const response = await fetch(`/api/run?${query}`, { method: 'POST' });
      const body = await response.json();
      if (!response.ok) throw new Error(body.message ?? `HTTP ${response.status}`);
    } catch (error) {
      $('footerStatus').textContent = `无法开始测试：${error.message}`;
    } finally { requesting = false; render(); }
  }
  async function init() {
    try {
      const response = await fetch('/api/scenarios');
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      ({ scenarios, targets } = await response.json());
      reset(); $('scenarioCount').textContent = `(${scenarios.length})`;
      const stream = new EventSource('/api/events');
      stream.addEventListener('state', e => {
        const state = JSON.parse(e.data);
        connected = true;
        // 服务重启后 runId 会重置，完整状态仍是权威数据。
        runId = state.runId; reset();
        for (const event of state.events) accept(event);
        running = state.running;
        if (!state.events.length) $('footerStatus').textContent = '已连接。可一键验证 Runtime 与 Gateway。';
        render();
      });
      stream.addEventListener('progress', e => { accept(JSON.parse(e.data)); render(); });
      stream.onerror = () => { connected = false; $('footerStatus').textContent = '连接中断，正在重连并恢复当前结果…'; render(); };
      $('runAllBtn').onclick = () => run();
      $('runSelectedBtn').onclick = () => {
        if (!checked.size) { $('footerStatus').textContent = '请先勾选至少一个场景。'; return; }
        run([...checked]);
      };
      $('selectAllBtn').onclick = () => { scenarios.forEach(s => checked.add(s.id)); render(); };
      $('selectNoneBtn').onclick = () => { checked.clear(); render(); };
      $('clearFocusBtn').onclick = () => { focused = null; render(); };
      render();
    } catch (error) { $('footerStatus').textContent = `加载失败：${error.message}。请刷新页面重试。`; }
  }
  void init();
})();
