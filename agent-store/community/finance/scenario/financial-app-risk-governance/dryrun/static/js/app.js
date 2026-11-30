/* ================================================================
   前端交互逻辑：API 调用 + ECharts 渲染 + UI 事件
   业务数据与规则引擎在后端 Python，前端只负责展示与交互。
   ================================================================ */

const { DIMENSIONS, LEVELS, RISK_META, DIM_DEFS, DIM_HINTS, STAT_DESC } = window.APP_CONFIG;

let apps = [];
const radarInstances = {};

// ======================= Utility =======================
function lvlNum(l){ return LEVELS[l].num; }

function toast(msg, type){
  type = type || 'ok';
  var t = document.getElementById('toast');
  t.textContent = msg;
  t.className = 'toast show ' + type;
  clearTimeout(toast._t);
  toast._t = setTimeout(function(){ t.className = 'toast'; }, 2600);
}

async function fetchJSON(url, opts){
  opts = opts || {};
  var r = await fetch(url, opts);
  return r.json();
}

// ======================= Page Init =======================
async function initPage(){
  var view = document.querySelector('.view.active');
  if (!view) return;
  var viewId = view.id;

  var d = await fetchJSON('/api/apps');
  apps = d.ok ? d.apps : [];

  if (viewId === 'view-list') renderList();
  else if (viewId === 'view-heat') renderHeat();
  else if (viewId === 'view-control') renderControl();
  else if (viewId === 'view-add') renderForm();
}

// ======================= Stat Cards =======================
function renderStats(){
  var counts = {'高风险':0,'中高风险':0,'中风险':0,'低风险':0};
  apps.forEach(function(a){
    var lv = a.official || a.computed;
    counts[lv] = (counts[lv]||0)+1;
  });
  var data = [
    {cls:'high',  lv:'高风险'},
    {cls:'mhigh', lv:'中高风险'},
    {cls:'mid',   lv:'中风险'},
    {cls:'low',   lv:'低风险'}
  ];
  var el = document.getElementById('statRow');
  var cntAll = document.getElementById('cntAll');
  if (cntAll) cntAll.textContent = apps.length;
  if (!el) return;
  el.innerHTML = data.map(function(d){
    return '<div class="stat s-' + d.cls + '">' +
      '<div class="num">' + counts[d.lv] + '</div>' +
      '<div class="lbl">' + d.lv + '</div>' +
      '<div class="desc">' + (STAT_DESC[d.lv] || '') + '</div>' +
    '</div>';
  }).join('');
}

// ======================= List View =======================
var listMode = 'card';

function setListMode(m){
  listMode = m;
  document.querySelectorAll('.seg button[data-mode]').forEach(function(b){
    if (b.closest('.seg-mode')) return;
    b.classList.toggle('active', b.dataset.mode === m);
  });
  renderList();
}

function getFilteredApps(){
  var risk = '';
  var fr = document.getElementById('filterRisk');
  if (fr) risk = fr.value;
  var src = '';
  var fs = document.getElementById('filterSrc');
  if (fs) src = fs.value;
  var q = '';
  var si = document.getElementById('searchInput');
  if (si) q = si.value.trim().toLowerCase();
  return apps.filter(function(a){
    var lv = a.official || a.computed;
    if (risk && lv !== risk) return false;
    if (src === 'known' && a.source !== 'known') return false;
    if (src === 'custom' && a.source !== 'custom') return false;
    if (q && a.name.toLowerCase().indexOf(q) === -1) return false;
    return true;
  }).sort(function(a,b){
    return RISK_META[b.official||b.computed].order - RISK_META[a.official||a.computed].order;
  });
}

function renderList(){
  renderStats();
  var list = getFilteredApps();
  var c = document.getElementById('listContainer');
  if (!c) return;
  if (list.length === 0){
    c.innerHTML = '<div style="text-align:center;color:var(--c-text3);padding:50px">未找到匹配的应用</div>';
    return;
  }
  if (listMode === 'table'){ renderTable(list, c); return; }
  c.innerHTML = '<div class="app-grid">' + list.map(appCardHTML).join('') + '</div>';
  list.forEach(function(a){
    var el = document.getElementById('radar-' + a.id);
    if (el) renderRadar(el, a);
  });
}

