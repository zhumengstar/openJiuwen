/* 证券 QA 提示词优化工具 —— 自包含前端逻辑，无外部依赖 */

(function () {
  'use strict';

  var state = {
    mode: 'quick',
    jobId: null,
    pollingTimer: null,
  };

  var els = {
    modeSeg: document.getElementById('modeSeg'),
    datasetSelect: document.getElementById('datasetSelect'),
    promptArea: document.getElementById('promptArea'),
    fileInput: document.getElementById('fileInput'),
    fileHint: document.getElementById('fileHint'),
    startBtn: document.getElementById('startBtn'),
    resetBtn: document.getElementById('resetBtn'),
    progressCard: document.getElementById('progressCard'),
    progressFill: document.getElementById('progressFill'),
    progressPercent: document.getElementById('progressPercent'),
    progressStage: document.getElementById('progressStage'),
    progressMessage: document.getElementById('progressMessage'),
    errorCard: document.getElementById('errorCard'),
    resultCard: document.getElementById('resultCard'),
    resultTabs: document.getElementById('resultTabs'),
    summaryContent: document.getElementById('summaryContent'),
    promptContent: document.getElementById('promptContent'),
    copyPromptBtn: document.getElementById('copyPromptBtn'),
    reportFrame: document.getElementById('reportFrame'),
  };

  // -------------------------------------------------------------------------
  // 工具
  // -------------------------------------------------------------------------
  function show(el) { el.classList.remove('hidden'); }
  function hide(el) { el.classList.add('hidden'); }

  function api(path, opts) {
    return fetch(path, opts || {}).then(function (resp) {
      return resp.json().catch(function () {
        return { success: false, error: '响应解析失败（HTTP ' + resp.status + '）' };
      });
    });
  }

  function escapeHtml(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;');
  }

  // 轻量 Markdown → HTML（覆盖本工具返回的列表 / 加粗 / 代码块）
  function markdownToHtml(text) {
    if (!text) {
      return '<p class="muted">（无内容）</p>';
    }
    var t = escapeHtml(text);
    t = t.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>');
    t = t.replace(/`(.+?)`/g, '<code>$1</code>');
    var lines = t.split('\n');
    var out = [];
    var inCode = false;
    lines.forEach(function (line) {
      if (/^\s*```/.test(line)) {
        if (inCode) { out.push('</pre>'); inCode = false; }
        else { out.push('<pre>'); inCode = true; }
        return;
      }
      if (inCode) { out.push(line); return; }
      var li = line.match(/^\s*[-*]\s+(.*)$/);
      if (li) { out.push('<li>' + li[1] + '</li>'); }
      else if (line.trim() === '') { out.push(''); }
      else { out.push('<p>' + line + '</p>'); }
    });
    if (inCode) { out.push('</pre>'); }
    return out.join('\n');
  }

  // -------------------------------------------------------------------------
  // 数据加载
  // -------------------------------------------------------------------------
  function loadDatasets() {
    api('/api/datasets').then(function (data) {
      var sel = els.datasetSelect;
      sel.innerHTML = '';
      if (!data.success || !data.datasets || !data.datasets.length) {
        var opt = document.createElement('option');
        opt.value = '';
        opt.textContent = '无可用数据集';
        sel.appendChild(opt);
        return;
      }
      data.datasets.forEach(function (d) {
        var opt = document.createElement('option');
        opt.value = d.value;
        opt.textContent = d.name + (d.value === data.default ? '（默认）' : '');
        if (d.value === data.default) { opt.selected = true; }
        sel.appendChild(opt);
      });
    });
  }

  // -------------------------------------------------------------------------
  // 事件绑定
  // -------------------------------------------------------------------------
  els.modeSeg.addEventListener('click', function (e) {
    var btn = e.target.closest('.seg-btn');
    if (!btn) { return; }
    state.mode = btn.getAttribute('data-mode');
    els.modeSeg.querySelectorAll('.seg-btn').forEach(function (b) {
      b.classList.toggle('active', b === btn);
    });
  });

  els.fileInput.addEventListener('change', function (e) {
    var file = e.target.files && e.target.files[0];
    if (!file) { return; }
    var reader = new FileReader();
    reader.onload = function () {
      els.promptArea.value = String(reader.result || '');
      els.fileHint.textContent = file.name;
    };
    reader.readAsText(file, 'utf-8');
  });

  els.resultTabs.addEventListener('click', function (e) {
    var btn = e.target.closest('.tab-btn');
    if (!btn) { return; }
    var tab = btn.getAttribute('data-tab');
    els.resultTabs.querySelectorAll('.tab-btn').forEach(function (b) {
      b.classList.toggle('active', b === btn);
    });
    document.querySelectorAll('.tab-body').forEach(function (body) {
      body.classList.toggle('active', body.id === 'tab-' + tab);
    });
  });

  els.copyPromptBtn.addEventListener('click', function () {
    var text = els.promptContent.textContent;
    if (!text) { return; }
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () {
        els.copyPromptBtn.textContent = '已复制';
        setTimeout(function () { els.copyPromptBtn.textContent = '复制'; }, 1500);
      });
    }
  });

  els.resetBtn.addEventListener('click', function () {
    stopPolling();
    els.promptArea.value = '';
    els.fileHint.textContent = '';
    hide(els.progressCard);
    hide(els.errorCard);
    hide(els.resultCard);
  });

  els.startBtn.addEventListener('click', startOptimization);

  // -------------------------------------------------------------------------
  // 核心流程
  // -------------------------------------------------------------------------
  function startOptimization() {
    var prompt = els.promptArea.value.trim();
    if (!prompt) {
      showError('请先填写或上传优化前提示词。');
      return;
    }

    hide(els.errorCard);
    hide(els.resultCard);
    show(els.progressCard);
    setProgress(0, '提交中', '正在提交优化任务…');
    els.startBtn.disabled = true;

    api('/api/optimize', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        prompt: prompt,
        mode: state.mode,
        dataset: els.datasetSelect.value || '',
      }),
    }).then(function (data) {
      if (!data.success) {
        els.startBtn.disabled = false;
        showError(data.error || '提交失败');
        return;
      }
      state.jobId = data.job_id;
      startPolling();
    });
  }

  function startPolling() {
    stopPolling();
    state.pollingTimer = setInterval(pollProgress, 1200);
    pollProgress();
  }

  function stopPolling() {
    if (state.pollingTimer) {
      clearInterval(state.pollingTimer);
      state.pollingTimer = null;
    }
  }

  function pollProgress() {
    if (!state.jobId) { return; }
    api('/api/progress/' + state.jobId).then(function (data) {
      if (!data.success) {
        stopPolling();
        els.startBtn.disabled = false;
        showError(data.error || '查询进度失败');
        return;
      }
      setProgress(data.percent || 0, data.stage || '—', data.message || '—');

      if (data.status === 'done') {
        stopPolling();
        fetchResult();
      } else if (data.status === 'error') {
        stopPolling();
        els.startBtn.disabled = false;
        showError(data.error || data.message || '优化失败');
      }
    });
  }

  function fetchResult() {
    api('/api/result/' + state.jobId).then(function (data) {
      els.startBtn.disabled = false;
      if (!data.success) {
        showError(data.error || '获取结果失败');
        return;
      }
      renderResult(data);
    });
  }

  function renderResult(data) {
    // 优化点总结
    els.summaryContent.innerHTML = markdownToHtml(data.optimization_summary);

    // 优化后提示词
    els.promptContent.textContent = data.optimized_prompt || '（未生成）';

    // 完整报告（直接注入 HTML）
    els.reportFrame.srcdoc = data.report_html || '<p>（报告未生成）</p>';

    show(els.resultCard);
    // 默认切到总结页
    switchTab('summary');
  }

  function switchTab(tab) {
    els.resultTabs.querySelectorAll('.tab-btn').forEach(function (b) {
      b.classList.toggle('active', b.getAttribute('data-tab') === tab);
    });
    document.querySelectorAll('.tab-body').forEach(function (body) {
      body.classList.toggle('active', body.id === 'tab-' + tab);
    });
  }

  function setProgress(pct, stage, msg) {
    els.progressFill.style.width = (pct || 0) + '%';
    els.progressPercent.textContent = (pct || 0) + '%';
    els.progressStage.textContent = stage || '—';
    els.progressMessage.textContent = msg || '—';
  }

  function showError(msg) {
    els.errorCard.textContent = msg || '发生未知错误';
    show(els.errorCard);
  }

  // 初始化
  loadDatasets();
})();