/* AI 原生对公信贷系统 Demo —— 前端交互逻辑 */
(function () {
  "use strict";

  var POLL_INTERVAL = 800;
  var RISK_LABELS = {
    low: "低风险",
    medium: "中风险",
    high: "高风险",
  };

  var els = {
    healthPill: document.getElementById("health-pill"),
    form: document.getElementById("apply-form"),
    company: document.getElementById("company"),
    amount: document.getElementById("amount"),
    purpose: document.getElementById("purpose"),
    term: document.getElementById("term"),
    submitBtn: document.getElementById("submit-btn"),

    progressCard: document.getElementById("progress-card"),
    progressFill: document.getElementById("progress-fill"),
    progressStage: document.getElementById("progress-stage"),
    progressPercent: document.getElementById("progress-percent"),
    progressMsg: document.getElementById("progress-msg"),

    flowCard: document.getElementById("flow-card"),
    flowHint: document.getElementById("flow-hint"),
    flowBoard: document.getElementById("flow-board"),
    errorCard: document.getElementById("error-card"),
    errorText: document.getElementById("error-text"),

    reportFrame: document.getElementById("report-frame"),
    letterView: document.getElementById("letter-view"),
    simView: document.getElementById("sim-view"),
    calcView: document.getElementById("calc-view"),
    logicView: document.getElementById("logic-view"),
    emptyView: document.getElementById("empty-view"),
    managerRefreshBtn: document.getElementById("manager-refresh-btn"),
    managerJobList: document.getElementById("manager-job-list"),
    managerEmpty: document.getElementById("manager-empty"),

    viewManager: document.getElementById("view-manager"),
    viewRisk: document.getElementById("view-risk"),
    viewFinance: document.getElementById("view-finance"),
    viewMonitor: document.getElementById("view-monitor"),

    riskRefreshBtn: document.getElementById("risk-refresh-btn"),
    riskTaskList: document.getElementById("risk-task-list"),
    riskEmpty: document.getElementById("risk-empty"),
    riskDetail: document.getElementById("risk-detail"),

    financeRefreshBtn: document.getElementById("finance-refresh-btn"),
    financeTaskList: document.getElementById("finance-task-list"),
    financeEmpty: document.getElementById("finance-empty"),
    financeDetail: document.getElementById("finance-detail"),

    monitorRefreshBtn: document.getElementById("monitor-refresh-btn"),
    monitorJobList: document.getElementById("monitor-job-list"),
    monitorEmpty: document.getElementById("monitor-empty"),
    monitorDetail: document.getElementById("monitor-detail"),
  };

  var currentJobId = null;
  var pollTimer = null;
  var lastLetter = "";
  var lastState = null;

  var selectedReviewJobId = null;
  var selectedMonitorJobId = null;
  var selectedFinanceJobId = null;
  var monitorState = null;

  var DECISION_LABELS = {
    approved: "审批通过",
    approved_with_condition: "附条件通过",
    rejected: "审批拒绝",
    manual: "待人工决策",
  };

  var STATUS_LABELS = {
    done: "已完成",
    pending_risk_review: "待风控审批",
    pending_finance_review: "待财务核验",
    error: "异常",
  };

  var ROLE_LABELS = {
    host: "主持人",
    participant: "参与者",
  };

  var INTENT_LABELS = {
    ask: "请求",
    reply: "回复",
    record: "记录",
    submit_summary: "汇总",
  };

  // 全链路预期智能体顺序（与后端事件溯源中的 18 个节点逐一对应，用于拓扑图灰显未出现环节）
  var FULL_CHAIN = [
    "元调度智能体",
    "进件核验智能体",
    "尽调编队·工商采集",
    "尽调编队·财报解析",
    "尽调编队·风险穿透",
    "尽调编队·报告生成",
    "押品管理智能体",
    "风控编队·信用评分",
    "风控编队·反欺诈",
    "风控编队·合规审查",
    "风控编队·评审意见",
    "财务核验智能体",
    "财务工作台·转移定价",
    "财务工作台·流动性风险",
    "风控审批岗",
    "财务放款岗",
    "放款核准智能体",
    "合规审计智能体",
  ];

  function setHealth(status, text) {
    els.healthPill.textContent = text;
    els.healthPill.className = "status-pill " + status;
  }

  function show(el, visible) {
    el.hidden = !visible;
  }

  function resetViews() {
    show(els.reportFrame, false);
    show(els.letterView, false);
    show(els.simView, false);
    show(els.calcView, false);
    show(els.logicView, false);
    show(els.emptyView, true);
    show(els.flowCard, false);
    show(els.errorCard, false);
  }

  function loadCompanies() {
    fetch("/api/companies")
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "加载企业失败"); }
        els.company.innerHTML = "";
        data.companies.forEach(function (c) {
          var opt = document.createElement("option");
          opt.value = c.name;
          opt.textContent = c.name + "（" + c.industry + " · " + RISK_LABELS[c.risk_level] + "）";
          els.company.appendChild(opt);
        });
      })
      .catch(function (err) {
        setHealth("err", "服务异常");
        els.company.innerHTML = "<option value=''>企业加载失败</option>";
        console.error(err);
      });
  }

  function checkHealth() {
    fetch("/api/health")
      .then(function (r) { return r.json(); })
      .then(function (data) {
        setHealth(data.success ? "ok" : "err", data.success ? "服务正常" : "服务异常");
      })
      .catch(function () { setHealth("err", "服务未连接"); });
  }

  function updateProgress(data) {
    show(els.progressCard, true);
    var percent = Math.max(0, Math.min(100, data.percent || 0));
    els.progressFill.style.width = percent + "%";
    els.progressPercent.textContent = percent + "%";
    els.progressStage.textContent = data.stage || "";
    els.progressMsg.textContent = data.message || "";
  }

  var FLOW_STEPS = [
    { label: "进件受理", role: "客户经理", focus: "材料完整性与申请要素核验", stages: ["进件核验"] },
    { label: "贷前尽调", role: "客户经理", focus: "工商、财报、司法舆情穿透", stages: ["贷前尽调"] },
    { label: "风险评审", role: "风控审批岗", focus: "信用评分、反欺诈、合规红线与押品缓释", stages: ["风险审核", "押品管理"] },
    { label: "风控审批", role: "风控审批岗", focus: "结合评分与红线作出审批决策", stages: ["待风控审批"] },
    { label: "财务核算", role: "财务岗", focus: "转移定价与放款流动性评估", stages: ["财务审核", "财务工作台"] },
    { label: "放款出报告", role: "财务放款岗", focus: "放款核验并出具审批报告", stages: ["待财务核验", "放款核准"] },
  ];

  function flowCurrentIndex(status, stage) {
    if (status === "done") { return FLOW_STEPS.length; }
    if (status === "pending_risk_review") { return 3; }
    if (status === "pending_finance_review") { return 5; }
    for (var i = 0; i < FLOW_STEPS.length; i++) {
      if (FLOW_STEPS[i].stages.indexOf(stage) >= 0) { return i; }
    }
    return 0;
  }

  function renderFlowBoard(data) {
    var status = data.status;
    var stage = data.stage || "";
    var cur = flowCurrentIndex(status, stage);

    var items = FLOW_STEPS.map(function (s, i) {
      var state;
      if (status === "done") { state = "done"; }
      else if (i < cur) { state = "done"; }
      else if (i === cur) { state = "current"; }
      else { state = "pending"; }
      return '<li class="flow-step ' + state + '">' +
        '<span class="flow-dot"></span>' +
        '<span class="flow-label">' + esc(s.label) + '</span>' +
        '<span class="flow-role">' + esc(s.role) + '</span>' +
        '<span class="flow-focus">' + esc(s.focus) + '</span>' +
        '</li>';
    }).join("");

    els.flowBoard.innerHTML = items;
    show(els.flowCard, true);

    if (status === "pending_risk_review") {
      els.flowHint.textContent = "已完成贷前尽调与风控评审，等待风控审批岗作出审批决策，请切换至「风控审批工作台」处理。";
    } else if (status === "pending_finance_review") {
      els.flowHint.textContent = "风控审批已通过、财务核算已完成，等待财务放款岗作出放款决策，请切换至「财务工作台」处理。";
    } else if (status === "done") {
      els.flowHint.textContent = "三岗流转完成，审批报告已生成。";
    } else {
      els.flowHint.textContent = data.message || "该笔申请按「客户经理 → 风控审批 → 财务放款」三岗流转，报告在流程最后生成。";
    }
  }

  function showResult(data) {
    stopPolling();
    show(els.flowCard, false);
    show(els.emptyView, false);
    if (data && data.success && data.result) {
      lastLetter = data.result.letter || "";
      lastState = (data.result.state) || null;
      els.reportFrame.srcdoc = data.result.html || "";
      els.letterView.textContent = lastLetter;
      if (lastState) {
        els.simView.innerHTML = renderSimData(lastState);
        els.calcView.innerHTML = renderCalcProcess(lastState);
        els.logicView.innerHTML = renderLogicProcess(lastState);
      }
      show(els.reportFrame, true);
      setActiveTab("report");
    } else {
      showError((data && data.error) || "未获取到结果");
    }
  }

  function showError(msg) {
    stopPolling();
    show(els.errorCard, true);
    els.errorText.textContent = msg;
  }

  function fetchResult() {
    fetch("/api/result/" + currentJobId)
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (data.success) {
          showResult(data);
        } else if (data.status === "pending_risk_review" || data.status === "pending_finance_review") {
          // 尚未完成，等待对应岗位决策后继续
        } else {
          showError(data.error || "结果获取失败");
        }
      })
      .catch(function (err) { showError("结果获取失败：" + err.message); });
  }

  function pollProgress() {
    fetch("/api/progress/" + currentJobId)
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "查询进度失败"); }
        updateProgress(data);
        if (data.status === "pending_risk_review" || data.status === "pending_finance_review") {
          stopPolling();
          renderFlowBoard(data);
        } else if (data.status === "done") {
          fetchResult();
        } else if (data.status === "error") {
          showError(data.error || "处理失败");
        } else {
          renderFlowBoard(data);
        }
      })
      .catch(function (err) { showError("进度查询失败：" + err.message); });
  }

  function startPolling() {
    if (pollTimer) { clearInterval(pollTimer); }
    pollTimer = setInterval(pollProgress, POLL_INTERVAL);
  }

  function stopPolling() {
    if (pollTimer) {
      clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  function setActiveTab(tab) {
    document.querySelectorAll(".tab").forEach(function (t) {
      t.classList.toggle("active", t.dataset.tab === tab);
    });
    show(els.reportFrame, tab === "report");
    show(els.letterView, tab === "letter");
    show(els.simView, tab === "sim");
    show(els.calcView, tab === "calc");
    show(els.logicView, tab === "logic");
    if (tab === "letter") { els.letterView.textContent = lastLetter; }
  }

  els.form.addEventListener("submit", function (ev) {
    ev.preventDefault();
    var company = els.company.value;
    var amount = els.amount.value;
    var purpose = els.purpose.value;
    var term = els.term.value;
    if (!company || !amount || !purpose) {
      showError("请完整填写企业、贷款金额和贷款用途");
      return;
    }

    resetViews();
    els.submitBtn.disabled = true;
    currentJobId = null;

    fetch("/api/apply", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        company_name: company,
        loan_amount: parseFloat(amount),
        loan_purpose: purpose,
        loan_term_months: parseInt(term, 10) || 12,
      }),
    })
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "发起申请失败"); }
        currentJobId = data.job_id;
        pollProgress();
        startPolling();
      })
      .catch(function (err) { showError(err.message); })
      .finally(function () { els.submitBtn.disabled = false; });
  });

  document.querySelectorAll(".tab").forEach(function (t) {
    t.addEventListener("click", function () { setActiveTab(t.dataset.tab); });
  });

  

  // ---------------------------------------------------------------------------
  // 角色切换
  // ---------------------------------------------------------------------------
  function switchRole(role) {
    document.querySelectorAll(".role-btn").forEach(function (b) {
      b.classList.toggle("active", b.dataset.role === role);
    });
    show(els.viewManager, role === "manager");
    show(els.viewRisk, role === "risk");
    show(els.viewFinance, role === "finance");
    show(els.viewMonitor, role === "monitor");
    if (role === "manager") { loadManagerJobs(); }
    if (role === "risk") { loadReviewTasks(); }
    if (role === "finance") { loadFinanceTasks(); }
    if (role === "monitor") { loadJobs(); }
  }

  // ---------------------------------------------------------------------------
  // 通用渲染辅助
  // ---------------------------------------------------------------------------
  function esc(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  // 与后端 report.py 的 markdown_to_html 保持一致
  function markdownToHtml(text) {
    if (!text) { return ""; }
    var out = [];
    String(text).split("\n").forEach(function (line) {
      if (line.indexOf("### ") === 0) {
        out.push("<h3>" + esc(line.slice(4)) + "</h3>");
      } else if (line.indexOf("## ") === 0) {
        out.push("<h2>" + esc(line.slice(3)) + "</h2>");
      } else if (line.indexOf("# ") === 0) {
        out.push("<h1>" + esc(line.slice(2)) + "</h1>");
      } else if (line.replace(/^\s+/, "").indexOf("- ") === 0) {
        var t = line.replace(/^\s+/, "");
        out.push("<li>" + esc(t.slice(2)) + "</li>");
      } else {
        out.push(esc(line).replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>"));
      }
    });
    return out.join("<br>");
  }

  function textToHtml(s) {
    if (s == null) { return "无"; }
    return esc(s).replace(/\n/g, "<br>");
  }

  function riskBadge(level) {
    var map = {
      low: ["低风险", "low"],
      medium: ["中风险", "medium"],
      high: ["高风险", "high"],
    };
    var m = map[level] || ["未知", "unknown"];
    return '<span class="risk-badge ' + m[1] + '">' + m[0] + "</span>";
  }

  function statusBadge(status) {
    if (status === "done") { return '<span class="status-badge done">已完成</span>'; }
    if (status === "pending_risk_review") { return '<span class="status-badge review">待风控审批</span>'; }
    if (status === "pending_finance_review") { return '<span class="status-badge review">待财务核验</span>'; }
    if (status === "error") { return '<span class="status-badge error">异常</span>'; }
    return '<span class="status-badge running">运行中</span>';
  }

  function riskRank(level) {
    if (level === "high") { return 0; }
    if (level === "medium") { return 1; }
    if (level === "low") { return 2; }
    return 3;
  }

  function kv(label, valueHtml) {
    return '<div class="kv-item"><span class="kv-label">' + esc(label) +
      '</span><span class="kv-value">' + valueHtml + "</span></div>";
  }

  function collapsible(title, bodyHtml) {
    return '<details class="collapsible"><summary>' + esc(title) +
      '</summary><div class="md-body">' + (bodyHtml || "无") + "</div></details>";
  }

  // ---------------------------------------------------------------------------
  // 客户经理工作台 · 我的申请与业务流转
  // ---------------------------------------------------------------------------
  function loadManagerJobs() {
    fetch("/api/jobs")
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "加载申请失败"); }
        renderManagerJobs(data.jobs || []);
      })
      .catch(function (err) {
        console.error(err);
        renderManagerJobs([]);
      });
  }

  function renderManagerJobs(jobs) {
    els.managerJobList.innerHTML = "";
    els.managerEmpty.hidden = jobs.length > 0;
    jobs.sort(function (a, b) { return String(b.id).localeCompare(String(a.id)); });
    jobs.forEach(function (j) {
      var li = document.createElement("li");
      li.className = "task-item";
      li.dataset.id = j.id;
      li.innerHTML =
        '<div class="task-item-title"><span class="task-name">' + esc(j.company_name) + "</span>" +
        statusBadge(j.status) + "</div>" +
        '<div class="task-item-meta">' + esc(j.stage || "") + " · " +
        (j.loan_amount != null ? j.loan_amount : "—") + " 万元</div>";
      li.addEventListener("click", function () { selectManagerJob(j.id); });
      els.managerJobList.appendChild(li);
    });
  }

  function selectManagerJob(jobId) {
    els.managerJobList.querySelectorAll(".task-item").forEach(function (item) {
      item.classList.toggle("active", item.dataset.id === jobId);
    });
    fetch("/api/progress/" + jobId)
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "加载流转状态失败"); }
        updateProgress(data);
        if (data.status === "done") {
          currentJobId = jobId;
          fetchResult();
        } else {
          renderFlowBoard(data);
        }
      })
      .catch(function (err) {
        show(els.flowCard, true);
        els.flowHint.textContent = err.message;
        els.flowBoard.innerHTML = "";
      });
  }

  // ---------------------------------------------------------------------------
  // 风控审批工作台
  // ---------------------------------------------------------------------------
  function loadReviewTasks() {
    fetch("/api/review-tasks")
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "加载待办失败"); }
        renderReviewTasks(data.tasks || []);
      })
      .catch(function (err) {
        console.error(err);
        renderReviewTasks([]);
      });
  }

  function renderReviewTasks(tasks) {
    els.riskTaskList.innerHTML = "";
    els.riskEmpty.hidden = tasks.length > 0;
    tasks.sort(function (a, b) { return riskRank(a.risk_level) - riskRank(b.risk_level); });
    tasks.forEach(function (t) {
      var li = document.createElement("li");
      li.className = "task-item";
      li.dataset.id = t.id;
      li.innerHTML =
        '<div class="task-item-title"><span class="task-name">' + esc(t.company_name) + "</span>" +
        riskBadge(t.risk_level) + "</div>" +
        '<div class="task-item-meta">申请 ' + (t.loan_amount != null ? t.loan_amount : "—") +
        " 万元 · 信用评分 " + (t.score != null ? t.score : "—") + " 分</div>";
      li.addEventListener("click", function () { selectReviewTask(t.id); });
      els.riskTaskList.appendChild(li);
    });
  }

  function selectReviewTask(jobId) {
    selectedReviewJobId = jobId;
    els.riskTaskList.querySelectorAll(".task-item").forEach(function (item) {
      item.classList.toggle("active", item.dataset.id === jobId);
    });
    fetch("/api/state/" + jobId)
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success || !data.state) { throw new Error((data && data.error) || "加载详情失败"); }
        renderRiskDetail(data.state);
      })
      .catch(function (err) {
        els.riskDetail.innerHTML = '<div class="detail-empty"><p>' + esc(err.message) + "</p></div>";
      });
  }

  var SCORE_DIMS = [
    ["qualification", "主体资质", 20],
    ["financial", "财务健康", 30],
    ["credit_judicial", "信用司法", 25],
    ["anti_fraud", "反欺诈", 15],
    ["compliance", "合规投向", 10],
  ];

  function scoreBreakdownRows(scoreObj) {
    var b = (scoreObj && scoreObj.breakdown) || {};
    return SCORE_DIMS.map(function (d) {
      return "<tr><td>" + d[1] + "（满分 " + d[2] + "）</td><td>" +
        (b[d[0]] != null ? b[d[0]] : "—") + "</td></tr>";
    }).join("");
  }

  function vetoListHtml(veto) {
    if (!veto || !veto.length) { return ""; }
    var items = veto.map(function (v) {
      return "<li><strong>" + esc(v.rule) + "</strong>：" + esc(v.detail) + "</li>";
    }).join("");
    return '<section class="card veto"><h2>一票否决项</h2><ul class="veto-list">' + items + "</ul></section>";
  }

  // ---------------------------------------------------------------------------
  // 抵质押物风险管理 UI 组件
  // ---------------------------------------------------------------------------
  function money(v) {
    if (v == null || isNaN(v)) { return "—"; }
    return Number(v).toLocaleString("zh-CN", { maximumFractionDigits: 1 });
  }

  // 模型测算建议额度口径：命中一票否决/红线时不适用，仅保留模型值供追溯
  function suggestedAmountText(scoreObj) {
    if (scoreObj.suggested_amount_applicable === false) {
      var model = scoreObj.suggested_amount_model;
      return "不适用（命中一票否决/合规红线）" +
        (model != null ? "（模型测算参考 " + money(model) + " 万元）" : "");
    }
    if (scoreObj.suggested_amount == null) { return "—"; }
    return money(scoreObj.suggested_amount) + " 万元（模型测算）";
  }

  function collateralLevelBadge(level) {
    var map = {
      "充足": ["充足", "ample"],
      "一般": ["一般", "adequate"],
      "不足": ["不足", "insufficient"],
      "禁入": ["禁入", "prohibited"],
    };
    var m = map[level] || ["未知", "unknown"];
    return '<span class="collateral-level ' + m[1] + '">' + m[0] + "</span>";
  }

  function collateralItemRows(items) {
    if (!items || !items.length) {
      return '<p class="hint">借款企业未提供抵质押物，无合格缓释。</p>';
    }
    var rows = items.map(function (it) {
      var eligBadge;
      if (it.prohibited) { eligBadge = '<span class="elig-bad">禁入</span>'; }
      else if (it.eligible) { eligBadge = '<span class="elig-ok">合格</span>'; }
      else { eligBadge = '<span class="elig-bad">不合格</span>'; }

      var owBadge = it.ownership_verified
        ? '<span class="elig-ok">已核验</span>'
        : '<span class="elig-bad">未核验</span>';

      return "<tr>" +
        "<td>" + esc(it.type) +
          (it.description ? '<div class="coll-desc">' + esc(it.description) + "</div>" : "") + "</td>" +
        "<td>" + (it.declared_value != null ? money(it.declared_value) : "—") + "</td>" +
        "<td>" + esc(it.registration_status || "未登记") + "</td>" +
        "<td>" + owBadge + "</td>" +
        "<td>" + (it.haircut != null ? pct(it.haircut) : "—") + "</td>" +
        "<td>" + (it.ltv_cap != null ? pct(it.ltv_cap) : "—") + "</td>" +
        "<td><strong>" + (it.appraised_value != null ? money(it.appraised_value) : "—") + "</strong></td>" +
        "<td>" + eligBadge + "</td>" +
        "</tr>";
    }).join("");

    return '<div class="collateral-table-wrap"><table class="score-table collateral-table">' +
      "<thead><tr><th>押品类型</th><th>申报价值(万元)</th><th>登记状态</th><th>权属核验</th>" +
      "<th>估值折扣</th><th>抵押率上限</th><th>可采信估值(万元)</th><th>准入结论</th></tr></thead>" +
      "<tbody>" + rows + "</tbody></table></div>";
  }

  function renderCollateralCard(coll) {
    if (!coll) { return ""; }
    var a = coll.assessment || {};
    if (!a.level) { return ""; }

    var flagsHtml = "";
    if (a.flags && a.flags.length) {
      flagsHtml = '<div class="coll-flags"><ul class="veto-list">' +
        a.flags.map(function (f) { return "<li>" + esc(f) + "</li>"; }).join("") +
        "</ul></div>";
    }

    var prohibitedNote = "";
    if (a.prohibited_hits && a.prohibited_hits.length) {
      prohibitedNote = '<p class="hint" style="margin:6px 0 0">禁入押品：' +
        a.prohibited_hits.map(esc).join("、") + "，已自动剔除，不作为合格缓释。</p>";
    }

    var html = '<section class="card collateral-card"><h2>抵质押物风险管理</h2>';
    html += '<div class="collateral-head">' + collateralLevelBadge(a.level) +
      '<span class="collateral-conclusion">' + esc(a.conclusion || "") + "</span></div>";
    html += '<div class="summary-grid" style="margin-top:8px;">';
    html += kv("押品数量", (a.total_count != null ? a.total_count : "—") +
      " 笔（已登记 " + (a.registered_count != null ? a.registered_count : "—") + " 笔）");
    html += kv("合格押品估值", money(a.eligible_value) + " 万元");
    html += kv("抵质押覆盖率", "<strong>" + pct(a.coverage_ratio) + "</strong>");
    html += kv("综合抵押率", "<strong>" + pct(a.ltv) + "</strong>");
    html += kv("预计处置回收", money(a.estimated_recovery) + " 万元");
    html += kv("贷款金额", money(a.loan_amount) + " 万元");
    html += "</div>";
    html += prohibitedNote + flagsHtml;
    html += collateralItemRows(a.items);
    if (coll.opinion) {
      html += collapsible("押品管理意见", markdownToHtml(coll.opinion));
    }
    html += "</section>";
    return html;
  }

  function renderRiskDetail(state) {
    var r = state.result || {};
    var risk = r.risk || {};
    var scoreObj = risk.score_obj || {};
    var compliance = risk.compliance || {};
    var redLines = compliance.red_lines || [];
    var veto = compliance.veto || [];
    var fraudFlags = risk.fraud_flags || [];
    var dd = r.due_diligence || {};
    var finance = r.finance || {};

    var redText = redLines.length ? redLines.map(esc).join("、") : "无";
    var fraudText = fraudFlags.length ? fraudFlags.map(esc).join("、") : "无";

    var html = "";
    html += '<section class="card"><h2>风险全景摘要</h2><div class="summary-grid">';
    html += kv("业务风险等级", riskBadge(state.risk_level));
    html += kv("评分卡等级", scoreObj.model && scoreObj.model.risk_level ? esc(scoreObj.model.risk_level) : "—");
    html += kv("信用评分", (scoreObj.score != null ? scoreObj.score : "—") + " 分");
    html += kv("模型测算建议额度", suggestedAmountText(scoreObj));
    html += kv("合规红线", redText);
    html += kv("反欺诈特征", fraudText);
    html += "</div>" +
      (scoreObj.suggested_amount_note
        ? '<p class="hint">' + esc(scoreObj.suggested_amount_note) + "</p>"
        : "") +
      "</section>";

    html += '<section class="card"><h2>五维评分明细</h2><table class="score-table">' +
      "<thead><tr><th>维度</th><th>得分</th></tr></thead><tbody>" +
      scoreBreakdownRows(scoreObj) + "</tbody></table></section>";

    html += vetoListHtml(veto);

    html += renderCollateralCard(r.collateral);

    html += '<section class="card"><h2>决策依据</h2>';
    html += collapsible("尽调报告", markdownToHtml(dd.report));
    html += collapsible("风控评审意见", markdownToHtml(risk.opinion));
    html += collapsible("财务审核意见", textToHtml(finance.conclusion));
    html += "</section>";

    html += '<section class="card"><div class="btn-group decision-actions">';
    html += '<button class="btn success decision-btn" data-decision="approved">审批通过</button>';
    html += '<button class="btn warn decision-btn" data-decision="approved_with_condition">附条件通过</button>';
    html += '<button class="btn danger decision-btn" data-decision="rejected">审批拒绝</button>';
    html += "</div></section>";

    els.riskDetail.innerHTML = html;
    bindDecisionButtons();
  }

  function bindDecisionButtons() {
    els.riskDetail.querySelectorAll(".decision-btn").forEach(function (btn) {
      btn.addEventListener("click", function () {
        if (!selectedReviewJobId) { return; }
        var jobId = selectedReviewJobId;
        var decision = btn.dataset.decision;
        btn.disabled = true;
        fetch("/api/review/" + jobId, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ decision: decision }),
        })
          .then(function (r) { return r.json(); })
          .then(function (data) {
            if (!data.success) { throw new Error(data.error || "审批提交失败"); }
            selectedReviewJobId = null;
            els.riskDetail.innerHTML = '<div class="detail-empty"><p>已提交风控审批决策：通过将流转至财务放款岗，拒绝则流程结束。</p></div>';
            loadReviewTasks();
          })
          .catch(function (err) {
            els.riskDetail.innerHTML = '<div class="detail-empty"><p>' + esc(err.message) + "</p></div>";
          })
          .finally(function () { btn.disabled = false; });
      });
    });
  }

  // ---------------------------------------------------------------------------
  // 财务工作台（转移定价与流动性风险）
  // ---------------------------------------------------------------------------
  function pct(x) {
    if (x == null || isNaN(x)) { return "—"; }
    return (x * 100).toFixed(2) + "%";
  }

  function liquidityBadge(level) {
    var map = {
      "充足": ["充足", "low"],
      "关注": ["关注", "medium"],
      "一般": ["一般", "medium"],
      "紧张": ["紧张", "high"],
    };
    var m = map[level] || ["未知", "unknown"];
    return '<span class="risk-badge ' + m[1] + '">' + m[0] + "</span>";
  }

  // 流动性风险仪表盘：四档色带 + 当前评分指针
  function liquidityGauge(liquidity) {
    var score = liquidity.score != null ? liquidity.score : 0;
    var pos = Math.max(0, Math.min(100, score));
    var zones = [
      { cls: "tight", w: 55 },
      { cls: "watch", w: 15 },
      { cls: "attention", w: 15 },
      { cls: "ample", w: 15 },
    ];
    var segs = zones.map(function (z) {
      return '<div class="liquidity-zone ' + z.cls + '" data-drill="liq" data-drill-key="' + z.cls + '" style="width:' + z.w + '%"></div>';
    }).join("");
    var ticks = [0, 55, 70, 85, 100].map(function (t) {
      return '<span class="liquidity-tick" style="left:' + t + '%">' + t + "</span>";
    }).join("");
    var legend =
      '<div class="fin-legend">' +
      '<span class="fin-legend-item"><i class="fin-swatch" style="background:#ef5350"></i>紧张 &lt;55</span>' +
      '<span class="fin-legend-item"><i class="fin-swatch" style="background:#ffb74d"></i>一般 55–69</span>' +
      '<span class="fin-legend-item"><i class="fin-swatch" style="background:#ffee58"></i>关注 70–84</span>' +
      '<span class="fin-legend-item"><i class="fin-swatch" style="background:#66bb6a"></i>充足 ≥85</span>' +
      "</div>";
    return (
      '<div class="liquidity-gauge">' +
        '<div class="liquidity-track">' + segs +
          '<span class="liquidity-marker" style="left:' + pos + '%"></span>' +
        "</div>" +
        '<div class="liquidity-ticks">' + ticks + "</div>" +
        legend +
      "</div>" +
      '<div class="drill-panel" data-drill-panel="liq" hidden></div>'
    );
  }

  // 转移定价成本堆叠条形图：6 项成本 + 目标净利差 = 建议客户利率
  var FTP_COLORS = ["#90caf9", "#a5d6a7", "#ce93d8", "#ef9a9a", "#ffb74d", "#80cbc4", "#b0bec5"];

  function ftpBar(pricing) {
    var comps = pricing.cost_components || {};
    var keys = ["funding", "operating", "capital", "expected_loss", "risk_spread", "liquidity"];
    var labels = ["资金成本", "运营成本", "资本成本", "期望损失", "风险溢价", "流动性溢价"];
    var total = pricing.recommended_rate || 0;
    var segs = "";
    var legend = "";
    keys.forEach(function (k, i) {
      var v = comps[k] || 0;
      var w = total ? (v / total * 100) : 0;
      segs += '<div class="ftp-seg" data-drill="ftp" data-drill-key="' + k + '" style="width:' + w.toFixed(3) + '%;background:' +
        FTP_COLORS[i] + '" title="' + labels[i] + " " + pct(v) + '"></div>';
      legend += '<span class="fin-legend-item"><i class="fin-swatch" style="background:' +
        FTP_COLORS[i] + '"></i>' + labels[i] + " " + pct(v) + "</span>";
    });
    var spread = pricing.target_spread || 0;
    var wSpread = total ? (spread / total * 100) : 0;
    segs += '<div class="ftp-seg" data-drill="ftp" data-drill-key="spread" style="width:' + wSpread.toFixed(3) + '%;background:' +
      FTP_COLORS[6] + '" title="目标净利差 ' + pct(spread) + '"></div>';
    legend += '<span class="fin-legend-item"><i class="fin-swatch" style="background:' +
      FTP_COLORS[6] + '"></i>目标净利差 ' + pct(spread) + "</span>";

    return (
      '<div class="ftp-bar">' +
        '<div class="ftp-stack">' + segs + "</div>" +
        '<div class="fin-legend">' + legend + "</div>" +
      "</div>" +
      '<div class="drill-panel" data-drill-panel="ftp" hidden></div>'
    );
  }

  function loadFinanceTasks() {
    fetch("/api/finance-tasks")
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "加载台账失败"); }
        renderFinanceTasks(data.tasks || []);
      })
      .catch(function (err) {
        console.error(err);
        renderFinanceTasks([]);
      });
  }

  function renderFinanceTasks(tasks) {
    els.financeTaskList.innerHTML = "";
    els.financeEmpty.hidden = tasks.length > 0;
    tasks.forEach(function (t) {
      var li = document.createElement("li");
      li.className = "task-item";
      li.dataset.id = t.id;
      li.innerHTML =
        '<div class="task-item-title"><span class="task-name">' + esc(t.company_name) + "</span>" +
        liquidityBadge(t.liquidity_level) + "</div>" +
        '<div class="task-item-meta">' + (t.loan_amount != null ? t.loan_amount : "—") +
        " 万元 · 建议利率 " + pct(t.recommended_rate) + "</div>";
      li.addEventListener("click", function () { selectFinanceTask(t.id); });
      els.financeTaskList.appendChild(li);
    });
  }

  function selectFinanceTask(jobId) {
    selectedFinanceJobId = jobId;
    els.financeTaskList.querySelectorAll(".task-item").forEach(function (item) {
      item.classList.toggle("active", item.dataset.id === jobId);
    });
    fetch("/api/state/" + jobId)
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success || !data.state) { throw new Error((data && data.error) || "加载详情失败"); }
        renderFinanceDetail(data.state);
      })
      .catch(function (err) {
        els.financeDetail.innerHTML = '<div class="detail-empty"><p>' + esc(err.message) + "</p></div>";
      });
  }

  function renderFinanceDetail(state) {
    var r = state.result || {};
    var treasury = r.treasury || {};
    var pricing = treasury.pricing || {};
    var liquidity = treasury.liquidity || {};
    var comps = pricing.cost_components || {};

    financeDetailData = { state: state, pricing: pricing, liquidity: liquidity };
    financeSelected = {};

    var costLabels = [
      ["funding", "资金成本"],
      ["operating", "运营成本"],
      ["capital", "资本成本"],
      ["expected_loss", "期望损失（PD×LGD）"],
      ["risk_spread", "非预期损失溢价"],
      ["liquidity", "期限流动性溢价"],
    ];
    var rows = costLabels.map(function (c) {
      return "<tr><td>" + c[1] + "</td><td>" + pct(comps[c[0]]) + "</td></tr>";
    }).join("");

    var flagsHtml = "";
    if (liquidity.flags && liquidity.flags.length) {
      flagsHtml = '<ul class="veto-list">' +
        liquidity.flags.map(function (f) { return "<li>" + esc(f) + "</li>"; }).join("") +
        "</ul>";
    }

    var html = "";
    html += '<section class="card"><h2>财务工作台摘要</h2><div class="summary-grid">';
    html += kv("企业", state.company_name);
    html += kv("申请金额", state.loan_amount + " 万元");
    html += kv("贷款期限", (state.loan_term_months || pricing.loan_term_months || "—") + " 个月");
    html += kv("业务风险等级", riskBadge(state.risk_level));
    html += kv("评分卡等级", pricing.risk_level || "—");
    html += kv("违约概率", pct(pricing.pd));
    html += "</div></section>";

    html += '<section class="card"><h2>基于风险的转移定价（FTP）</h2>';
    html += ftpBar(pricing);
    html += '<table class="score-table"><thead><tr><th>成本分项（年化）</th><th>利率</th></tr></thead><tbody>' +
      rows + "</tbody></table>";
    html += '<div class="summary-grid" style="margin-top:8px;">';
    html += kv("转移定价（保本）", "<strong>" + pct(pricing.transfer_price) + "</strong>");
    html += kv("目标净利差", pct(pricing.target_spread));
    html += kv("建议客户利率", "<strong>" + pct(pricing.recommended_rate) + "</strong>");
    html += kv("年利息成本", (pricing.annual_interest != null ? pricing.annual_interest.toFixed(1) : "—") + " 万元");
    html += "</div></section>";

    html += '<section class="card"><h2>放款流动性风险评估</h2>';
    html += liquidityGauge(liquidity);
    html += '<div class="summary-grid">';
    html += kv("流动性等级", liquidityBadge(liquidity.level));
    html += kv("流动性评分", (liquidity.score != null ? liquidity.score : "—"));
    html += kv("占流动性缓冲", pct(liquidity.concentration_ratio));
    html += "</div>";
    html += "<p>" + esc(liquidity.conclusion || "") + "</p>" + flagsHtml + "</section>";

    html += '<section class="card"><h2>放款决策</h2>';
    html += '<p class="hint">财务放款岗综合转移定价与流动性评估作出放款决策，通过后生成审批报告。</p>';
    html += '<div class="btn-group decision-actions">';
    html += '<button class="btn success finance-decision-btn" data-decision="approved">放款通过</button>';
    html += '<button class="btn warn finance-decision-btn" data-decision="approved_with_condition">附条件放款</button>';
    html += '<button class="btn danger finance-decision-btn" data-decision="rejected">暂缓拒放</button>';
    html += "</div></section>";

    ensureFinanceDrill();
    els.financeDetail.innerHTML = html;
    bindFinanceDecisionButtons();
  }

  function bindFinanceDecisionButtons() {
    els.financeDetail.querySelectorAll(".finance-decision-btn").forEach(function (btn) {
      btn.addEventListener("click", function () {
        if (!selectedFinanceJobId) { return; }
        var jobId = selectedFinanceJobId;
        var decision = btn.dataset.decision;
        btn.disabled = true;
        fetch("/api/finance-review/" + jobId, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ decision: decision }),
        })
          .then(function (r) { return r.json(); })
          .then(function (data) {
            if (!data.success) { throw new Error(data.error || "放款决策提交失败"); }
            selectedFinanceJobId = null;
            els.financeDetail.innerHTML = '<div class="detail-empty"><p>已提交放款决策，正在刷新待办。</p></div>';
            loadFinanceTasks();
          })
          .catch(function (err) {
            els.financeDetail.innerHTML = '<div class="detail-empty"><p>' + esc(err.message) + "</p></div>";
          })
          .finally(function () { btn.disabled = false; });
      });
    });
  }

  // ===== 财务工作台：点击钻取明细 =====
  var financeDetailData = null;
  var financeSelected = {};
  var financeDrillBound = false;

  var FTP_DESC = {
    funding: "负债端融资成本，反映银行为该笔贷款筹措资金的基准代价。",
    operating: "信贷作业与运营成本，覆盖进件、尽调、审批、贷后管理等。",
    capital: "股权资本回报溢价，对应监管资本占用的机会成本。",
    expected_loss: "期望损失 EL = PD × LGD，覆盖可预期的违约损失。",
    risk_spread: "非预期损失溢价，按评分卡风险等级 L1~L5 阶梯加成。",
    liquidity: "期限流动性溢价，贷款期限越长、错配越大，补偿越高。",
    spread: "目标净利差，建议客户利率在保本定价之上的盈利空间。",
  };
  var FTP_LABELS = {
    funding: "资金成本", operating: "运营成本", capital: "资本成本",
    expected_loss: "期望损失", risk_spread: "非预期损失溢价",
    liquidity: "期限流动性溢价", spread: "目标净利差",
  };
  var LIQ_LEVELS = {
    tight: { name: "紧张", range: "评分 < 55", meaning: "流动性风险显著，需评估资金来源与期限匹配后方可放款。" },
    watch: { name: "一般", range: "55 ≤ 评分 < 70", meaning: "流动性压力上升，建议缩短期限、控制投放节奏并加强头寸监测。" },
    attention: { name: "关注", range: "70 ≤ 评分 < 85", meaning: "存在一定流动性占用，建议分批投放并预留流动性缓冲。" },
    ample: { name: "充足", range: "评分 ≥ 85", meaning: "放款对银行流动性冲击有限，可按计划投放资金。" },
  };

  function clearFinanceActive(kind) {
    var sel = kind === "ftp" ? ".ftp-seg" : ".liquidity-zone";
    els.financeDetail.querySelectorAll(sel + ".active").forEach(function (el) {
      el.classList.remove("active");
    });
  }

  function liquidityFactors(state) {
    var r = (state && state.result) || {};
    var metrics = (r.due_diligence && r.due_diligence.metrics) || {};
    var liq = (r.treasury && r.treasury.liquidity) || {};
    var conc = liq.concentration_ratio != null ? liq.concentration_ratio : 0;
    var term = liq.loan_term_months != null ? liq.loan_term_months : (state && state.loan_term_months) || 0;
    var cur = metrics.current_ratio != null ? Number(metrics.current_ratio) : null;
    var ocf = metrics.operating_cashflow != null ? Number(metrics.operating_cashflow) : null;

    var items = [];
    var concStatus, concNote;
    if (conc >= 0.25) { concStatus = "bad"; concNote = "单笔集中度过高（≥25%），扣 40 分。"; }
    else if (conc >= 0.15) { concStatus = "warn"; concNote = "单笔集中度偏高（≥15%），扣 20 分。"; }
    else { concStatus = "ok"; concNote = "集中度可控，未扣分。"; }
    items.push({ name: "单笔集中度", value: pct(conc) + "（贷款/流动性缓冲）", status: concStatus, note: concNote });

    var termStatus, termNote;
    if (term >= 36) { termStatus = "bad"; termNote = "中长期资金占用（≥36 个月），扣 25 分。"; }
    else if (term > 12) { termStatus = "warn"; termNote = "与短期负债存在期限错配（>12 个月），扣 15 分。"; }
    else { termStatus = "ok"; termNote = "期限匹配，未扣分。"; }
    items.push({ name: "期限错配", value: term + " 个月", status: termStatus, note: termNote });

    var liqValue = (cur != null ? "流动比率 " + cur.toFixed(2) : "流动比率 —") +
      " / " + (ocf != null ? "经营现金流 " + ocf.toFixed(0) + " 万元" : "经营现金流 —");
    var liqWarn = (cur != null && cur < 1) || (ocf != null && ocf < 0);
    var liqNote = "";
    if (cur != null && cur < 1) { liqNote += "流动比率 <1，扣 15 分。"; }
    if (ocf != null && ocf < 0) { liqNote += "经营现金流为负，扣 15 分。"; }
    if (!liqNote) { liqNote = "企业自身流动性正常，未扣分。"; }
    items.push({ name: "借款企业自身流动性", value: liqValue, status: liqWarn ? "warn" : "ok", note: liqNote });

    return items;
  }

  function openFtpDrill(key) {
    var pricing = financeDetailData ? financeDetailData.pricing : {};
    var comps = pricing.cost_components || {};
    var total = pricing.recommended_rate || 0;
    var rate = key === "spread" ? (pricing.target_spread || 0) : (comps[key] || 0);
    var panel = els.financeDetail.querySelector('[data-drill-panel="ftp"]');
    if (!panel) { return; }
    if (financeSelected.ftp === key) {
      financeSelected.ftp = null; panel.hidden = true; clearFinanceActive("ftp"); return;
    }
    financeSelected.ftp = key;
    clearFinanceActive("ftp");
    var seg = els.financeDetail.querySelector('[data-drill="ftp"][data-drill-key="' + key + '"]');
    if (seg) { seg.classList.add("active"); }
    var share = total ? (rate / total * 100) : 0;
    panel.hidden = false;
    panel.innerHTML =
      '<div class="drill-head">' + esc(FTP_LABELS[key] || key) +
        '<button class="drill-close" data-drill-close="ftp" type="button" aria-label="关闭">×</button></div>' +
      '<div class="drill-body">' +
        '<div class="drill-row"><div class="drill-row-main"><span>年化利率</span><strong>' + pct(rate) + "</strong></div></div>" +
        '<div class="drill-row"><div class="drill-row-main"><span>占建议客户利率</span><strong>' + share.toFixed(2) + "%</strong></div></div>" +
        '<div class="drill-row"><div class="drill-row-main"><span>说明</span></div><div class="drill-note">' + esc(FTP_DESC[key] || "—") + "</div></div>" +
      "</div>";
  }

  function openLiqDrill(key) {
    var info = LIQ_LEVELS[key] || { name: key, range: "", meaning: "" };
    var panel = els.financeDetail.querySelector('[data-drill-panel="liq"]');
    if (!panel) { return; }
    if (financeSelected.liq === key) {
      financeSelected.liq = null; panel.hidden = true; clearFinanceActive("liq"); return;
    }
    financeSelected.liq = key;
    clearFinanceActive("liq");
    var seg = els.financeDetail.querySelector('[data-drill="liq"][data-drill-key="' + key + '"]');
    if (seg) { seg.classList.add("active"); }
    var factorRows = liquidityFactors(financeDetailData ? financeDetailData.state : null).map(function (f) {
      return '<div class="drill-row"><div class="drill-row-main"><span>' + esc(f.name) +
        '</span><strong class="' + f.status + '">' + esc(f.value) + "</strong></div>" +
        '<div class="drill-note">' + esc(f.note) + "</div></div>";
    }).join("");
    panel.hidden = false;
    panel.innerHTML =
      '<div class="drill-head">' + esc(info.name) + "档（" + esc(info.range) + "）" +
        '<button class="drill-close" data-drill-close="liq" type="button" aria-label="关闭">×</button></div>' +
      '<div class="drill-body">' +
        '<div class="drill-row"><div class="drill-row-main"><span>档位含义</span></div><div class="drill-note">' + esc(info.meaning) + "</div></div>" +
        '<div class="drill-sub">当前申请三因素质检</div>' + factorRows +
      "</div>";
  }

  function ensureFinanceDrill() {
    if (financeDrillBound) { return; }
    financeDrillBound = true;
    els.financeDetail.addEventListener("click", function (e) {
      var closeEl = e.target.closest ? e.target.closest("[data-drill-close]") : null;
      if (closeEl) {
        var ck = closeEl.getAttribute("data-drill-close");
        financeSelected[ck] = null;
        var cp = els.financeDetail.querySelector('[data-drill-panel="' + ck + '"]');
        if (cp) { cp.hidden = true; }
        clearFinanceActive(ck);
        return;
      }
      var target = e.target.closest ? e.target.closest("[data-drill]") : null;
      if (!target) { return; }
      var kind = target.getAttribute("data-drill");
      var key = target.getAttribute("data-drill-key");
      if (kind === "ftp") { openFtpDrill(key); }
      else if (kind === "liq") { openLiqDrill(key); }
    });
  }

  // ---------------------------------------------------------------------------
  // 智能体监控台
  // ---------------------------------------------------------------------------
  function loadJobs() {
    fetch("/api/jobs")
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success) { throw new Error(data.error || "加载业务失败"); }
        renderJobs(data.jobs || []);
      })
      .catch(function (err) {
        console.error(err);
        renderJobs([]);
      });
  }

  function renderJobs(jobs) {
    els.monitorJobList.innerHTML = "";
    els.monitorEmpty.hidden = jobs.length > 0;
    jobs.forEach(function (j) {
      var li = document.createElement("li");
      li.className = "task-item";
      li.dataset.id = j.id;
      li.innerHTML =
        '<div class="task-item-title"><span class="task-name">' + esc(j.company_name) + "</span>" +
        statusBadge(j.status) + "</div>" +
        '<div class="task-item-meta">' + riskBadge(j.risk_level) + " · " + esc(j.stage || "") + "</div>";
      li.addEventListener("click", function () { selectMonitorJob(j.id); });
      els.monitorJobList.appendChild(li);
    });
  }

  function selectMonitorJob(jobId) {
    selectedMonitorJobId = jobId;
    els.monitorJobList.querySelectorAll(".task-item").forEach(function (item) {
      item.classList.toggle("active", item.dataset.id === jobId);
    });
    fetch("/api/state/" + jobId)
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (!data.success || !data.state) { throw new Error((data && data.error) || "加载详情失败"); }
        renderMonitorDetail(data.state);
      })
      .catch(function (err) {
        els.monitorDetail.innerHTML = '<div class="detail-empty"><p>' + esc(err.message) + "</p></div>";
      });
  }

  function buildTopologyNodes(state) {
    var seen = {};
    var nodes = [];
    (state.events || []).forEach(function (e) {
      if (e && e.actor && !seen[e.actor]) {
        seen[e.actor] = true;
        nodes.push({ actor: e.actor, done: true });
      }
    });
    if (state.status !== "done") {
      FULL_CHAIN.forEach(function (a) {
        if (!seen[a]) {
          seen[a] = true;
          nodes.push({ actor: a, done: false });
        }
      });
    }
    return nodes;
  }

  function renderTopology(state) {
    var nodes = buildTopologyNodes(state);
    var parts = [];
    nodes.forEach(function (n, i) {
      if (i > 0) { parts.push('<span class="topo-arrow">→</span>'); }
      parts.push('<button class="topo-node ' + (n.done ? "done" : "pending") +
        '" data-actor="' + esc(n.actor) + '">' + esc(n.actor) + "</button>");
    });
    return '<div class="topology">' + parts.join("") + "</div>";
  }

  function renderActorEvents(actor) {
    var box = document.getElementById("topo-events");
    if (!box) { return; }
    var evs = (monitorState.events || []).filter(function (e) { return e.actor === actor; });
    if (!evs.length) {
      box.innerHTML = '<p class="hint">该环节尚未产生事件。</p>';
      return;
    }
    box.innerHTML = evs.map(function (e) {
      return '<div class="topo-event">' +
        '<span class="ev-seq">#' + e.seq + "</span>" +
        '<span class="ev-action">' + esc(e.action || "") + "</span>" +
        '<span class="ev-detail">' + esc(e.detail || "") + "</span>" +
        (e.data != null ? '<span class="ev-data">' + esc(JSON.stringify(e.data)) + "</span>" : "") +
        "</div>";
    }).join("");
  }

  function renderLogTable(events) {
    if (!events.length) { return '<p class="hint">暂无运行日志。</p>'; }
    var sorted = events.slice().sort(function (a, b) { return (a.seq || 0) - (b.seq || 0); });
    var rows = sorted.map(function (e) {
      return "<tr><td>" + e.seq + "</td><td>" + esc(e.actor) + "</td><td>" + esc(e.action) +
        "</td><td>" + esc(e.detail) + "</td><td>" + esc(e.ts) + "</td></tr>";
    }).join("");
    return '<table class="log-table"><thead><tr><th>#</th><th>智能体</th><th>动作</th>' +
      "<th>说明</th><th>时间</th></tr></thead><tbody>" + rows + "</tbody></table>";
  }

  function traceIntake(intake) {
    if (!intake) { return "未执行"; }
    if (intake.complete) { return "材料完备，核验通过"; }
    var missing = (intake.missing || []).map(esc).join("、");
    return "材料缺失：" + (missing || "无");
  }

  function traceDD(dd) {
    if (!dd) { return "未执行"; }
    var m = dd.metrics || {};
    var legal = dd.legal || {};
    var flags = legal.risk_flags || [];
    var s = "尽调完成";
    if (m.debt_ratio != null) { s += "，资产负债率 " + (m.debt_ratio * 100).toFixed(1) + "%"; }
    if (flags.length) { s += "，法律风险 " + flags.length + " 项"; }
    return s;
  }

  function traceRisk(risk) {
    if (!risk) { return "未执行"; }
    var so = risk.score_obj || {};
    if (so.score == null) { return "评分中"; }
    var s = "评分 " + so.score + " 分";
    if (so.suggested_amount != null) { s += "，建议额度 " + so.suggested_amount + " 万元"; }
    return s;
  }

  function traceFinance(finance) {
    if (!finance) { return "未执行"; }
    var flags = finance.flags || [];
    if (flags.length) { return flags.length + " 项关注事项"; }
    return "无异常";
  }

  function traceTreasury(treasury) {
    if (!treasury) { return "未执行"; }
    var p = treasury.pricing || {};
    var l = treasury.liquidity || {};
    var s = "";
    if (p.recommended_rate != null) { s += "建议利率 " + (p.recommended_rate * 100).toFixed(2) + "%"; }
    if (l.level) { s += (s ? "，" : "") + "流动性 " + l.level; }
    return s || "定价中";
  }

  function traceDecision(decision, humanDecision) {
    if (!decision) { return "未执行"; }
    var d = decision.decision || "manual";
    var s = DECISION_LABELS[d] || d;
    if (humanDecision) { s += "（人工：" + (DECISION_LABELS[humanDecision] || humanDecision) + "）"; }
    return s;
  }

  function traceDisbursement(disb) {
    if (!disb) { return "未执行"; }
    if (disb.disbursed) { return "已放款"; }
    return disb.reason || "未放款";
  }

  function traceAudit(audit) {
    if (!audit) { return "未执行"; }
    return "审计完成，共 " + (audit.event_count != null ? audit.event_count : 0) + " 个事件";
  }

  function traceCollateral(coll) {
    if (!coll) { return "未执行"; }
    var a = coll.assessment || {};
    if (!a.level) { return "评估中"; }
    var s = "押品等级 " + a.level;
    if (a.coverage_ratio != null) { s += "，覆盖率 " + (a.coverage_ratio * 100).toFixed(1) + "%"; }
    return s;
  }

  function renderTrace(state) {
    var r = state.result || {};
    var nodes = [
      { label: "申请信息", value: esc(state.company_name) + " · " +
          (state.loan_amount != null ? state.loan_amount : "—") + " 万元 · " +
          (state.loan_term_months != null ? state.loan_term_months : "—") + " 个月 · " +
          esc(state.loan_purpose || "") },
      { label: "进件核验", value: traceIntake(r.intake) },
      { label: "贷前尽调", value: traceDD(r.due_diligence) },
      { label: "押品管理", value: traceCollateral(r.collateral) },
      { label: "风控评分", value: traceRisk(r.risk) },
      { label: "财务审核", value: traceFinance(r.finance) },
      { label: "财务工作台", value: traceTreasury(r.treasury) },
      { label: "决策分流", value: traceDecision(r.decision, state.human_decision) },
      { label: "放款核准", value: traceDisbursement(r.disbursement) },
      { label: "合规审计", value: traceAudit(r.audit) },
    ];
    var parts = [];
    nodes.forEach(function (n, i) {
      if (i > 0) { parts.push('<span class="trace-arrow">↓</span>'); }
      parts.push('<div class="trace-node"><span class="trace-label">' + n.label +
        '</span><span class="trace-value">' + n.value + "</span></div>");
    });
    return '<div class="trace">' + parts.join("") + "</div>";
  }

  function intentBadge(intent) {
    var label = INTENT_LABELS[intent] || intent;
    var cls = {
      ask: "ask",
      reply: "reply",
      record: "record",
      submit_summary: "summary",
    }[intent] || "other";
    return '<span class="intent-badge ' + cls + '">' + esc(label) + "</span>";
  }

  function roleBadge(role) {
    var label = ROLE_LABELS[role] || role;
    var cls = role === "host" ? "host" : "participant";
    return '<span class="role-badge ' + cls + '">' + esc(label) + "</span>";
  }

  function payloadSummary(payload) {
    if (payload == null) { return null; }
    var s = typeof payload === "string" ? payload : JSON.stringify(payload);
    if (s.length > 160) { s = s.slice(0, 160) + "…"; }
    return s;
  }

  function renderPayload(payload) {
    if (payload == null) { return ""; }
    var full = JSON.stringify(payload, null, 2) || "";
    var sum = payloadSummary(payload);
    return '<div class="a2a-payload">' +
      '<details class="a2a-collapse"><summary><span class="a2a-payload-label">载荷</span>' +
      '<span class="a2a-payload-text">' + esc(sum) + "</span></summary>" +
      '<pre class="a2a-json">' + esc(full) + "</pre></details>" +
      "</div>";
  }

  function renderA2aMessage(m) {
    var cls = "a2a-msg " + (m.role === "host" ? "host" : "participant");
    return '<div class="' + cls + '">' +
      '<div class="a2a-head">' +
      '<span class="a2a-seq">#' + m.seq + "</span>" +
      roleBadge(m.role) + intentBadge(m.intent) +
      '<span class="a2a-sender">' + esc(m.sender) + "</span>" +
      '<span class="a2a-arrow">→</span>' +
      '<span class="a2a-recipient">' + esc(m.recipient) + "</span>" +
      '<span class="a2a-ts">' + esc(m.ts) + "</span>" +
      "</div>" +
      renderPayload(m.payload) +
      "</div>";
  }

  function renderSwarm(state) {
    var swarm = (state.result || {}).swarm;
    if (!swarm) { return '<p class="hint">该业务尚未生成协同讨论室消息流。</p>'; }
    var msgs = swarm.messages || [];
    var html = '<div class="swarm-goal">目标：' + esc(swarm.goal || "") + "</div>";
    if (!msgs.length) {
      html += '<p class="hint">暂无 A2A 消息。</p>';
    } else {
      html += '<div class="a2a-flow">' + msgs.map(renderA2aMessage).join("") + "</div>";
    }
    return html;
  }

  function renderMonitorDetail(state) {
    monitorState = state;
    var html = "";
    html += '<section class="card"><h2>全链路执行拓扑</h2>' + renderTopology(state) +
      '<div class="topo-events" id="topo-events"><p class="hint">点击上方节点查看该智能体的全部事件。</p></div></section>';
    html += '<section class="card"><h2>智能体运行日志</h2>' + renderLogTable(state.events || []) + "</section>";
    html += '<section class="card"><h2>协同讨论室 · A2A 消息流</h2>' + renderSwarm(state) + "</section>";
    html += '<section class="card"><h2>决策溯源</h2>' + renderTrace(state) + "</section>";
    els.monitorDetail.innerHTML = html;

    els.monitorDetail.querySelectorAll(".topo-node").forEach(function (node) {
      node.addEventListener("click", function () { renderActorEvents(node.dataset.actor); });
    });
  }

  // ---------------------------------------------------------------------------
  // 结果区分页签：仿真数据 / 计算过程 / 逻辑处理
  // ---------------------------------------------------------------------------
  // 递归渲染任意结构化数据（对象/数组/标量），完整展示各阶段仿真数据。
  function renderDataValue(v) {
    if (v == null) { return '<span class="data-null">无</span>'; }
    if (typeof v === "number" || typeof v === "boolean") { return esc(String(v)); }
    if (typeof v === "string") {
      if (v.indexOf("\n") >= 0) {
        return '<div style="white-space:pre-wrap;word-break:break-word;">' + esc(v) + "</div>";
      }
      return esc(v);
    }
    if (Array.isArray(v)) {
      if (!v.length) { return '<span class="data-null">[]</span>'; }
      var allPrim = v.every(function (x) { return !(x && typeof x === "object"); });
      if (allPrim) { return esc(v.map(String).join("、")); }
      return '<ol class="data-list">' + v.map(function (x) {
        return "<li>" + renderDataValue(x) + "</li>";
      }).join("") + "</ol>";
    }
    if (typeof v === "object") {
      var keys = Object.keys(v);
      if (!keys.length) { return '<span class="data-null">{}</span>'; }
      var rows = keys.map(function (k) {
        return '<tr><td class="data-key">' + esc(k) + "</td><td>" + renderDataValue(v[k]) + "</td></tr>";
      }).join("");
      return '<div class="data-table-wrap"><table class="score-table data-table"><tbody>' +
        rows + "</tbody></table></div>";
    }
    return esc(String(v));
  }

  function stageCard(title, data) {
    if (data == null) { return ""; }
    return '<section class="card"><h2>' + esc(title) + "</h2>" + renderDataValue(data) + "</section>";
  }

  function renderSimData(state) {
    var r = state.result || {};
    var html = "";
    html += '<section class="card"><h2>申请要素</h2><div class="summary-grid">';
    html += kv("申请企业", state.company_name);
    html += kv("申请金额", (state.loan_amount != null ? state.loan_amount : "—") + " 万元");
    html += kv("贷款期限", (state.loan_term_months != null ? state.loan_term_months : "—") + " 个月");
    html += kv("贷款用途", state.loan_purpose);
    html += kv("风险等级", riskBadge(state.risk_level));
    html += kv("流转状态", statusBadge(state.status));
    html += kv("风控岗决策", DECISION_LABELS[state.human_decision] || state.human_decision || "—");
    html += kv("财务岗决策", DECISION_LABELS[state.finance_decision] || state.finance_decision || "—");
    html += "</div></section>";

    html += stageCard("进件核验", r.intake);
    html += stageCard("贷前尽调", r.due_diligence);
    html += renderCollateralCard(r.collateral);
    html += stageCard("风险评审", r.risk);
    html += stageCard("财务审核", r.finance);
    html += stageCard("财务工作台（转移定价/流动性）", r.treasury);
    html += stageCard("决策分流", r.decision);
    html += stageCard("放款核准", r.disbursement);
    html += stageCard("合规审计", r.audit);
    return html;
  }

  function renderCalcProcess(state) {
    var r = state.result || {};
    var risk = r.risk || {};
    var scoreObj = risk.score_obj || {};
    var treasury = r.treasury || {};
    var pricing = treasury.pricing || {};
    var liquidity = treasury.liquidity || {};
    var comps = pricing.cost_components || {};

    var html = "";

    // 信用评分：五维加权
    html += '<section class="card"><h2>信用评分计算（五维加权）</h2><div class="summary-grid">';
    html += kv("综合评分", (scoreObj.score != null ? scoreObj.score : "—") + " 分");
    html += kv("模型测算建议额度", suggestedAmountText(scoreObj));
    html += kv("违约概率 PD", scoreObj.pd != null ? pct(scoreObj.pd) : "—");
    html += kv("业务风险等级", riskBadge(state.risk_level));
    html += kv("评分卡等级", scoreObj.model && scoreObj.model.risk_level ? esc(scoreObj.model.risk_level) : "—");
    html += "</div>";
    html += '<table class="score-table"><thead><tr><th>评分维度</th><th>得分（满分）</th></tr></thead><tbody>' +
      scoreBreakdownRows(scoreObj) + "</tbody></table></section>";

    // 建议额度计算口径：公式 → 输入 → 输出（逐项可复核）
    var detail = scoreObj.suggested_amount_detail || {};
    html += '<section class="card"><h2>建议额度计算口径（公式 → 输入 → 输出）</h2>';
    html += '<p class="hint">公式：建议额度 = 净资产 × 最高授信比例 × 评分系数，并按最低/最高授信额度截断；' +
      '评分系数 = 0.5 + 信用评分 / 100 × 0.5。</p>';
    html += '<table class="score-table"><thead><tr><th>步骤</th><th>取值</th><th>说明</th></tr></thead><tbody>';
    html += '<tr><td>输入 · 净资产</td><td>' +
      (detail.equity != null ? money(detail.equity) + " 万元" : "—") + '</td><td>财报净资产，额度测算基数</td></tr>';
    html += '<tr><td>输入 · 最高授信比例</td><td>' +
      (detail.ratio != null ? pct(detail.ratio) : "—") + '</td><td>行内设定的额度上限比例</td></tr>';
    html += '<tr><td>输入 · 信用评分</td><td>' +
      (scoreObj.score != null ? scoreObj.score + " 分" : "—") + '</td><td>五维加权总分</td></tr>';
    html += '<tr><td>输出 · 评分系数</td><td>' +
      (detail.score_factor != null ? detail.score_factor.toFixed(4) : "—") + '</td><td>0.5 + 评分 / 100 × 0.5</td></tr>';
    html += '<tr><td>输出 · 测算值</td><td>' +
      (detail.raw != null ? money(detail.raw) + " 万元" : "—") + '</td><td>三项相乘的原始结果</td></tr>';
    html += '<tr><td>输出 · 截断后额度</td><td>' +
      (detail.clipped != null ? money(detail.clipped) + " 万元" : "—") + '</td><td>按最低/最高授信额度截断</td></tr>';
    html += '<tr><td>适用性</td><td>' +
      esc(scoreObj.suggested_amount_applicable === false ? "不适用" : "适用") + '</td><td>' +
      esc(scoreObj.suggested_amount_note || "") + '</td></tr>';
    html += "</tbody></table></section>";

    // 转移定价 FTP
    var costLabels = [
      ["funding", "资金成本"],
      ["operating", "运营成本"],
      ["capital", "资本成本"],
      ["expected_loss", "期望损失（PD×LGD）"],
      ["risk_spread", "非预期损失溢价"],
      ["liquidity", "期限流动性溢价"],
    ];
    var costRows = costLabels.map(function (c) {
      return "<tr><td>" + c[1] + "</td><td>" + pct(comps[c[0]]) + "</td></tr>";
    }).join("");
    html += '<section class="card"><h2>基于风险的转移定价（FTP）计算</h2>';
    html += pricing.recommended_rate != null ? ftpBar(pricing) : "";
    html += '<table class="score-table"><thead><tr><th>成本分项（年化）</th><th>利率</th></tr></thead><tbody>' +
      costRows + "</tbody></table>";
    html += '<div class="summary-grid" style="margin-top:8px;">';
    html += kv("违约概率 PD", pct(pricing.pd));
    html += kv("违约损失率 LGD", pct(pricing.lgd));
    html += kv("转移定价（保本）", "<strong>" + pct(pricing.transfer_price) + "</strong>");
    html += kv("目标净利差", pct(pricing.target_spread));
    html += kv("建议客户利率", "<strong>" + pct(pricing.recommended_rate) + "</strong>");
    html += kv("年利息成本", (pricing.annual_interest != null ? pricing.annual_interest.toFixed(1) : "—") + " 万元");
    html += "</div></section>";

    // 流动性风险评分
    var liqRows = liquidityFactors(state).map(function (f) {
      return "<tr><td>" + esc(f.name) + "</td><td>" + esc(f.value) + "</td><td>" + esc(f.note) + "</td></tr>";
    }).join("");
    html += '<section class="card"><h2>放款流动性风险评分（扣分制，满分 100）</h2>';
    html += liquidityGauge(liquidity);
    html += '<div class="summary-grid">';
    html += kv("流动性等级", liquidityBadge(liquidity.level));
    html += kv("流动性评分", (liquidity.score != null ? liquidity.score : "—"));
    html += kv("占流动性缓冲", pct(liquidity.concentration_ratio));
    html += "</div>";
    html += '<table class="score-table"><thead><tr><th>评分因素</th><th>取值</th><th>扣分说明</th></tr></thead><tbody>' +
      liqRows + "</tbody></table></section>";

    return html;
  }

  function renderLogicProcess(state) {
    var r = state.result || {};
    var risk = r.risk || {};
    var scoreObj = risk.score_obj || {};
    var compliance = risk.compliance || {};
    var redLines = compliance.red_lines || [];
    var veto = compliance.veto || [];
    var fraudFlags = risk.fraud_flags || [];
    var decision = r.decision || {};

    var html = "";

    html += '<section class="card"><h2>决策分流规则</h2><div class="rule-desc">';
    html += "<p>元调度智能体依据「信用评分」与「合规红线」动态决定流转路径：</p>";
    html += "<ul style='margin:0;padding-left:20px;'>";
    html += "<li><code>评分 ≥ 80</code> 且 <code>无红线</code> → 低风险，自动审批放款</li>";
    html += "<li><code>50 ≤ 评分 &lt; 80</code> → 中风险，人工复核后放款</li>";
    html += "<li><code>评分 &lt; 50</code> 或 <code>命中红线</code> → 高风险，强制人工终审</li>";
    html += "</ul></div><div class='summary-grid' style='margin-top:8px;'>";
    html += kv("实际风险等级", riskBadge(state.risk_level));
    html += kv("信用评分", (scoreObj.score != null ? scoreObj.score : "—") + " 分");
    html += kv("合规红线", redLines.length ? redLines.map(esc).join("、") : "无");
    html += kv("自动决策", DECISION_LABELS[decision.decision] || decision.decision || "—");
    html += kv("风控岗决策", DECISION_LABELS[state.human_decision] || state.human_decision || "—");
    html += kv("财务岗决策", DECISION_LABELS[state.finance_decision] || state.finance_decision || "—");
    var consistency = (r.audit || {}).consistency;
    if (consistency) {
      html += kv("机器建议 vs 人工决策", consistency.consistent ? "一致" : "不一致（人工覆盖）");
    }
    html += "</div>";
    if (consistency && consistency.note) {
      html += '<p class="hint">' + esc(consistency.note) + "</p>";
    }
    html += "</section>";

    if (redLines.length) {
      html += '<section class="card veto"><h2>命中合规红线</h2><ul class="veto-list">' +
        redLines.map(function (v) { return "<li>" + esc(v) + "</li>"; }).join("") + "</ul></section>";
    }
    html += vetoListHtml(veto);
    if (fraudFlags.length) {
      html += '<section class="card"><h2>反欺诈特征</h2><ul class="veto-list" style="color:inherit">' +
        fraudFlags.map(function (v) { return "<li>" + esc(v) + "</li>"; }).join("") + "</ul></section>";
    }

    html += '<section class="card"><h2>决策溯源</h2>' + renderTrace(state) + "</section>";
    html += '<section class="card"><h2>事件溯源日志</h2>' + renderLogTable(state.events || []) + "</section>";
    html += '<section class="card"><h2>协同讨论室 · A2A 消息流</h2>' + renderSwarm(state) + "</section>";
    return html;
  }

  // ---------------------------------------------------------------------------
  // 角色切换与工作台按钮事件
  // ---------------------------------------------------------------------------
  document.querySelectorAll(".role-btn").forEach(function (btn) {
    btn.addEventListener("click", function () { switchRole(btn.dataset.role); });
  });

  els.managerRefreshBtn.addEventListener("click", loadManagerJobs);
  els.riskRefreshBtn.addEventListener("click", loadReviewTasks);
  els.financeRefreshBtn.addEventListener("click", loadFinanceTasks);
  els.monitorRefreshBtn.addEventListener("click", loadJobs);

  checkHealth();
  loadCompanies();
  loadManagerJobs();
})();