function appCardHTML(a){
  var lv = a.official || a.computed;
  var meta = RISK_META[lv];
  var verify;
  if (a.source === 'known'){
    verify = a.computed === a.official
      ? '<span class="verify ok">✓ 规则验证一致</span>'
      : '<span class="verify warn" title="该案例由文档官方定级，规则计算结果为' + a.computed + '">⚠ 官方定级 / 规则计算存在差异</span>';
  } else {
    verify = '<span class="verify ok">✓ 规则计算定级</span>';
  }
  var chips = DIMENSIONS.map(function(d){
    var l = a.dims[d.key];
    return '<span class="dim-chip"><span class="dot" style="background:' + LEVELS[l].color + '"></span>' + d.short + '<span class="lv">' + l + '</span></span>';
  }).join('');
  var note = a.note ? '<div style="font-size:11px;color:var(--c-mhigh);margin-top:2px">ℹ ' + a.note + '</div>' : '';
  var isCustom = a.source === 'custom';
  var delBtn = isCustom ? '<button class="btn btn-del btn-sm" onclick="deleteApp(\'' + a.id + '\')" title="删除该应用">🗑</button>' : '';
  var delBtnFooter = isCustom ? '<button class="btn btn-del btn-sm" onclick="deleteApp(\'' + a.id + '\')">🗑 删除</button>' : '';
  return '<div class="app-card">' +
    '<div class="head">' +
      '<div class="info">' +
        '<div class="name" title="' + a.name + '">' + a.name + (isCustom ? ' <span style="font-size:10px;color:var(--c-primary);font-weight:600">[新增]</span>' : '') + '</div>' +
        '<div class="meta">' + (isCustom ? '新增应用' : '已知案例') + ' · ' + meta.code + '</div>' +
        note +
      '</div>' +
      '<div class="badge-wrap"><span class="badge r-' + meta.cls + '">' + lv + '</span>' + delBtn + '</div>' +
    '</div>' +
    '<div class="radar" id="radar-' + a.id + '"></div>' +
    '<div class="dims">' + chips + '</div>' +
    '<div class="footer">' +
      verify +
      '<div class="footer-actions">' +
        '<button class="btn btn-ghost btn-sm" onclick="showDefForApp(\'' + a.id + '\')">查看五维明细</button>' +
        delBtnFooter +
      '</div>' +
    '</div>' +
  '</div>';
}

function renderTable(list, c){
  c.innerHTML =
    '<table class="tbl">' +
      '<thead><tr>' +
        '<th>应用名称</th>' +
        '<th>业务场景重要性</th><th>应用规模</th><th>对客影响度</th><th>模型依赖度</th><th>模型复杂度</th>' +
        '<th>风险等级</th><th>来源</th><th>操作</th>' +
      '</tr></thead>' +
      '<tbody>' +
      list.map(function(a){
        var lv = a.official || a.computed;
        var meta = RISK_META[lv];
        function cell(l){ return '<span class="lv-cell"><span class="dot" style="background:' + LEVELS[l].color + '"></span>' + l + '</span>'; }
        var del = a.source === 'custom'
          ? '<button class="btn btn-del btn-sm" onclick="deleteApp(\'' + a.id + '\')">🗑 删除</button>'
          : '<span style="color:var(--c-text3)">—</span>';
        return '<tr class="risk-' + meta.cls + '">' +
          '<td style="font-weight:700">' + a.name + '</td>' +
          '<td>' + cell(a.dims.scenario) + '</td>' +
          '<td>' + cell(a.dims.scale) + '</td>' +
          '<td>' + cell(a.dims.impact) + '</td>' +
          '<td>' + cell(a.dims.dependency) + '</td>' +
          '<td>' + cell(a.dims.complexity) + '</td>' +
          '<td><span class="badge r-' + meta.cls + '">' + lv + '</span></td>' +
          '<td style="font-size:12px;color:var(--c-text3)">' + (a.source === 'known' ? '已知案例' : '新增') + '</td>' +
          '<td>' + del + '</td>' +
        '</tr>';
      }).join('') +
      '</tbody>' +
    '</table>';
}

