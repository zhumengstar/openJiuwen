/* WebUI 前端入口。
 * FEAT-002：会话导航（新建/列表/切换/删除会话记录/删除工作区）+ 用户可见历史只读展示。
 * FEAT-003：工作区视图（文件树/下载/删除）、对话区上传入口（写入磁盘）、
 *           构建引导卡片（本地渲染 build-types，不发 Orchestrator 调用）、
 *           复制相对路径插入输入框。
 * FEAT-004：单入口对话提交（POST …/query，fetch+ReadableStream 消费 SSE）、
 *           六类语义流式渲染（progress/ask/error/message + 未知降级）、
 *           控制栏当前运行 Agent、评估修正视图（evaluation 镜像）、
 *           断线经 events/stream 补齐（§10.1）。
 * FEAT-005：任务控制——取消按钮发 POST …/control（仅转发 cancel 意图）、
 *           control 事件（用户取消确认）按终态渲染并结束轮次；
 *           断线≠取消：仅断开只触发补齐，不产生"已取消"。
 * 浏览器只持有后端生成的不透明 session_id；不发任何服务端路径。 */

"use strict";

(function () {
  var LIFECYCLE_LABELS = {
    pending: "待开始",
    running: "运行中",
    waiting_input: "等待输入",
    passed: "已通过",
    unmet: "未达标",
    cancelled: "已取消",
    technical_error: "异常",
  };

  var AGENT_LABELS = {
    "intent-ingestion": "意图理解",
    "data-factory": "数据工厂",
    "intent-agent-developer": "意图体构建",
    "evaluation": "评测",
  };

  /* 终态事件（§7.2 result 映射）：ask / error 恒终态；message 仅真实
   * result 映射是终态——未知事件降级消息（payload.unknown，VER-004）
   * 只作展示、不结束轮次，否则后续真实 progress/result 会被轮次守卫丢弃。 */
  var TERMINAL_KINDS = { ask: 1, error: 1 };

  var state = {
    sessionId: null,
    sessions: [],
    buildTypes: null,
    /* FEAT-004 */
    activeTurn: null,   // 本轮提交跟踪：{ sessionId, abort, source, terminalSeen }
    lastSeq: 0,         // 已渲染最大 seq（断线补齐去重，§10.1-4）
    evalFix: { lines: [], verdict: null }, // 评估修正视图镜像
  };

  var sessionList = document.getElementById("session-list");
  var chatHistory = document.getElementById("chat-history");
  var newSessionBtn = document.getElementById("new-session-btn");
  var chatInput = document.getElementById("chat-input");
  var uploadBtn = document.getElementById("upload-btn");
  var uploadInput = document.getElementById("upload-input");
  var workspaceTree = document.getElementById("workspace-tree");
  var workspaceRefresh = document.getElementById("workspace-refresh");
  var sendBtn = document.getElementById("send-btn");
  var cancelBtn = document.getElementById("cancel-btn");
  var evalFixBody = document.querySelector('[data-region="eval-fix-body"]');
  var currentAgentNode = document.querySelector('[data-region="current-agent"]');
  var sseStateNode = document.querySelector('[data-region="sse-state"]');

  function lifecycleLabel(value) {
    return LIFECYCLE_LABELS[value] || value;
  }

  function agentLabel(agent) {
    return agent ? (AGENT_LABELS[agent] || agent) : "—";
  }

  function formatTime(iso) {
    return iso ? iso.replace("T", " ").slice(0, 19) : "";
  }

  function apiFetch(path, options) {
    return fetch(path, options).then(function (resp) {
      if (resp.status === 204) {
        return { ok: true, status: resp.status, data: null };
      }
      return resp.json().then(
        function (data) {
          return { ok: resp.ok, status: resp.status, data: data };
        },
        function () {
          return { ok: resp.ok, status: resp.status, data: null };
        }
      );
    });
  }

  function eventText(event) {
    if (event.payload && typeof event.payload.text === "string") {
      return event.payload.text;
    }
    return "[" + event.kind + "]";
  }

  function emptyHint(text, className) {
    var node = document.createElement("div");
    node.className = "pane-placeholder " + (className || "");
    node.textContent = text;
    return node;
  }

  /* ---- 构建引导卡片（FEAT-003，VER-007：本地渲染，无 Orchestrator 调用）---- */

  function guideCardNode() {
    var data = state.buildTypes;
    var card = document.createElement("div");
    card.className = "guide-card";
    card.dataset.region = "guide-card";

    var builder = (data && data.builder) || {};
    var title = document.createElement("div");
    title.className = "guide-card-title";
    title.textContent = builder.name || "构建引导";
    card.appendChild(title);

    if (builder.purpose) {
      var purpose = document.createElement("div");
      purpose.className = "guide-card-purpose";
      purpose.textContent = builder.purpose;
      card.appendChild(purpose);
    }

    var files = (data && data.files) || [];
    if (files.length) {
      var listTitle = document.createElement("div");
      listTitle.className = "guide-card-subtitle";
      listTitle.textContent = "所需文件";
      card.appendChild(listTitle);

      var list = document.createElement("ul");
      list.className = "guide-card-files";
      files.forEach(function (file) {
        var item = document.createElement("li");
        item.className = "guide-card-file";
        var head = document.createElement("span");
        head.textContent =
          file.name + (file.required ? "（必需）" : "（可选）") +
          (file.format ? " · " + file.format : "");
        item.appendChild(head);
        if (file.purpose) {
          var purposeItem = document.createElement("span");
          purposeItem.className = "guide-card-file-purpose";
          purposeItem.textContent = file.purpose;
          item.appendChild(purposeItem);
        }
        if (file.template) {
          var link = document.createElement("a");
          link.href = "/api/templates/" + encodeURIComponent(file.template);
          link.textContent = "下载模版";
          item.appendChild(link);
        }
        list.appendChild(item);
      });
      card.appendChild(list);
    }

    var hint = document.createElement("div");
    hint.className = "guide-card-hint";
    hint.textContent = "上传所需文件后，在输入框描述你的构建意图。";
    card.appendChild(hint);
    return card;
  }

  /* ---- 对话渲染（历史回放与增量共用同一六类语义路径，§7.2）---- */

  function chatItemNode(event) {
    var item = document.createElement("div");
    var payload = event.payload || {};
    var cls = "chat-item chat-item-" + event.role;
    if (event.role === "user" && event.kind === "control") {
      /* FEAT-005：用户取消确认事件（后端收尾写入）——控制提示样式。 */
      cls = "chat-item chat-item-control";
    } else if (event.role === "orchestrator") {
      if (event.kind === "progress") {
        cls += " chat-progress";
      } else if (event.kind === "ask") {
        cls += " chat-ask";
      } else if (event.kind === "error") {
        cls += " chat-error";
      }
    }
    item.className = cls;

    var who = document.createElement("span");
    who.className = "chat-item-role";
    who.textContent =
      event.role === "user" ? "你" : agentLabel(payload.agent) || "编排";
    item.appendChild(who);

    var text = document.createElement("div");
    text.className = "chat-item-text";
    var body = eventText(event);
    if (event.kind === "ask" && payload.waiting_input) {
      body = "（反问，等待你的回复）\n" + body;
    }
    if (event.kind === "error") {
      body = body + (payload.code ? "\n[" + payload.code + "]" : "");
    }
    if (payload.unknown) {
      body = "（未知事件，已降级展示）" + body;
    }
    text.textContent = body;
    item.appendChild(text);
    return item;
  }

  /* 历史事件 → 评估修正视图镜像（evaluation agent 进度 + 评测结论）。 */
  function evalMirrorFromEvent(event) {
    var payload = event.payload || {};
    if (event.role !== "orchestrator") {
      return;
    }
    if (event.kind === "progress" && payload.agent === "evaluation" && payload.text) {
      state.evalFix.lines.push(String(payload.text));
    }
    if (event.kind === "message" && payload.evaluation_passed !== undefined) {
      state.evalFix.verdict = {
        passed: payload.evaluation_passed === true,
        text: eventText(event),
      };
    }
  }

  function evalLineNode(line) {
    var node = document.createElement("div");
    node.className = "eval-progress-line";
    node.textContent = line;
    return node;
  }

  /* 全量渲染（历史回放 / 会话切换 / 评测结论到达时；每轮至多一次）。 */
  function renderEvalFix() {
    evalFixBody.innerHTML = "";
    var hasContent = state.evalFix.verdict || state.evalFix.lines.length;
    if (!hasContent) {
      evalFixBody.classList.add("pane-placeholder");
      evalFixBody.appendChild(emptyHint("评测结果文本与结论（暂无）", "eval-empty"));
      return;
    }
    evalFixBody.classList.remove("pane-placeholder");
    if (state.evalFix.verdict) {
      var badge = document.createElement("div");
      badge.className =
        "eval-verdict " +
        (state.evalFix.verdict.passed ? "eval-verdict-passed" : "eval-verdict-unmet");
      badge.textContent = state.evalFix.verdict.passed ? "评测通过" : "评测未达标";
      evalFixBody.appendChild(badge);
      if (state.evalFix.verdict.text) {
        var verdictText = document.createElement("div");
        verdictText.className = "eval-verdict-text";
        verdictText.textContent = state.evalFix.verdict.text;
        evalFixBody.appendChild(verdictText);
      }
    }
    state.evalFix.lines.forEach(function (line) {
      evalFixBody.appendChild(evalLineNode(line));
    });
  }

  /* 增量渲染（活跃轮事件路径）：评测进度行 O(1) 追加（不清空重建，
   * 修复逐事件全量重渲染的 O(n²) 节点创建）；评测结论到达时全量
   * 渲染一次。历史回放仍走 renderEvalFix 全量路径。 */
  function renderEvalFixIncremental(event) {
    var payload = event.payload || {};
    if (event.role !== "orchestrator") {
      return;
    }
    if (event.kind === "progress" && payload.agent === "evaluation" && payload.text) {
      var line = String(payload.text);
      state.evalFix.lines.push(line);
      var placeholder = evalFixBody.querySelector(".pane-placeholder");
      if (placeholder) {
        placeholder.remove();
      }
      evalFixBody.classList.remove("pane-placeholder");
      evalFixBody.appendChild(evalLineNode(line));
      evalFixBody.scrollTop = evalFixBody.scrollHeight;
    }
    if (event.kind === "message" && payload.evaluation_passed !== undefined) {
      state.evalFix.verdict = {
        passed: payload.evaluation_passed === true,
        text: eventText(event),
      };
      renderEvalFix();
    }
  }

  function renderChatHistory(session, events) {
    chatHistory.innerHTML = "";
    if (!session) {
      /* US-001 / L1 §3.5：进入页面即可看到所需文件清单与模版（不依赖已有会话）。 */
      if (state.buildTypes) {
        chatHistory.appendChild(guideCardNode());
      }
      chatHistory.appendChild(
        emptyHint("请新建会话后上传文件并开始对话", "chat-empty")
      );
      return;
    }
    var meta = document.createElement("p");
    meta.className = "chat-meta";
    meta.textContent =
      lifecycleLabel(session.lifecycle_state) + " · " + formatTime(session.created_at);
    chatHistory.appendChild(meta);

    // 构建引导卡片：随会话历史渲染，提交首条消息后保留（VER-007）。
    if (state.buildTypes) {
      chatHistory.appendChild(guideCardNode());
    }

    /* 历史回放重建评估镜像与 lastSeq（断线补齐基准）。 */
    state.evalFix = { lines: [], verdict: null };
    state.lastSeq = 0;
    if (!events.length) {
      chatHistory.appendChild(emptyHint("暂无对话历史", "chat-empty"));
      renderEvalFix();
      return;
    }
    events.forEach(function (event) {
      chatHistory.appendChild(chatItemNode(event));
      evalMirrorFromEvent(event);
      if (event.seq > state.lastSeq) {
        state.lastSeq = event.seq;
      }
    });
    renderEvalFix();
    chatHistory.scrollTop = chatHistory.scrollHeight;
  }

  /* ---- 会话导航（FEAT-002）---- */

  function renderSessionList() {
    sessionList.innerHTML = "";
    if (!state.sessions.length) {
      var li = document.createElement("li");
      li.className = "session-item session-empty";
      li.textContent = "暂无会话";
      sessionList.appendChild(li);
      return;
    }
    state.sessions.forEach(function (session) {
      var item = document.createElement("li");
      item.className = "session-item";
      if (session.session_id === state.sessionId) {
        item.classList.add("session-item-active");
      }
      item.dataset.sessionId = session.session_id;

      var main = document.createElement("button");
      main.type = "button";
      main.className = "session-item-main";
      var title = document.createElement("span");
      title.className = "session-item-title";
      title.textContent = session.title || "未命名会话";
      var meta = document.createElement("span");
      meta.className = "session-item-meta";
      meta.textContent =
        lifecycleLabel(session.lifecycle_state) + " · " + formatTime(session.updated_at);
      main.appendChild(title);
      main.appendChild(meta);

      var actions = document.createElement("span");
      actions.className = "session-item-actions";
      var deleteRecord = actionButton("删记录", function () {
        deleteSessionRecord(session);
      });
      var deleteWorkspace = actionButton("删工作区", function () {
        deleteSessionWorkspace(session);
      });
      actions.appendChild(deleteRecord);
      actions.appendChild(deleteWorkspace);

      main.addEventListener("click", function () {
        selectSession(session.session_id);
      });

      item.appendChild(main);
      item.appendChild(actions);
      sessionList.appendChild(item);
    });
  }

  function actionButton(label, onClick) {
    var button = document.createElement("button");
    button.type = "button";
    button.className = "session-action-btn";
    button.textContent = label;
    button.addEventListener("click", function (event) {
      event.stopPropagation();
      onClick();
    });
    return button;
  }

  function loadSessions() {
    return apiFetch("/api/sessions").then(function (result) {
      state.sessions = (result.data && result.data.sessions) || [];
      renderSessionList();
    });
  }

  function selectSession(sessionId) {
    abortActiveTurn("切换会话");
    state.sessionId = sessionId;
    renderSessionList();
    renderWorkspace();
    return apiFetch("/api/sessions/" + encodeURIComponent(sessionId)).then(function (result) {
      if (!result.ok) {
        state.sessionId = null;
        setComposerEnabled(false);
        renderChatHistory(null, []);
        return;
      }
      setComposerEnabled(true);
      renderChatHistory(result.data.session, result.data.events || []);
    });
  }

  /* 切会话/删会话时切断本轮浏览器侧流；后端消费任务独立存活（§5.1.1）。 */
  function abortActiveTurn(reason) {
    var turn = state.activeTurn;
    state.activeTurn = null;
    if (!turn) {
      return;
    }
    if (turn.abort) {
      try {
        turn.abort.abort();
      } catch (err) { /* 已中止则忽略 */ }
    }
    if (turn.source) {
      turn.source.close();
    }
    setSseState("未连接");
    setCurrentAgent(null);
    setComposerEnabled(state.sessionId !== null);
    if (reason) {
      loadSessions();
    }
  }

  function createSession() {
    return apiFetch("/api/sessions", { method: "POST" }).then(function (result) {
      if (!result.ok) {
        return;
      }
      return loadSessions().then(function () {
        return selectSession(result.data.session_id);
      });
    });
  }

  /* 删除类操作失败提示（如活跃轮 409、工作区已删 404）：不静默吞掉，
   * 否则界面按成功路径错误刷新（评审 m2）。 */
  function deleteErrorDetail(result) {
    var detail = result.data && result.data.detail;
    if (detail) {
      return detail + "（HTTP " + result.status + "）";
    }
    return "HTTP " + result.status;
  }

  /* 删除会话记录：不删工作区（独立动作）。活跃轮删除会被服务端 409 拒绝。 */
  function deleteSessionRecord(session) {
    if (!window.confirm("删除会话记录？工作区文件不会被删除。")) {
      return;
    }
    apiFetch("/api/sessions/" + encodeURIComponent(session.session_id), {
      method: "DELETE",
    }).then(function (result) {
      if (!result.ok) {
        appendLocalNotice("删除会话记录失败：" + deleteErrorDetail(result));
        return;
      }
      if (state.sessionId === session.session_id) {
        abortActiveTurn(null);
        state.sessionId = null;
        setComposerEnabled(false);
        renderChatHistory(null, []);
        renderWorkspace();
      }
      loadSessions();
    });
  }

  /* 删除工作区：不删会话记录（独立动作），破坏性操作需用户明确确认。 */
  function deleteSessionWorkspace(session) {
    if (!window.confirm("删除该会话的工作区文件？该操作不可恢复。")) {
      return;
    }
    apiFetch(
      "/api/sessions/" + encodeURIComponent(session.session_id) + "/workspace",
      { method: "DELETE" }
    ).then(function (result) {
      if (!result.ok) {
        appendLocalNotice("删除工作区失败：" + deleteErrorDetail(result));
        return;
      }
      renderWorkspace();
      loadSessions();
    });
  }

  /* ---- 工作区视图（FEAT-003：浏览/下载/删除，无上传入口）---- */

  function renderWorkspace() {
    workspaceTree.innerHTML = "";
    if (!state.sessionId) {
      workspaceTree.appendChild(emptyHint("选择会话后查看文件", "tree-empty"));
      return;
    }
    apiFetch(
      "/api/sessions/" + encodeURIComponent(state.sessionId) + "/workspace/tree"
    ).then(function (result) {
      if (!result.ok) {
        workspaceTree.appendChild(emptyHint("文件树不可用", "tree-empty"));
        return;
      }
      var entries = (result.data && result.data.entries) || [];
      if (!entries.length) {
        workspaceTree.appendChild(emptyHint("暂无文件", "tree-empty"));
        return;
      }
      var ul = document.createElement("ul");
      ul.className = "tree-list";
      entries.forEach(function (entry) {
        ul.appendChild(treeItemNode(entry));
      });
      workspaceTree.appendChild(ul);
    });
  }

  function treeItemNode(entry) {
    var li = document.createElement("li");
    li.className = "tree-item" + (entry.type === "dir" ? " tree-item-dir" : "");
    var label = document.createElement("span");
    label.className = "tree-item-name";
    label.textContent = entry.path;
    li.appendChild(label);

    if (entry.type === "file") {
      var actions = document.createElement("span");
      actions.className = "tree-item-actions";

      var copyBtn = treeButton("复制路径", function () {
        /* VER-003：复制值为工作区相对路径，不带服务端根目录。 */
        copyRelativePath(entry.path);
      });
      var downloadBtn = treeButton("下载", function () {
        window.location.href =
          "/api/sessions/" +
          encodeURIComponent(state.sessionId) +
          "/workspace/files?path=" +
          encodeURIComponent(entry.path);
      });
      var deleteBtn = treeButton("删除", function () {
        deleteWorkspaceFile(entry.path);
      });
      actions.appendChild(copyBtn);
      actions.appendChild(downloadBtn);
      actions.appendChild(deleteBtn);
      li.appendChild(actions);
    }
    return li;
  }

  function treeButton(label, onClick) {
    var button = document.createElement("button");
    button.type = "button";
    button.className = "tree-action-btn";
    button.textContent = label;
    button.addEventListener("click", onClick);
    return button;
  }

  function copyRelativePath(path) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(path);
    }
    /* 插入到输入框（L1 §3.4：附件 = 相对路径引用）。 */
    if (state.sessionId) {
      setComposerEnabled(true);
    }
    var at = chatInput.selectionStart || chatInput.value.length;
    chatInput.value =
      chatInput.value.slice(0, at) + path + chatInput.value.slice(at);
    chatInput.focus();
  }

  function deleteWorkspaceFile(path) {
    /* VER-004：破坏性操作二次确认 + confirm=true。 */
    if (!window.confirm("删除文件 " + path + " ？该操作不可恢复。")) {
      return;
    }
    apiFetch(
      "/api/sessions/" +
        encodeURIComponent(state.sessionId) +
        "/workspace/files?path=" +
        encodeURIComponent(path) +
        "&confirm=true",
      { method: "DELETE" }
    ).then(function (result) {
      if (!result.ok) {
        appendLocalNotice("删除文件失败：" + deleteErrorDetail(result));
        return;
      }
      renderWorkspace();
    });
  }

  /* ---- 对话区上传（FEAT-003 US-003/VER-005：入口在对话与输入区）---- */

  function uploadFiles(fileList) {
    var files = Array.prototype.slice.call(fileList);
    if (!files.length || !state.sessionId) {
      return;
    }
    files.reduce(function (chain, file) {
      return chain.then(function () {
        var target = resolveUploadTarget(file.name);
        if (target === null) {
          return null; // 用户取消或无效选择：跳过该文件
        }
        var path = target + file.name;
        var form = new FormData();
        form.append("file", file);
        return fetch(
          "/api/sessions/" +
            encodeURIComponent(state.sessionId) +
            "/workspace/upload?path=" +
            encodeURIComponent(path),
          { method: "POST", body: form }
        ).then(function (resp) {
          /* 上传失败不静默（L1 §3.7 可操作错误）：413 超限/400 越界可见。 */
          if (!resp.ok) {
            appendLocalNotice("上传失败：" + file.name + "（HTTP " + resp.status + "）");
            return null;
          }
          renderWorkspace();
        });
      });
    }, Promise.resolve()).catch(function () {
      appendLocalNotice("上传失败：网络错误，请重试。");
    });
  }

  /* 目标目录（FEAT-003 §3.5）：按 build-types 的 format 匹配扩展名。
   * 同扩展名匹配多个用途（如意图清单与测试集同为 CSV）时必须由用户
   * 选择——自动取首个会把测试集静默写入 requirements/。返回 null 表示
   * 用户取消。 */
  function resolveUploadTarget(filename) {
    var matched = candidateTargetsFor(filename);
    if (!matched.length) {
      return "requirements/"; // 无匹配：缺省用途目录
    }
    if (matched.length === 1) {
      return matched[0].target;
    }
    var lines = matched.map(function (item, index) {
      return index + 1 + ") " + item.name + " → " + item.target;
    });
    var answer = window.prompt(
      "“" + filename + "”匹配多个用途，请输入序号选择目标目录：\n" +
        lines.join("\n")
    );
    if (answer === null) {
      return null; // 用户取消上传
    }
    var index = parseInt(answer, 10);
    if (!isFinite(index) || index < 1 || index > matched.length) {
      appendLocalNotice("无效的用途序号，已取消上传 " + filename);
      return null;
    }
    return matched[index - 1].target;
  }

  function candidateTargetsFor(filename) {
    var files = (state.buildTypes && state.buildTypes.files) || [];
    var ext = filename.split(".").pop().toLowerCase();
    var matched = [];
    files.forEach(function (file) {
      var format = (file.format || "").toLowerCase();
      if (format && format === ext && file.target) {
        matched.push({
          name: file.name,
          target: file.target.replace(/\/?$/, "/"),
        });
      }
    });
    return matched;
  }

  /* ---- 单入口对话提交与流式展示（FEAT-004）---- */

  function setComposerEnabled(enabled) {
    var busy = !!state.activeTurn;
    chatInput.disabled = !enabled;
    sendBtn.disabled = !enabled || busy;
    uploadBtn.disabled = !enabled;
    /* FEAT-005（§3 ControlBar）：取消仅在活跃轮可用。 */
    cancelBtn.disabled = !enabled || !busy;
  }

  function setSseState(text) {
    sseStateNode.textContent = "SSE 状态：" + text;
  }

  function setCurrentAgent(agent) {
    currentAgentNode.textContent = "当前运行 Agent：" + agentLabel(agent);
  }

  function makeSubmitId() {
    /* 幂等键（§10.1-3）：UUIDv4 形式即可，服务端仅作 (session, id) 去重。 */
    if (window.crypto && crypto.randomUUID) {
      return crypto.randomUUID();
    }
    return "cs-" + Date.now() + "-" + Math.random().toString(36).slice(2, 10);
  }

  function sendMessage() {
    var text = chatInput.value.trim();
    if (!text || !state.sessionId || state.activeTurn) {
      return;
    }
    var turn = {
      sessionId: state.sessionId,
      abort: new AbortController(),
      source: null,
      terminalSeen: false,
    };
    state.activeTurn = turn;
    setComposerEnabled(true);
    setSseState("提交中");

    var url =
      "/api/sessions/" +
      encodeURIComponent(state.sessionId) +
      "/query?client_submit_id=" +
      encodeURIComponent(makeSubmitId());

    fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ text: text }),
      signal: turn.abort.signal,
    })
      .then(function (resp) {
        if (!resp.ok || !resp.body) {
          /* 非 2xx：解析错误详情；输入保留可改后重试（VER-005 精神）。 */
          return resp
            .json()
            .catch(function () { return null; })
            .then(function (detail) {
              throw {
                status: resp.status,
                detail: detail && detail.detail ? detail.detail : "提交失败",
              };
            });
        }
        /* 提交已被受理：清空输入框；失败路径不经过此处，输入保留可改后重试。 */
        chatInput.value = "";
        setSseState("接收中");
        return consumeSseBody(resp.body, turn);
      })
      .catch(function (error) {
        if (state.activeTurn !== turn) {
          return; // 已切换会话/中止
        }
        if (turn.terminalSeen) {
          finishTurn(turn);
          return;
        }
        if (error && error.status) {
          /* 409（活跃轮）/400/404：如实呈现，可操作。 */
          appendLocalNotice("提交失败：" + error.detail + "（HTTP " + error.status + "）");
          finishTurn(turn);
          return;
        }
        /* 流中断且未见终态：经 events/stream 补齐（§10.1-2/4）。 */
        appendLocalNotice("连接中断，正在补齐事件流…");
        resumeViaEventStream(turn);
      });
  }

  /* POST SSE：fetch + ReadableStream 逐帧解析（EventSource 不支持 POST）。 */
  function consumeSseBody(body, turn) {
    var reader = body.getReader();
    var decoder = new TextDecoder("utf-8");
    var buffer = "";

    function pump() {
      return reader.read().then(function (chunk) {
        if (chunk.done) {
          processSseFrames(buffer, turn, true);
          return;
        }
        buffer += decoder.decode(chunk.value, { stream: true });
        var frames = buffer.split("\n\n");
        buffer = frames.pop();
        frames.forEach(function (frame) {
          processSseFrames(frame, turn, false);
        });
        return pump();
      });
    }
    return pump();
  }

  function processSseFrames(frame, turn, flush) {
    var lines = String(frame).split("\n");
    lines.forEach(function (line) {
      if (line.indexOf("data:") !== 0) {
        return;
      }
      var raw = line.slice(5).trim();
      if (!raw) {
        return;
      }
      try {
        handleLiveEvent(JSON.parse(raw), turn);
      } catch (err) { /* 坏帧丢弃，不中断流 */ }
    });
    if (flush && !turn.terminalSeen && state.activeTurn === turn) {
      /* 流正常关闭但终态未达：走补齐路径。 */
      throw { interrupted: true };
    }
  }

  /* 增量事件统一入口：去重 → 渲染 → 镜像 → 终态检测（§7.2）。 */
  function handleLiveEvent(event, turn) {
    if (state.activeTurn !== turn || event.seq <= state.lastSeq) {
      return; // 已切换会话，或补齐流与快照重叠
    }
    state.lastSeq = event.seq;
    chatHistory.appendChild(chatItemNode(event));
    chatHistory.scrollTop = chatHistory.scrollHeight;

    /* FEAT-004：进度含当前 Agent（VER-002）。 */
    var payload = event.payload || {};
    if (event.role === "orchestrator" && event.kind === "progress") {
      setCurrentAgent(payload.agent);
    }
    renderEvalFixIncremental(event);

    /* 轮次终态（§7.2）：orchestrator 终态事件（ask/error 恒终态；message
     * 仅真实 result 映射，降级消息 payload.unknown 除外），或用户 control
     * 事件（取消确认，FEAT-005——后端收尾写入，非本地伪造）。 */
    var isTurnTerminal =
      (event.role === "orchestrator" &&
        (TERMINAL_KINDS[event.kind] ||
          (event.kind === "message" && !payload.unknown))) ||
      (event.role === "user" && event.kind === "control");
    if (isTurnTerminal && state.activeTurn === turn) {
      turn.terminalSeen = true;
      finishTurn(turn);
    }
  }

  /* 断线补齐（L2 §10.1-2）：先 GET ?after_seq= 补历史，再挂 events/stream。 */
  function resumeViaEventStream(turn) {
    if (state.activeTurn !== turn) {
      return;
    }
    setSseState("补齐中");
    var sessionId = turn.sessionId;
    apiFetch(
      "/api/sessions/" +
        encodeURIComponent(sessionId) +
        "?after_seq=" +
        state.lastSeq
    ).then(function (result) {
      if (state.activeTurn !== turn) {
        return;
      }
      if (result.ok && result.data && result.data.events) {
        result.data.events.forEach(function (event) {
          handleLiveEvent(event, turn);
        });
      }
      if (state.activeTurn !== turn || turn.terminalSeen) {
        return;
      }
      var url =
        "/api/sessions/" +
        encodeURIComponent(sessionId) +
        "/events/stream?after_seq=" +
        state.lastSeq;
      var source = new EventSource(url);
      turn.source = source;
      source.onmessage = function (message) {
        try {
          handleLiveEvent(JSON.parse(message.data), turn);
        } catch (err) { /* 坏帧丢弃 */ }
      };
      source.onerror = function () {
        if (state.activeTurn !== turn) {
          source.close();
          return;
        }
        if (turn.terminalSeen) {
          source.close();
          finishTurn(turn);
          return;
        }
        if (source.readyState === EventSource.CLOSED) {
          /* 连接被拒绝（如会话已删）且浏览器不再自动重连：结束轮次，
           * 避免"重连中"与禁用的输入区永久锁死（需刷新页面）。 */
          appendLocalNotice("事件流已关闭，无法继续接收本轮事件。");
          finishTurn(turn);
          return;
        }
        setSseState("重连中");
      };
    });
  }

  function finishTurn(turn) {
    if (state.activeTurn !== turn) {
      return;
    }
    state.activeTurn = null;
    if (turn.source) {
      turn.source.close();
      turn.source = null;
    }
    setSseState("未连接");
    setCurrentAgent(null);
    setComposerEnabled(state.sessionId !== null);
    loadSessions(); // lifecycle 已更新（waiting_input/passed/…）
  }

  /* ---- 任务控制：取消（FEAT-005，§8）---- */

  function cancelTurn() {
    var turn = state.activeTurn;
    if (!turn || !state.sessionId) {
      return;
    }
    cancelBtn.disabled = true; // 防重复点击；轮次由 control 终态事件结束
    setSseState("取消请求中");
    fetch(
      "/api/sessions/" + encodeURIComponent(state.sessionId) + "/control",
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ control: "cancel" }),
      }
    )
      .then(function (resp) {
        if (resp.ok) {
          /* accepted / no_active_turn：确认状态经事件流（kind=control）
           * 回流渲染，前端不本地伪造"已取消"终态。 */
          return;
        }
        return resp
          .json()
          .catch(function () { return null; })
          .then(function (detail) {
            appendLocalNotice(
              "取消失败：" +
                ((detail && detail.detail) || "HTTP " + resp.status)
            );
            setSseState("运行中");
            cancelBtn.disabled = false;
          });
      })
      .catch(function () {
        appendLocalNotice("取消请求发送失败，请重试。");
        setSseState("运行中");
        cancelBtn.disabled = false;
      });
  }

  /* 本地提示气泡（非落库事件，仅浏览器内即时反馈）。 */
  function appendLocalNotice(text) {
    var notice = document.createElement("div");
    notice.className = "chat-item chat-item-local";
    var who = document.createElement("span");
    who.className = "chat-item-role";
    who.textContent = "提示";
    var body = document.createElement("div");
    body.className = "chat-item-text";
    body.textContent = text;
    notice.appendChild(who);
    notice.appendChild(body);
    chatHistory.appendChild(notice);
    chatHistory.scrollTop = chatHistory.scrollHeight;
  }

  sendBtn.addEventListener("click", sendMessage);
  cancelBtn.addEventListener("click", cancelTurn);
  chatInput.addEventListener("keydown", function (event) {
    if (event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
      event.preventDefault();
      sendMessage();
    }
  });

  uploadBtn.addEventListener("click", function () {
    uploadInput.click();
  });
  uploadInput.addEventListener("change", function () {
    uploadFiles(uploadInput.files);
    uploadInput.value = "";
  });
  workspaceRefresh.addEventListener("click", renderWorkspace);

  newSessionBtn.addEventListener("click", createSession);

  /* ---- 启动：build-types（文件需求清单）→ 会话列表 → 默认选中 ---- */

  apiFetch("/api/build-types").then(function (result) {
    state.buildTypes = result.ok ? result.data : null;
    return loadSessions();
  }).then(function () {
    if (state.sessions.length) {
      selectSession(state.sessions[0].session_id);
    } else {
      renderChatHistory(null, []);
      renderWorkspace();
    }
  });
})();