async function deleteApp(id){
  var a = apps.find(function(x){ return x.id === id; });
  if (!a) return;
  if (!confirm('确认删除应用「' + a.name + '」？此操作不可撤销。')) return;
  var d = await fetchJSON('/api/apps/' + id, { method:'DELETE' });
  if (d.ok){
    apps = apps.filter(function(x){ return x.id !== id; });
    renderList();
    toast(d.message || '已删除', 'ok');
  } else {
    toast(d.error || '删除失败', 'err');
  }
}

// ======================= Radar =======================
function radarOption(a, opts){
  opts = opts || {};
  var lv = a.official || a.computed;
  var meta = RISK_META[lv];
  var values = DIMENSIONS.map(function(d){ return lvlNum(a.dims[d.key]); });
  return {
    tooltip:{},
    radar:{
      indicator: DIMENSIONS.map(function(d){ return {name:d.short, max:3.4, min:0}; }),
      shape:'polygon',
      radius: opts.big ? '68%' : '62%',
      center:['50%','54%'],
      splitNumber:3,
      axisName:{color:'#5b6680',fontSize:11},
      splitLine:{lineStyle:{color:'#e3e8f0'}},
      splitArea:{areaStyle:{color:['#fafbfd','#f4f6fb']}},
      axisLine:{lineStyle:{color:'#e3e8f0'}}
    },
    series:[{
      type:'radar',
      data:[{
        value:values, name:a.name,
        areaStyle:{color:meta.color,opacity:0.22},
        lineStyle:{color:meta.color,width:2},
        itemStyle:{color:meta.color},
        symbol:'circle', symbolSize:5,
        label:{show:true, formatter:function(p){ return 'L' + p.value; }, fontSize:10, color:'#1f2a44', fontWeight:700}
      }]
    }]
  };
}

function renderRadar(el, a){
  if (typeof echarts === 'undefined') return;
  var ch = echarts.init(el);
  ch.setOption(radarOption(a));
  radarInstances[a.id] = ch;
}

// ======================= Add View: Single Assessment =======================
var formState = {scenario:null, scale:null, impact:null, dependency:null, complexity:null};

function renderForm(){
  var c = document.getElementById('formDims');
  if (!c) return;
  c.innerHTML = DIMENSIONS.map(function(d){
    var defs = DIM_DEFS[d.key];
    var opts = defs.map(function(def){
      var cls = formState[d.key] === def.lv ? 'sel-' + def.lv.toLowerCase() : '';
      return '<label class="opt ' + cls + '" onclick="selectDim(\'' + d.key + '\',\'' + def.lv + '\')">' +
        '<input type="radio" name="' + d.key + '" value="' + def.lv + '" ' + (formState[d.key] === def.lv ? 'checked' : '') + '>' +
        '<div class="opt-lv">' + def.lv + '</div>' +
        '<div class="opt-name">' + def.name + '</div>' +
      '</label>';
    }).join('');
    return '<div class="field">' +
      '<label>' + d.name + ' <span class="req">*</span>' +
        '<button class="btn btn-ghost btn-sm" style="margin-left:8px" onclick="showDef(\'' + d.key + '\')">查看等级定义</button>' +
      '</label>' +
      '<div class="opt-group">' + opts + '</div>' +
      '<div class="sub-label">' + DIM_HINTS[d.key] + '</div>' +
    '</div>';
  }).join('');
}

function selectDim(key, lv){
  formState[key] = lv;
  renderForm();
}

async function evalNewApp(){
  var name = document.getElementById('appName').value.trim();
  var missing = DIMENSIONS.filter(function(d){ return !formState[d.key]; });
  if (missing.length){ toast('请完整选择五大风险因素等级', 'err'); return; }
  if (!name){ toast('请填写应用名称', 'err'); return; }

  var dims = Object.assign({}, formState);
  var d = await fetchJSON('/api/classify', {
    method:'POST',
    headers:{'Content-Type':'application/json'},
    body: JSON.stringify({dims:dims})
  });

  if (!d.ok){ toast(d.error || '评估失败', 'err'); return; }

  var meta = RISK_META[d.level];
  var area = document.getElementById('resultArea');
  var traceHTML = d.trace.map(function(t){
    var pass = t.cond1 && t.cond2;
    return '<div class="rt-line ' + (pass ? 'pass' : 'fail') + '">' +
      '<span class="ico">' + (pass ? '✓' : '✗') + '</span>' +
      '<div><b>' + t.rule + '</b>：' + t.d1 + '；' + t.d2 + (pass ? ' → 满足' : ' → 不满足') + '</div>' +
    '</div>';
  }).join('');

  area.innerHTML =
    '<div class="result-banner" style="background:' + meta.color + '">' +
      '<div class="rb-icon">⚖</div>' +
      '<div class="rb-body">' +
        '<div class="rl">「' + name + '」风险等级</div>' +
        '<div class="rv">' + d.level + '</div>' +
      '</div>' +
      '<button class="btn btn-ghost btn-sm" style="background:rgba(255,255,255,.2);color:#fff" onclick="saveNewApp()">保存到应用总览</button>' +
    '</div>' +
    '<div class="result-radar" id="newRadar"></div>' +
    '<div class="rule-trace">' +
      '<div class="rt-title">📋 风险分级规则判定过程</div>' +
      traceHTML +
    '</div>';

  if (typeof echarts !== 'undefined'){
    echarts.init(document.getElementById('newRadar')).setOption({
      tooltip:{},
      radar:{
        indicator: d.radar_data.indicators,
        shape:'polygon', radius:'68%', center:['50%','54%'], splitNumber:3,
        axisName:{color:'#5b6680',fontSize:11},
        splitLine:{lineStyle:{color:'#e3e8f0'}},
        splitArea:{areaStyle:{color:['#fafbfd','#f4f6fb']}},
        axisLine:{lineStyle:{color:'#e3e8f0'}}
      },
      series:[{
        type:'radar',
        data:[{
          value:d.radar_data.values, name:name,
          areaStyle:{color:meta.color,opacity:0.22},
          lineStyle:{color:meta.color,width:2},
          itemStyle:{color:meta.color},
          symbol:'circle', symbolSize:5,
          label:{show:true, formatter:function(p){ return 'L' + p.value; }, fontSize:10, color:'#1f2a44', fontWeight:700}
        }]
      }]
    });
  }

  window._pendingNew = {name:name, dims:dims, level:d.level, trace:d.trace};
}

async function saveNewApp(){
  var p = window._pendingNew;
  if (!p) return;
  var d = await fetchJSON('/api/apps', {
    method:'POST',
    headers:{'Content-Type':'application/json'},
    body: JSON.stringify({name:p.name, dims:p.dims})
  });
  if (d.ok){
    apps.push(d.app);
    toast('已保存到应用总览', 'ok');
    setTimeout(function(){ window.location.href = '/'; }, 600);
  } else {
    toast(d.error || '保存失败', 'err');
  }
}

function resetForm(){
  formState = {scenario:null, scale:null, impact:null, dependency:null, complexity:null};
  document.getElementById('appName').value = '';
  document.getElementById('resultArea').innerHTML =
    '<div class="empty-result">' +
      '<div class="empty-icon">⚖</div>' +
      '请在左侧完成五维等级选择后点击评估' +
    '</div>';
  window._pendingNew = null;
  renderForm();
}

// ======================= Add View: Batch Import =======================
var addMode = 'single';

function switchAddMode(mode){
  addMode = mode;
  document.querySelectorAll('.seg-mode button[data-mode]').forEach(function(b){
    b.classList.toggle('active', b.dataset.mode === mode);
  });
  var ms = document.getElementById('mode-single');
  var mb = document.getElementById('mode-batch');
  if (ms) ms.style.display = mode === 'single' ? '' : 'none';
  if (mb) mb.style.display = mode === 'batch' ? '' : 'none';
}

function fillBatchExample(){
  document.getElementById('batchInput').value =
    '# 应用名称,场景,规模,影响,依赖,复杂\n' +
    '智能投顾系统,L3,L2,L3,L3,L3\n' +
    '智能审批助手,L2,L3,L2,L2,L3\n' +
    '文档摘要生成,L1,L1,L1,L1,L2\n' +
    '智能风控引擎,L3,L2,L3,L3,L3\n' +
    '客服对话机器人,L2,L3,L2,L3,L2';
}

function parseBatchInput(text){
  var dimKeys = ['scenario','scale','impact','dependency','complexity'];
  var lines = text.split('\n');
  var parsedApps = [];
  var errors = [];

  lines.forEach(function(line, i){
    var trimmed = line.trim();
    if (!trimmed || trimmed.charAt(0) === '#') return;

    var parts = trimmed.split(/[,，]/).map(function(s){ return s.trim(); });
    if (parts.length < 6){
      errors.push({row: i + 1, line: trimmed, error: '字段不足（需要 6 个：名称+五维等级）'});
      return;
    }

    var name = parts[0];
    var dims = {};
    for (var j = 0; j < 5; j++){
      dims[dimKeys[j]] = (parts[j + 1] || '').toUpperCase();
    }

    var invalid = dimKeys.filter(function(k){ return ['L1','L2','L3'].indexOf(dims[k]) === -1; });
    if (invalid.length){
      errors.push({row: i + 1, name: name, error: '无效等级值: ' + invalid.map(function(k){ return dims[k]; }).join(', ')});
      return;
    }

    parsedApps.push({name:name, dims:dims});
  });

  return {apps:parsedApps, errors:errors};
}

async function batchImport(){
  var text = document.getElementById('batchInput').value;
  if (!text.trim()){
    toast('请先粘贴应用数据', 'err');
    return;
  }

  var parsed = parseBatchInput(text);
  if (parsed.apps.length === 0){
    toast('未解析到有效应用数据', 'err');
    return;
  }

  var resultEl = document.getElementById('batchResult');
  resultEl.innerHTML = '<div style="text-align:center;padding:20px;color:var(--c-text2)">⏳ 正在批量评估导入中...</div>';

  var d = await fetchJSON('/api/apps/batch', {
    method:'POST',
    headers:{'Content-Type':'application/json'},
    body: JSON.stringify({apps: parsed.apps})
  });

  renderBatchResult(d, parsed.errors);
}

function downloadTemplate(){
  window.location.href = '/api/apps/batch_template';
}

async function uploadBatchFile(){
  var fileInput = document.getElementById('batchFile');
  var file = fileInput.files && fileInput.files[0];
  if (!file){
    toast('请先选择要上传的文件', 'err');
    return;
  }

  var fname = file.name.toLowerCase();
  if (fname.indexOf('.csv') === -1 && fname.indexOf('.xlsx') === -1 && fname.indexOf('.xls') === -1){
    toast('仅支持 .csv 或 .xlsx 格式', 'err');
    return;
  }

  var resultEl = document.getElementById('batchResult');
  resultEl.innerHTML = '<div style="text-align:center;padding:20px;color:var(--c-text2)">⏳ 正在上传并解析文件 «' + file.name + '»...</div>';

  var fd = new FormData();
  fd.append('file', file);

  var d;
  try {
    var r = await fetch('/api/apps/batch_upload', { method:'POST', body: fd });
    d = await r.json();
  } catch (e){
    resultEl.innerHTML = '<div style="color:var(--c-high);padding:14px">❌ 上传失败: ' + e.message + '</div>';
    return;
  }

  renderBatchResult(d, []);
  fileInput.value = '';
}

function renderBatchResult(d, extraErrors){
  var resultEl = document.getElementById('batchResult');

  if (!d.ok){
    resultEl.innerHTML = '<div style="color:var(--c-high);padding:14px">❌ 导入失败: ' + (d.error || '未知错误') + '</div>';
    return;
  }

  (d.added || []).forEach(function(a){ apps.push(a); });

  var addedHTML = (d.added || []).map(function(a){
    var meta = RISK_META[a.computed];
    return '<tr>' +
      '<td style="font-weight:600">' + a.name + '</td>' +
      '<td><span class="badge r-' + meta.cls + '">' + a.computed + '</span></td>' +
      '<td style="font-size:12px;color:var(--c-text3)">' + a.dims.scenario + '/' + a.dims.scale + '/' + a.dims.impact + '/' + a.dims.dependency + '/' + a.dims.complexity + '</td>' +
      '<td style="font-size:12px;color:var(--c-text3)">' + a.id + '</td>' +
    '</tr>';
  }).join('');

  var allErrors = (d.errors || []).concat(extraErrors || []);
  var errorHTML = allErrors.map(function(e){
    return '<div style="font-size:12.5px;color:var(--c-high);padding:3px 0">⚠ 第' + e.row + '行' + (e.name ? '「' + e.name + '」' : '') + ': ' + e.error + '</div>';
  }).join('');

  var totalErrors = d.total_errors != null ? d.total_errors : allErrors.length;

  resultEl.innerHTML =
    '<div style="background:#fff;border-radius:12px;box-shadow:var(--shadow);padding:18px 22px">' +
      '<div style="display:flex;gap:16px;margin-bottom:14px">' +
        '<div style="background:var(--c-primary-l);border-radius:8px;padding:10px 18px;text-align:center">' +
          '<div style="font-size:24px;font-weight:800;color:var(--c-primary)">' + d.total_added + '</div>' +
          '<div style="font-size:12px;color:var(--c-text2)">成功导入</div>' +
        '</div>' +
        (totalErrors > 0 ?
          '<div style="background:#fdecea;border-radius:8px;padding:10px 18px;text-align:center">' +
            '<div style="font-size:24px;font-weight:800;color:var(--c-high)">' + totalErrors + '</div>' +
            '<div style="font-size:12px;color:var(--c-text2)">失败</div>' +
          '</div>'
        : '') +
      '</div>' +
      ((d.added || []).length > 0 ?
        '<table class="tbl" style="font-size:13px;margin-bottom:12px">' +
          '<thead><tr><th>应用名称</th><th>风险等级</th><th>五维 (场景/规模/影响/依赖/复杂)</th><th>ID</th></tr></thead>' +
          '<tbody>' + addedHTML + '</tbody>' +
        '</table>'
      : '') +
      (errorHTML ? '<div style="background:#fdecea;border-radius:8px;padding:10px 14px;margin-top:8px">' + errorHTML + '</div>' : '') +
      ((d.added || []).length > 0 ?
        '<div style="margin-top:14px;text-align:center">' +
          '<a class="btn btn-primary" href="/" style="text-decoration:none">📋 查看应用总览</a>' +
        '</div>'
      : '') +
    '</div>';

  if ((d.added || []).length > 0) toast('成功导入 ' + d.added.length + ' 个应用', 'ok');
}

// ======================= Heat View =======================
function renderHeat(){
  renderStats();
  if (typeof echarts === 'undefined') return;

  var counts = {'高风险':0,'中高风险':0,'中风险':0,'低风险':0};
  apps.forEach(function(a){
    var lv = a.official || a.computed;
    counts[lv] = (counts[lv]||0)+1;
  });

  var dcEl = document.getElementById('distChart');
  if (dcEl){
    echarts.init(dcEl).setOption({
      tooltip:{trigger:'axis'},
      grid:{left:50,right:30,top:30,bottom:40},
      xAxis:{type:'category', data:['高风险','中高风险','中风险','低风险'], axisLabel:{fontSize:12}},
      yAxis:{type:'value', name:'应用数量'},
      series:[{
        type:'bar', barWidth:'48%',
        data:[
          {value:counts['高风险'],   itemStyle:{color:'#c0392b'}},
          {value:counts['中高风险'], itemStyle:{color:'#e67e22'}},
          {value:counts['中风险'],   itemStyle:{color:'#d4a017'}},
          {value:counts['低风险'],   itemStyle:{color:'#27ae60'}}
        ],
        label:{show:true, position:'top', fontSize:13, fontWeight:700}
      }]
    });
  }

  var levels = ['高风险','中高风险','中风险','低风险'];
  var series = levels.filter(function(lv){
    return apps.some(function(a){ return (a.official||a.computed) === lv; });
  }).map(function(lv){
    var sub = apps.filter(function(a){ return (a.official||a.computed) === lv; });
    var avg = DIMENSIONS.map(function(d){
      return +(sub.reduce(function(s,a){ return s + lvlNum(a.dims[d.key]); }, 0) / sub.length).toFixed(2);
    });
    return {name:lv, value:avg, lineStyle:{color:RISK_META[lv].color}, itemStyle:{color:RISK_META[lv].color}, areaStyle:{color:RISK_META[lv].color, opacity:0.12}};
  });

  var avgEl = document.getElementById('avgRadar');
  if (avgEl){
    echarts.init(avgEl).setOption({
      tooltip:{}, legend:{bottom:0, textStyle:{fontSize:11}},
      radar:{
        indicator:DIMENSIONS.map(function(d){ return {name:d.short, max:3.2}; }),
        radius:'62%', center:['50%','46%'],
        axisName:{color:'#5b6680',fontSize:11},
        splitLine:{lineStyle:{color:'#e3e8f0'}},
        splitArea:{areaStyle:{color:['#fafbfd','#f4f6fb']}}
      },
      series:[{type:'radar', data:series}]
    });
  }

  var order = ['高风险','中高风险','中风险','低风险'];
  var grouped = {};
  order.forEach(function(lv){ grouped[lv] = apps.filter(function(a){ return (a.official||a.computed) === lv; }); });
  var html = '<thead><tr><th>应用名称</th>';
  DIMENSIONS.forEach(function(d){ html += '<th>' + d.short + '</th>'; });
  html += '<th>风险等级</th></tr></thead><tbody>';
  order.forEach(function(lv){
    if (grouped[lv].length === 0) return;
    var meta = RISK_META[lv];
    html += '<tr class="group-head"><td colspan="7">' + meta.code + ' · ' + lv + '（' + grouped[lv].length + '个应用）</td></tr>';
    grouped[lv].forEach(function(a){
      html += '<tr>';
      html += '<td class="app-name">' + a.name + (a.source === 'custom' ? ' <span style="color:var(--c-primary);font-size:10px">[新增]</span>' : '') + '</td>';
      DIMENSIONS.forEach(function(d){
        var l = a.dims[d.key];
        html += '<td><div class="heat-cell hc-' + l.toLowerCase() + '"><span class="lvl">' + l + '</span></div></td>';
      });
      html += '<td class="risk-cell"><div class="heat-cell" style="background:' + meta.color + ';color:#fff"><span class="lvl">' + meta.code + '</span></div></td>';
      html += '</tr>';
    });
  });
  html += '</tbody>';
  var htEl = document.getElementById('heatTable');
  if (htEl) htEl.innerHTML = html;
}

// ======================= Control View =======================
var ctrlActive = '高风险';

function renderControl(){
  var order = ['高风险','中高风险','中风险','低风险'];
  var counts = {};
  order.forEach(function(lv){
    counts[lv] = apps.filter(function(a){ return (a.official||a.computed) === lv; }).length;
  });
  var tabsEl = document.getElementById('ctrlTabs');
  if (tabsEl){
    tabsEl.innerHTML = order.map(function(lv){
      var meta = RISK_META[lv];
      return '<div class="ctrl-tab t-' + meta.cls + (ctrlActive === lv ? ' active' : '') + '" onclick="setCtrl(\'' + lv + '\')">' + lv + ' <span class="cnt">' + counts[lv] + '</span></div>';
    }).join('');
  }
  renderCtrlBody();
}

function setCtrl(lv){
  ctrlActive = lv;
  renderControl();
}

function renderCtrlBody(){
  fetch('/api/control_matrix').then(function(r){ return r.json(); }).then(function(d){
    var m = d.control_matrix[ctrlActive];
    var preHTML = m.pre.map(function(t, i){
      return '<div class="ctrl-item"><span class="ci-num">' + (i+1) + '</span><span class="ci-txt">' + t + '</span></div>';
    }).join('');
    var postHTML = m.post.map(function(t, i){
      return '<div class="ctrl-item"><span class="ci-num">' + (i+1) + '</span><span class="ci-txt">' + t + '</span></div>';
    }).join('');
    document.getElementById('ctrlBody').innerHTML =
      '<div class="ctrl-body">' +
        '<div class="ctrl-card">' +
          '<div class="ch" style="background:' + m.color + '">🛡 上线前要求</div>' +
          '<div class="cb">' + preHTML + '</div>' +
        '</div>' +
        '<div class="ctrl-card">' +
          '<div class="ch" style="background:' + m.color + '">📈 上线后要求</div>' +
          '<div class="cb">' + postHTML + '</div>' +
        '</div>' +
      '</div>';
    var related = apps.filter(function(a){ return (a.official||a.computed) === ctrlActive; });
    document.getElementById('ctrlRelated').innerHTML =
      '<h4>系统内关联应用（' + ctrlActive + '，共' + related.length + '个）</h4>' +
      '<div class="related-list">' +
        (related.length > 0
          ? related.map(function(a){
              return '<span class="related-chip">' + a.name + (a.source === 'custom' ? ' · 新增' : '') + '</span>';
            }).join('')
          : '<span style="color:var(--c-text3);font-size:13px">暂无关联应用</span>'
        ) +
      '</div>';
  });
}

// ======================= Modal =======================
function showDef(key){
  var d = DIMENSIONS.find(function(x){ return x.key === key; });
  var defs = DIM_DEFS[key];
  document.getElementById('defTitle').textContent = '维度定义：' + d.name;
  document.getElementById('defBody').innerHTML =
    '<p style="margin-bottom:12px">' + DIM_HINTS[key] + '</p>' +
    '<table class="dim-def-table">' +
      '<thead><tr><th>等级</th><th>名称</th><th>定义</th></tr></thead>' +
      '<tbody>' + defs.map(function(df){
        return '<tr>' +
          '<td><span class="lv-cell"><span class="dot" style="background:' + LEVELS[df.lv].color + '"></span>' + df.lv + '</span></td>' +
          '<td>' + df.name + '</td><td>' + df.desc + '</td>' +
        '</tr>';
      }).join('') + '</tbody>' +
    '</table>';
  document.getElementById('defModal').classList.add('show');
}

function showDefForApp(id){
  var a = apps.find(function(x){ return x.id === id; });
  if (!a) return;
  var lv = a.official || a.computed;
  var meta = RISK_META[lv];
  document.getElementById('defTitle').textContent = '五维评估明细：' + a.name;
  var html = '<p>风险等级：<span class="badge r-' + meta.cls + '">' + lv + '</span> ' + (a.source === 'known' ? '<span class="badge official">已知案例</span>' : '') + '</p>';
  html += '<table class="dim-def-table"><thead><tr><th>风险因素</th><th>等级</th><th>等级名称</th><th>定义</th></tr></thead><tbody>';
  DIMENSIONS.forEach(function(d){
    var l = a.dims[d.key];
    var def = DIM_DEFS[d.key].find(function(x){ return x.lv === l; });
    html += '<tr>' +
      '<td>' + d.name + '</td>' +
      '<td><span class="lv-cell"><span class="dot" style="background:' + LEVELS[l].color + '"></span>' + l + '</span></td>' +
      '<td>' + (def ? def.name : '') + '</td><td>' + (def ? def.desc : '') + '</td>' +
    '</tr>';
  });
  html += '</tbody></table>';
  if (a.trace){
    html += '<div class="rule-trace" style="margin-top:14px"><div class="rt-title">📋 风险分级规则判定过程</div>';
    a.trace.forEach(function(t){
      var pass = t.cond1 && t.cond2;
      html += '<div class="rt-line ' + (pass ? 'pass' : 'fail') + '"><span class="ico">' + (pass ? '✓' : '✗') + '</span><div><b>' + t.rule + '</b>：' + t.d1 + '；' + t.d2 + '</div></div>';
    });
    html += '</div>';
  }
  document.getElementById('defBody').innerHTML = html;
  document.getElementById('defModal').classList.add('show');
}

function closeModal(){
  document.getElementById('defModal').classList.remove('show');
}

// ======================= Boot =======================
document.addEventListener('DOMContentLoaded', initPage);
