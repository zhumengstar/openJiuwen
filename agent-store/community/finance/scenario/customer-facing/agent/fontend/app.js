(() => {
  "use strict";

  const STORAGE_KEY = "mobile-banking-assistant.workspace.v2";
  const MAX_CONVERSATIONS = 20;
  const statusText = {
    COMPLETED: "已完成",
    NEED_USER: "待输入",
    FAILED: "失败",
    REJECTED: "已拒绝",
    CANCELLED: "已取消",
    PENDING: "处理中",
    STREAMING: "生成中"
  };

  const elements = {
    conversationList: document.getElementById("conversationList"),
    conversationTitle: document.getElementById("conversationTitle"),
    conversationId: document.getElementById("conversationId"),
    copilotChatRoot: document.getElementById("copilotChatRoot"),
    newConversation: document.getElementById("newConversation"),
    resetConversation: document.getElementById("resetConversation"),
    serviceState: document.getElementById("serviceState"),
    requestState: document.getElementById("requestState"),
    evidenceStatus: document.getElementById("evidenceStatus"),
    runSummary: document.getElementById("runSummary"),
    evidenceList: document.getElementById("evidenceList"),
    evidenceToggle: document.getElementById("evidenceToggle"),
    evidenceClose: document.getElementById("evidenceClose"),
    sidebarOpen: document.getElementById("sidebarOpen"),
    sidebarClose: document.getElementById("sidebarClose"),
    mobileScrim: document.getElementById("mobileScrim"),
    toast: document.getElementById("toast"),
    demoCasePanel: document.getElementById("demoCasePanel")
  };

  const state = loadState();
  if (window.matchMedia("(max-width: 720px)").matches) {
    const conversation = newConversationRecord();
    state.conversations.unshift(conversation);
    state.conversations = state.conversations.slice(0, MAX_CONVERSATIONS);
    state.activeId = conversation.id;
  }
  let busy = false;
  let copilotReady = false;
  let toastTimer = null;
  let latestEvidence = null;

  function createId() {
    if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
      return globalThis.crypto.randomUUID();
    }
    return `conv-${Date.now()}-${Math.random().toString(16).slice(2)}`;
  }

  function newConversationRecord() {
    return {
      id: createId(),
      title: "新会话",
      updatedAt: Date.now(),
      messages: [],
      evidence: null
    };
  }

  function loadState() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY)
        || localStorage.getItem("mobile-banking-assistant.workspace.v1");
      const parsed = raw ? JSON.parse(raw) : null;
      if (parsed && Array.isArray(parsed.conversations) && parsed.conversations.length) {
        return {
          conversations: parsed.conversations.slice(0, MAX_CONVERSATIONS).map(item => ({
            id: item.id,
            title: item.title || "新会话",
            updatedAt: item.updatedAt || Date.now(),
            messages: Array.isArray(item.messages) ? item.messages : [],
            evidence: item.evidence && typeof item.evidence === "object" ? item.evidence : null
          })),
          activeId: parsed.conversations.some(item => item.id === parsed.activeId)
            ? parsed.activeId : parsed.conversations[0].id
        };
      }
    } catch (ignored) {
      // ignore damaged cache
    }
    const conversation = newConversationRecord();
    return { conversations: [conversation], activeId: conversation.id };
  }

  function compactWorkspace(maxConversations, maxMessages, keepActiveEvidence) {
    return {
      activeId: state.activeId,
      conversations: state.conversations.slice(0, maxConversations).map(conversation => ({
        ...conversation,
        messages: (conversation.messages || []).slice(-maxMessages),
        evidence: keepActiveEvidence && conversation.id === state.activeId
          ? conversation.evidence : null
      }))
    };
  }

  function persist() {
    const candidates = [
      state,
      compactWorkspace(MAX_CONVERSATIONS, 80, true),
      compactWorkspace(MAX_CONVERSATIONS, 80, false),
      compactWorkspace(10, 40, false),
      compactWorkspace(5, 20, false)
    ];
    localStorage.removeItem("mobile-banking-assistant.workspace.v1");
    for (const candidate of candidates) {
      try {
        localStorage.setItem(STORAGE_KEY, JSON.stringify(candidate));
        if (candidate !== state) {
          state.conversations = candidate.conversations;
        }
        return;
      } catch (error) {
        if (error?.name !== "QuotaExceededError") {
          console.warn("Failed to persist workspace", error);
          return;
        }
      }
    }
    console.warn("Workspace cache exceeds browser storage quota");
  }

  function cloneJson(value) {
    try {
      return JSON.parse(JSON.stringify(value));
    } catch (ignored) {
      return undefined;
    }
  }

  function captureTranscript(threadId) {
    const id = threadId || state.activeId;
    const conversation = state.conversations.find((item) => item.id === id);
    const next = window.MbaCopilot?.getMessages?.() || [];
    if (!conversation) return;
    // CopilotKit connectAgent() briefly empties the in-memory agent. Do not
    // let that wipe a transcript we already persisted for this thread.
    if (next.length === 0 && (conversation.messages || []).length > 0) {
      return;
    }
    conversation.messages = next;
    if ((!conversation.title || conversation.title === "新会话") && next.length) {
      const firstUser = next.find((message) => (
        message.role === "user" && typeof message.content === "string" && message.content.trim()
      ));
      if (firstUser) conversation.title = firstUser.content.trim().slice(0, 24);
    }
    conversation.updatedAt = Date.now();
    persist();
  }

  function isUsefulEvidence(payload) {
    if (!payload || typeof payload !== "object") return false;
    if (Array.isArray(payload.pipeline_steps) && payload.pipeline_steps.length) return true;
    if (Array.isArray(payload.execution_evidence) && payload.execution_evidence.length) return true;
    if (payload.trace_id || payload.traceId) return true;
    if (payload.interaction) return true;
    const status = String(payload.status || "");
    if (status && status !== "PENDING") return true;
    return Boolean(String(payload.content || "").trim());
  }

  function sanitizeEvidence(payload) {
    const cloned = cloneJson(payload);
    if (!cloned || typeof cloned !== "object") return null;
    if (Array.isArray(cloned.pipeline_steps)) cloned.pipeline_steps = cloned.pipeline_steps.slice(-80);
    if (Array.isArray(cloned.execution_evidence)) cloned.execution_evidence = cloned.execution_evidence.slice(-80);
    return cloned;
  }

  function captureEvidence(threadId, payload) {
    const id = threadId || state.activeId;
    const conversation = state.conversations.find((item) => item.id === id);
    if (!conversation) return;
    const next = sanitizeEvidence(payload);
    if (!isUsefulEvidence(next)) return;
    conversation.evidence = next;
    conversation.updatedAt = Date.now();
    persist();
  }

  function restoreEvidence(conversation) {
    const stored = conversation && conversation.evidence;
    latestEvidence = isUsefulEvidence(stored) ? stored : null;
  }

  function isFreshConversation(conversation) {
    if (!conversation) return true;
    return !(conversation.messages || []).length && (!conversation.title || conversation.title === "新会话");
  }

  function setDemoCasePanelVisible(visible) {
    if (!elements.demoCasePanel) return;
    elements.demoCasePanel.classList.toggle("is-hidden", !visible);
    // 空会话 = 用户视角负一屏；有对话后回到工作台壳
    document.body.classList.toggle("mba-user-home", !!visible);
    if (visible) renderHeader();
    decorateComposer();
  }

  function syncDemoCaseButtons() {
    elements.demoCasePanel?.querySelectorAll("button[data-needs-copilot='1']").forEach((button) => {
      button.disabled = !copilotReady;
    });
  }

  function shuffleInPlace(items) {
    for (let i = items.length - 1; i > 0; i -= 1) {
      const j = Math.floor(Math.random() * (i + 1));
      const tmp = items[i];
      items[i] = items[j];
      items[j] = tmp;
    }
    return items;
  }

  // Catalog-driven welcome chips (card-system §suggestions). Refresh each load.
  function pickWelcomeSuggestions(catalog, limit = 5) {
    const byGroup = [];
    const rest = [];
    (catalog.groups || []).forEach((group) => {
      const cases = shuffleInPlace((group.cases || []).filter((item) => item?.title && item?.query));
      if (!cases.length) return;
      byGroup.push({ title: cases[0].title, message: cases[0].query });
      cases.slice(1).forEach((item) => rest.push({ title: item.title, message: item.query }));
    });
    shuffleInPlace(rest);
    const picked = byGroup.concat(rest).slice(0, limit);
    return shuffleInPlace(picked);
  }

  function applyWelcomeSuggestions(catalog) {
    const suggestions = pickWelcomeSuggestions(catalog, 5);
    if (!suggestions.length) return;
    window.__MBA_WELCOME_SUGGESTIONS__ = suggestions;
  }


  // 界面层：空会话入口壳（只发问句）。持仓/方案/办理结果一律等智能体回包，由 Copilot/AG-UI 渲染。
  let maturityHomeCatalog = null;
  let homeClock = null;

  function careGreeting(now = new Date()) {
    const hour = now.getHours();
    if (hour < 6) return "夜深了，注意休息";
    if (hour < 11) return "早上好，出门记得添衣";
    if (hour < 14) return "中午好，记得按时吃饭";
    if (hour < 18) return "下午好，坐久了活动一下";
    if (hour < 22) return "晚上好，今天辛苦了";
    return "夜深了，注意休息";
  }

  async function sendDemoQuery(query, title) {
    const q = String(query || "").trim();
    if (!q || !window.MbaCopilot?.send) {
      showToast("对话尚未就绪，请稍后再试");
      return;
    }
    setDemoCasePanelVisible(false);
    const conversation = currentConversation();
    if (conversation) {
      conversation.title = title || q;
      conversation.updatedAt = Date.now();
      persist();
      render();
    }
    await window.MbaCopilot.send(q);
    // 已进入对话：面板保持收起，结果区只显示智能体回包渲染
    setDemoCasePanelVisible(false);
  }

  const QUICK_ICONS = {
    account: '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="6" width="18" height="12" rx="2" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M3 10h18" fill="none" stroke="currentColor" stroke-width="1.6"/><circle cx="16.5" cy="14" r="1.2" fill="currentColor"/></svg>',
    transfer: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 8h11M15 5l3 3-3 3M17 16H6M9 13l-3 3 3 3" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/></svg>',
    wealth: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 18V9l5 3 5-6 6 8" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/><path d="M4 18h16" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg>',
    deposit: '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4" y="5" width="16" height="14" rx="2" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M8 9h8M8 12h5" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/><circle cx="15.5" cy="14.5" r="1.3" fill="currentColor"/></svg>',
    more: '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="6" cy="12" r="1.5" fill="currentColor"/><circle cx="12" cy="12" r="1.5" fill="currentColor"/><circle cx="18" cy="12" r="1.5" fill="currentColor"/></svg>'
  };

  function normalizeQuickItem(item) {
    if (Array.isArray(item)) {
      return { label: item[0], query: item[1], icon: "more" };
    }
    return {
      label: item?.label || item?.query || "",
      query: item?.query || "",
      icon: item?.icon || "more",
      ai: Boolean(item?.ai)
    };
  }

  function emphasizeTitle(title, tone) {
    const wrap = element("span", "mba-event-card__title mba-event-stack__text");
    const text = String(title || "");
    const cut = text.indexOf("，");
    if (cut < 0) {
      wrap.textContent = text;
      return wrap;
    }
    wrap.append(document.createTextNode(text.slice(0, cut + 1)));
    wrap.append(element("span", `mba-em mba-em--${tone === "warn" ? "warn" : "info"}`, text.slice(cut + 1)));
    return wrap;
  }

  function renderMaturityHome(root, home, catalog) {
    root.replaceChildren();
    const shell = element("div", "mba-fin-home");

    const header = element("div", "mba-fin-home__greet");
    const greetText = element("div", "mba-fin-home__greet-text");
    clearInterval(homeClock);
    const greetStrong = element("strong", "", careGreeting());
    greetStrong.title = "打开会话列表";
    greetStrong.addEventListener("click", () => document.getElementById("sidebarOpen")?.click());
    greetText.append(greetStrong);
    homeClock = setInterval(() => {
      greetStrong.textContent = careGreeting();
    }, 60000);
    const tools = element("div", "mba-fin-home__tools");
    tools.innerHTML = `
      <button type="button" class="mba-fin-home__icon-btn" aria-label="搜索" title="搜索">
        <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="11" cy="11" r="6.5" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M16.2 16.2 20 20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg>
      </button>
      <button type="button" class="mba-fin-home__icon-btn" aria-label="设置" title="设置">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M9.2 3.8h5.6l.9 2.2 2.3.8 1.6 1.9-1.1 2.1.3 2.4-1.9 1.5-.8 2.3-2.2.9-1.5 1.9H9.8L8.3 17.9l-2.3-.9-1.5-1.9-1.9-1.5.3-2.4L2 8.7l1.6-1.9 2.3-.8.9-2.2Z" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round"/><circle cx="12" cy="12" r="2.6" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>
      </button>`;
    header.append(greetText, tools);
    tools.querySelector('[aria-label="搜索"]')?.addEventListener("click", () => {
      const input = document.querySelector(".copilot-chat-root textarea, .copilot-chat-root [contenteditable='true']");
      if (input) input.focus();
    });
    tools.querySelector('[aria-label="设置"]')?.addEventListener("click", () => {
      document.getElementById("sidebarOpen")?.click();
    });
    shell.append(header);

    const quick = element("div", "mba-fin-quick");
    (home.quick || []).forEach((raw) => {
      const item = normalizeQuickItem(raw);
      const btn = element("button", "mba-fin-quick__item");
      btn.type = "button";
      btn.dataset.needsCopilot = "1";
      btn.disabled = !copilotReady;
      if (item.ai) btn.classList.add("is-ai");
      const icon = element("span", "mba-fin-quick__icon");
      icon.innerHTML = QUICK_ICONS[item.icon] || QUICK_ICONS.more;
      if (item.ai) icon.append(element("span", "mba-fin-quick__ai", "AI"));
      btn.append(icon, element("span", "mba-fin-quick__label", item.label));
      btn.addEventListener("click", () => sendDemoQuery(item.query, item.label));
      quick.append(btn);
    });
    shell.append(quick);

    function mountGuessSection(title, eventList, hint) {
    const guess = element("section", "mba-guess");
    const guessTitle = element("h2", "mba-guess__title", title);
    guessTitle.insertAdjacentHTML("beforeend", '<span class="mba-guess__spark" aria-hidden="true"><svg viewBox="0 0 16 16"><path d="M8 1.2 9.1 6 14 7.2 9.1 8.4 8 13.2 6.9 8.4 2 7.2 6.9 6Z" fill="currentColor"/></svg></span>');
    guess.append(guessTitle);
    if (hint) guess.append(element("p", "mba-muted", hint));

    const events = eventList;
    const deck = element("div", "mba-event-deck");
    let openIndex = events.findIndex((ev) => ev && ev.expanded);
    const cards = [];

    function applyOpen() {
      cards.forEach((card, i) => {
        const open = i === openIndex;
        card.classList.toggle("is-open", open);
        card.classList.toggle("is-folded", !open);
        const head = card.querySelector(".mba-event-card__head");
        const chev = card.querySelector(".mba-event-card__chev");
        if (head) head.setAttribute("aria-expanded", open ? "true" : "false");
        if (chev) chev.textContent = open ? "⌄" : "›";
        const wrap = card.querySelector(".mba-event-card__body");
        if (wrap) {
          wrap.toggleAttribute("inert", !open);
          wrap.setAttribute("aria-hidden", open ? "false" : "true");
        }
      });
    }
    function setOpen(next) {
      openIndex = next === openIndex ? -1 : next;
      applyOpen();
    }

    events.forEach((ev, index) => {
      const tone = ev.tone || "info";
      const q = ev.query || "理财到期怎么办";
      const shortTitle = ev.titleShort || ev.title || "事件详情";
      const card = element("article", `mba-event-card mba-event-card--${tone}`);
      const head = element("button", "mba-event-card__head");
      head.type = "button";
      head.setAttribute("aria-expanded", "false");
      head.append(
        element("span", "mba-event-card__dot"),
        emphasizeTitle(ev.title || "理财产品即将到期，已生成安排方案", tone),
        Object.assign(element("span", "mba-event-card__chev"), { textContent: "›" })
      );
      head.addEventListener("click", () => setOpen(index));
      card.append(head);

      const body = element("div", "mba-event-card__body");
      if (ev.amount || ev.liveBalance) {
        const amountRow = element("div", "mba-event-card__amount-row");
        const amountLine = element("div", "mba-event-card__amount-line");
        const initial = ev.liveBalance ? "查询中" : ev.amount;
        const amountEl = element("div", "mba-event-card__amount", initial);
        if (ev.liveBalance) {
          amountEl.dataset.liveBalance = "1";
          amountEl.dataset.shown = initial;
        }
        const eye = element("button", "mba-event-card__eye");
        eye.type = "button";
        eye.setAttribute("aria-label", "切换金额可见");
        eye.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2 12s3.5-6 10-6 10 6 10 6-3.5 6-10 6S2 12 2 12Z" fill="none" stroke="currentColor" stroke-width="1.5"/><circle cx="12" cy="12" r="2.5" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>';
        let hidden = false;
        eye.addEventListener("click", (e) => {
          e.stopPropagation();
          hidden = !hidden;
          amountEl.dataset.hidden = hidden ? "1" : "";
          amountEl.textContent = hidden ? "••••••" : (amountEl.dataset.shown || ev.amount || "查询中");
        });
        amountLine.append(amountEl, eye);
        amountRow.append(amountLine);
        if (ev.meta) amountRow.append(element("div", "mba-event-card__meta", ev.meta));
        body.append(amountRow);
      } else if (ev.meta) {
        body.append(element("div", "mba-event-card__meta", ev.meta));
      }
      if (ev.insight) {
        const insight = element("div", "mba-event-card__insight");
        insight.append(element("span", "mba-event-card__ai", "AI"));
        insight.append(element("p", "", ev.insight));
        body.append(insight);
      }
      const actions = element("div", "mba-event-card__actions");
      const cta = element("button", "mba-event-card__cta", ev.label || "查看详情");
      cta.type = "button";
      cta.dataset.needsCopilot = "1";
      cta.disabled = !copilotReady;
      cta.addEventListener("click", () => sendDemoQuery(q, shortTitle));
      const feedback = element("div", "mba-event-card__feedback");
      feedback.innerHTML = `
        <button type="button" class="mba-event-card__fb" aria-label="有用" title="有用" aria-pressed="false">
          <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M8 10v10H5.8A1.8 1.8 0 0 1 4 18.2V12a2 2 0 0 1 2-2h2Zm3 10h5.4a2 2 0 0 0 1.9-1.5l1.5-6A1.6 1.6 0 0 0 18.3 10H13l.8-3.4A1.8 1.8 0 0 0 12.1 4L8 10v10Z" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round"/></svg>
        </button>
        <button type="button" class="mba-event-card__fb" aria-label="无用" title="无用" aria-pressed="false">
          <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16 14V4h2.2A1.8 1.8 0 0 1 20 5.8V12a2 2 0 0 1-2 2h-2Zm-3-10H7.6a2 2 0 0 0-1.9 1.5l-1.5 6A1.6 1.6 0 0 0 5.7 14H11l-.8 3.4A1.8 1.8 0 0 0 11.9 20L16 14V4Z" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round"/></svg>
        </button>`;
      const fbBtns = [...feedback.querySelectorAll(".mba-event-card__fb")];
      fbBtns.forEach((btn) => {
        btn.addEventListener("click", (e) => {
          e.stopPropagation();
          const useful = btn.getAttribute("aria-label") === "有用";
          fbBtns.forEach((b) => b.setAttribute("aria-pressed", "false"));
          btn.setAttribute("aria-pressed", "true");
          sendDemoQuery(useful ? `这条「${shortTitle}」有用` : `这条「${shortTitle}」没用`, shortTitle);
        });
      });
      actions.append(cta, feedback);
      body.append(actions);
      const bodyWrap = element("div", "mba-event-card__body");
      body.className = "mba-event-card__body-inner";
      bodyWrap.append(body);
      card.append(bodyWrap);
      cards.push(card);
      deck.append(card);
    });
    guess.append(deck);
    applyOpen();
    return guess;
    }

    const guessEvents = (() => {
      if (Array.isArray(home.events) && home.events.length) return home.events;
      const list = [];
      if (home.primary) list.push({ ...home.primary, expanded: true });
      (home.secondary || []).forEach((item) => list.push(item));
      return list.length ? list : [{}];
    })();
    shell.append(mountGuessSection("猜您所需", guessEvents, home.hint));

    if ((home.stats || []).length) {
      const stats = element("div", "mba-fin-stats");
      home.stats.forEach((item) => {
        const card = element("button", `mba-fin-stat mba-fin-stat--${item.kind || "assets"}`);
        card.type = "button";
        card.dataset.needsCopilot = "1";
        card.disabled = !copilotReady;
        const labelRow = element("div", "mba-fin-stat__label-row");
        labelRow.append(element("span", "mba-fin-stat__label", item.label || ""));
        let valueEl = element("span", "mba-fin-stat__value", item.value || "—");
        if (item.hideable) {
          const eye = element("button", "mba-fin-stat__eye");
          eye.type = "button";
          eye.setAttribute("aria-label", "切换金额可见");
          eye.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2 12s3.5-6 10-6 10 6 10 6-3.5 6-10 6S2 12 2 12Z" fill="none" stroke="currentColor" stroke-width="1.5"/><circle cx="12" cy="12" r="2.5" fill="none" stroke="currentColor" stroke-width="1.5"/></svg>';
          let hidden = false;
          eye.addEventListener("click", (ev) => {
            ev.stopPropagation();
            hidden = !hidden;
            valueEl.textContent = hidden ? "••••••" : (item.value || "—");
          });
          labelRow.append(eye);
        }
        card.append(labelRow);
        if (item.sub) card.append(element("span", "mba-fin-stat__sub", item.sub));
        card.append(valueEl);
        card.addEventListener("click", () => sendDemoQuery(item.query, item.label || item.sub));
        stats.append(card);
      });
      shell.append(stats);
    }

    if (catalog) {
      const more = element("details", "mba-more-cases");
      more.append(element("summary", "", "更多服务"));
      let filled = false;
      more.addEventListener("toggle", () => {
        if (!more.open || filled) return;
        filled = true;
        const wrap = element("div", "mba-more-cases__body");
        const journey = element("section", "demo-case-group");
        journey.append(element("h3", "", "理财到期旅程"));
        const journeyChips = element("div", "demo-case-chips");
        (home.entries || []).forEach((item) => {
          const button = element("button", "", item.label || item.query);
          button.type = "button";
          button.dataset.needsCopilot = "1";
          button.disabled = !copilotReady;
          button.title = item.query || "";
          button.addEventListener("click", () => sendDemoQuery(item.query, item.title || item.label));
          journeyChips.append(button);
        });
        journey.append(journeyChips);
        wrap.append(journey);
        (catalog.groups || []).forEach((group) => {
          const section = element("section", "demo-case-group");
          section.append(element("h3", "", group.name || ""));
          const chips = element("div", "demo-case-chips");
          (group.cases || []).forEach((item) => {
            const button = element("button", "", item.title || item.query);
            button.type = "button";
            button.dataset.needsCopilot = "1";
            button.disabled = !copilotReady;
            button.title = item.query || "";
            button.addEventListener("click", () => sendDemoQuery(item.query, item.title || item.query));
            chips.append(button);
          });
          section.append(chips);
          wrap.append(section);
        });
        more.append(wrap);
        syncDemoCaseButtons();
      });
      shell.append(more);
    }

    root.append(shell);
    syncDemoCaseButtons();
    if (shell.querySelector("[data-live-balance]")) loadHomeBalance(shell);
  }

  function formatHomeCny(value) {
    const n = Number(value);
    if (!Number.isFinite(n)) return "";
    return "¥" + n.toLocaleString("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  }

  function classIBalanceText(payload) {
    const result = payload && (payload.result || payload);
    const data = (result && (result.result_data || result.data)) || {};
    const rows = []
      .concat(Array.isArray(data.accounts) ? data.accounts : [])
      .concat(Array.isArray(data.items) ? data.items : []);
    const hit = rows.find((row) => row && (row.accountType === "SETTLEMENT_ACCOUNT_I" || /Ⅰ类/.test(String(row.accountName || ""))))
      || rows.find((row) => row && row.availableBalance != null);
    const value = hit ? hit.availableBalance : data.availableBalance;
    return formatHomeCny(value);
  }

  let homeBalanceToken = 0;
  function loadHomeBalance(root) {
    const nodes = [...root.querySelectorAll("[data-live-balance]")];
    if (!nodes.length) return;
    const token = ++homeBalanceToken;
    fetch("/v1/query", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        conversation_id: "home-balance-" + Date.now(),
        message: "查询账户余额",
        stream: false,
        user_id: "home"
      })
    }).then((response) => (response.ok ? response.json() : null))
      .then((payload) => {
        if (token !== homeBalanceToken) return;
        const text = classIBalanceText(payload) || "暂未查到";
        nodes.forEach((el) => {
          el.dataset.shown = text;
          if (el.dataset.hidden !== "1") el.textContent = text;
        });
      })
      .catch(() => {
        if (token !== homeBalanceToken) return;
        nodes.forEach((el) => {
          el.dataset.shown = "暂未查到";
          if (el.dataset.hidden !== "1") el.textContent = "暂未查到";
        });
      });
  }

  function renderDemoCases(catalog) {
    const panel = elements.demoCasePanel;
    if (!panel || !catalog) return;
    // 主动服务首页承接空会话；不再叠一层 Copilot 欢迎 chip
    window.__MBA_WELCOME_SUGGESTIONS__ = [];
    maturityHomeCatalog = catalog.maturityHome || null;
    if (maturityHomeCatalog) renderMaturityHome(panel, maturityHomeCatalog, catalog);
    else {
      // fallback: legacy chips only
      panel.replaceChildren();
      applyWelcomeSuggestions(catalog);
    }
    setDemoCasePanelVisible(isFreshConversation(currentConversation()));
    syncDemoCaseButtons();
    closeOverlays();
  }

  function loadDemoCases() {
    fetch("/demo-cases.json?v=hitl-ix-54")
      .then((response) => (response.ok ? response.json() : null))
      .then((catalog) => {
        if (catalog) renderDemoCases(catalog);
      })
      .catch(() => {
        // keep empty homepage if catalog is unavailable
      });
  }

  function currentConversation() {
    return state.conversations.find(item => item.id === state.activeId);
  }

  function decorateComposer() {
    const input = document.querySelector(".copilotKitInput");
    if (!input) return false;
    if (input.querySelector(".mba-composer-mic")) return true;
    const mic = element("button", "mba-composer-mic");
    mic.type = "button";
    mic.setAttribute("aria-label", "语音");
    mic.title = "语音";
    mic.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="9" y="3" width="6" height="11" rx="3" fill="none" stroke="currentColor" stroke-width="1.7"/><path d="M6.5 11a5.5 5.5 0 0 0 11 0M12 16.5V20M9 20h6" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"/></svg>`;
    mic.addEventListener("click", () => input.querySelector("textarea")?.focus());
    const field = input.querySelector("textarea");
    if (field) field.placeholder = "请输入问题…";
    const plus = input.querySelector(".mba-composer-plus");
    if (document.body.classList.contains("mba-user-home")) {
      if (!plus) {
        const extra = element("button", "mba-composer-plus");
        extra.type = "button";
        extra.setAttribute("aria-label", "更多");
        extra.title = "更多";
        extra.textContent = "+";
        extra.addEventListener("click", () => field?.focus());
        input.append(extra);
      }
    } else {
      plus?.remove();
    }
    input.append(mic);
    return true;
  }

  function remountCopilot() {
    if (!window.MbaCopilot || !elements.copilotChatRoot) return;
    const conversation = currentConversation();
    const threadId = conversation?.id || state.activeId;
    const live = window.__mbaCopilotAgent;
    // Same thread: unmount+mount wipes CopilotChat (HITL 先看产品 went blank).
    if (live && String(live.threadId || "") === String(threadId || "")) {
      let tries = 0;
      const tick = () => {
        if (decorateComposer() || tries > 20) return;
        tries += 1;
        requestAnimationFrame(tick);
      };
      requestAnimationFrame(tick);
      return;
    }
    if (window.__mbaSendInFlight && live) return;
    if (window.MbaCopilot.unmount) {
      window.MbaCopilot.unmount();
    }
    window.MbaCopilot.mount(elements.copilotChatRoot, {
      threadId,
      queryUrl: "/v1/query",
      messages: conversation?.messages || []
    });
    let tries = 0;
    const tick = () => {
      if (decorateComposer() || tries > 20) return;
      tries += 1;
      requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
  }

  function syncCopilotThread() {
    remountCopilot();
  }

  function mountCopilot() {
    remountCopilot();
    copilotReady = Boolean(window.MbaCopilot?.send);
    syncDemoCaseButtons();
  }

  function setCurrentConversation(id) {
    if (busy || !state.conversations.some(item => item.id === id)) return;
    captureTranscript();
    state.activeId = id;
    persist();
    restoreEvidence(currentConversation());
    render();
    syncCopilotThread();
    setDemoCasePanelVisible(isFreshConversation(currentConversation()));
    closeOverlays();
  }

  function createConversation() {
    if (busy) return;
    captureTranscript();
    const conversation = newConversationRecord();
    state.conversations.unshift(conversation);
    state.conversations = state.conversations.slice(0, MAX_CONVERSATIONS);
    state.activeId = conversation.id;
    persist();
    restoreEvidence(conversation);
    render();
    syncCopilotThread();
    setDemoCasePanelVisible(true);
    closeOverlays();
  }

  function formatTime(timestamp) {
    return new Intl.DateTimeFormat("zh-CN", {
      hour: "2-digit",
      minute: "2-digit",
      hour12: false
    }).format(new Date(timestamp));
  }

  function shortId(id) {
    if (!id) return "-";
    return id.length > 18 ? `${id.slice(0, 8)}…${id.slice(-6)}` : id;
  }

  function externalLink(href, label, className = "evidence-link") {
    const anchor = document.createElement("a");
    anchor.className = className;
    anchor.href = href;
    anchor.target = "_blank";
    anchor.rel = "noopener noreferrer";
    anchor.textContent = label;
    anchor.addEventListener("click", event => event.stopPropagation());
    return anchor;
  }

  function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function render() {
    renderConversationList();
    renderHeader();
    renderEvidence(latestEvidence);
  }

  function renderConversationList() {
    elements.conversationList.replaceChildren();
    [...state.conversations]
      .sort((a, b) => b.updatedAt - a.updatedAt)
      .forEach(conversation => {
        const button = element("button", "conversation-item");
        button.type = "button";
        if (conversation.id === state.activeId) button.classList.add("active");
        button.addEventListener("click", () => setCurrentConversation(conversation.id));

        const avatar = element("span", "conversation-avatar", "会");
        avatar.setAttribute("aria-hidden", "true");
        const copy = element("span", "conversation-copy");
        const hasTurns = (conversation.messages || []).length > 0 || conversation.title !== "新会话";
        copy.append(
          element("strong", "", conversation.title || "新会话"),
          element("span", "", hasTurns ? formatTime(conversation.updatedAt) : "未开始")
        );
        button.append(avatar, copy);
        elements.conversationList.append(button);
      });
  }

  function renderHeader() {
    const conversation = currentConversation();
    const onHome = document.body.classList.contains("mba-user-home");
    elements.conversationTitle.textContent = onHome
      ? ""
      : (conversation.title || "新会话");
    elements.conversationId.textContent = conversation.id;
    elements.conversationId.dataset.fullId = conversation.id;
  }

  function normalizeSnapshot(snapshot) {
    if (!snapshot || typeof snapshot !== "object") return null;
    const assistant = snapshot.assistant && typeof snapshot.assistant === "object"
      ? snapshot.assistant : null;
    const content = snapshot.content != null
      ? snapshot.content
      : (assistant && assistant.content != null ? assistant.content : "");
    const pending = snapshot.pendingToolCall || snapshot.pending_tool_call || null;
    return Object.assign({}, snapshot, {
      content: content == null ? "" : String(content),
      status: snapshot.status || (snapshot.interaction ? "NEED_USER" : snapshot.status),
      agent_id: snapshot.agent_id || snapshot.agentId || "agent.mobile-banking-assistant",
      pendingToolCallId: (pending && pending.toolCallId) || snapshot.pendingToolCallId || null,
      execution_evidence: Array.isArray(snapshot.execution_evidence)
        ? snapshot.execution_evidence
        : (Array.isArray(snapshot.executionEvidence) ? snapshot.executionEvidence : []),
      pipeline_steps: Array.isArray(snapshot.pipeline_steps)
        ? snapshot.pipeline_steps
        : (Array.isArray(snapshot.pipelineSteps) ? snapshot.pipelineSteps : [])
    });
  }

  function touchConversationTitle(text) {
    const conversation = currentConversation();
    if (!conversation) return;
    conversation.updatedAt = Date.now();
    if (conversation.title === "新会话" && text) {
      conversation.title = String(text).trim().slice(0, 22) || "新会话";
    }
    state.conversations.sort((a, b) => b.updatedAt - a.updatedAt);
    persist();
    renderConversationList();
    renderHeader();
  }

  function formatDuration(ms) {
    const value = Number(ms);
    if (!Number.isFinite(value) || value < 0) return "";
    if (value < 1000) return `${Math.round(value)}ms`;
    if (value < 10_000) return `${(value / 1000).toFixed(2)}s`;
    return `${(value / 1000).toFixed(1)}s`;
  }

  function resolveAgentId(record, fallback) {
    return record?.agentId || record?.agent_id || record?.ownerAgentId || record?.owner_agent_id
      || fallback || "";
  }

  function appendEvidenceHeader(item, title, durationMs, agentId) {
    const head = element("div", "evidence-item-head");
    head.append(element("strong", "", title));
    const label = formatDuration(durationMs);
    if (label) head.append(element("em", "evidence-latency", label));
    item.append(head);
    if (agentId) {
      const agent = element("div", "evidence-agent");
      agent.append(element("span", "evidence-agent-label", "Agent"), element("code", "", String(agentId)));
      item.append(agent);
    }
  }

  function renderEvidence(payload) {
    elements.runSummary.replaceChildren();
    elements.evidenceList.replaceChildren();

    // Render working memory block
    const wmBlock = document.getElementById("workingMemoryBlock");
    const wmContent = document.getElementById("workingMemoryContent");
    wmContent.replaceChildren();
    wmBlock.style.display = "";
    const wm = payload && payload.working_memory;
    if (wm && typeof wm === "object" && Object.keys(wm).length) {
      Object.entries(wm).forEach(([k, v]) => {
        const row = document.createElement("div");
        row.className = "wm-row";
        row.append(
          Object.assign(document.createElement("span"), { className: "wm-key", textContent: k }),
          Object.assign(document.createElement("span"), { className: "wm-val", textContent: String(v) })
        );
        wmContent.append(row);
      });
    } else {
      const empty = document.createElement("div");
      empty.className = "wm-empty";
      empty.textContent = "暂无工作记忆";
      wmContent.append(empty);
    }

    if (!payload) {
      elements.evidenceStatus.textContent = "暂无执行";
      elements.runSummary.append(
        summaryCell("Agent", "-"),
        summaryCell("状态", "-"),
        summaryCell("Task", "-"),
        summaryCell("Trace", "-"),
        summaryCell("总耗时", "-")
      );
      elements.evidenceList.append(element("div", "evidence-empty", "等待首个执行结果"));
      return;
    }

    elements.evidenceStatus.textContent = statusText[payload.status] || payload.status || "已返回";
    const totalLabel = formatDuration(payload.total_duration_ms
      ?? payload.metadata?.totalDurationMs
      ?? payload.metadata?.total_duration_ms);
    elements.runSummary.append(
      summaryCell("Agent", payload.agent_id || "-", { title: payload.agent_id || "-" }),
      summaryCell("状态", statusText[payload.status] || payload.status || "-"),
      summaryCell("Task", payload.task_id || "-", { title: payload.task_id || "-" }),
      summaryCell("Trace", shortId(payload.trace_id), {
        title: payload.trace_id || "-"
      }),
      summaryCell("总耗时", totalLabel || "-")
    );

    const reflectionAttempts = Number(
      payload.reflectionAttempts
      ?? payload.metadata?.reflectionAttempts
      ?? 0
    );
    if (reflectionAttempts > 0) {
      elements.runSummary.append(
        summaryCell("反思轮次", String(reflectionAttempts))
      );
    }

    const pipeline = Array.isArray(payload.pipeline_steps) && payload.pipeline_steps.length
      ? payload.pipeline_steps
      : (Array.isArray(payload.execution_evidence) ? payload.execution_evidence.filter(item => item.stage) : []);
    const evidence = Array.isArray(payload.execution_evidence) ? payload.execution_evidence : [];
    // Leaf tool rows only — staged / nestedAgent child pipelines already appear in pipeline_steps.
    const nestedAgentIds = new Set(
      pipeline.filter(step => step && step.nestedAgent && step.stage)
        .map(step => resolveAgentId(step, "")).filter(Boolean)
    );
    const executable = evidence.filter(item => {
      if (item.stage) return false;
      if (!(item.capabilityId || item.ownerAgentId || item.adapter)) return false;
      // Hide bare A2A hop markers when the child pipeline is already nested under execution.
      const id = resolveAgentId(item, "");
      if ((item.adapter === "a2a" || item.nestedAgent) && id && nestedAgentIds.has(id)) return false;
      return true;
    });

    if (!pipeline.length && payload.intent) {
      const intentItem = element("div", "evidence-item");
      appendEvidenceHeader(intentItem, "intent_recognition", null, payload.agent_id);
      intentItem.append(element("span", "", String(payload.intent)));
      elements.evidenceList.append(intentItem);
    }
    if (!pipeline.length && Array.isArray(payload.plan_tasks) && payload.plan_tasks.length) {
      payload.plan_tasks.forEach((task, index) => {
        const item = element("div", "evidence-item");
        const owner = task.ownerAgentId || payload.agent_id;
        appendEvidenceHeader(item, `plan:${task.taskId || index + 1}`, null, owner);
        item.append(element("span", "", `${task.capabilityId || "-"} → ${task.ownerAgentId || "-"}`));
        elements.evidenceList.append(item);
      });
    }

    const stageLabel = {
      load_session: "加载会话",
      resume_gate: "续聊门控",
      intent_switch: "意图跳转",
      intent_recognition: "意图识别",
      semantic_correction: "语义纠错",
      term_normalize: "术语标准化",
      context_enrich: "上下文增强",
      entity_extract: "实体抽取",
      hybrid_recall: "混合召回",
      direct_or_arbitrate: "直达/仲裁",
      task_cardinality: "任务基数",
      fail_safe: "FailSafe",
      product_attribution: "产品归属",
      planning: "任务规划",
      reflection: "结果评估",
      slot_fill: "槽位填充",
      required_inputs: "补槽门控",
      schema_validation: "参数校验",
      confirmation_gate: "确认门控",
      execution: "能力执行"
    };

    if (pipeline.length) {
      const tree = buildCallChainTree(pipeline, payload.agent_id);
      elements.evidenceList.append(renderCallChainTree(tree, stageLabel, payload));
    }

    executable.forEach((record, index) => {
      const item = element("div", "evidence-item");
      const agentId = resolveAgentId(record, payload.agent_id);
      appendEvidenceHeader(item, record.capabilityId || `tool-${index + 1}`,
        record.durationMs ?? record.duration_ms, agentId);
      item.append(element("span", "", record.adapter || record.type || "capability"));
      const tags = element("div", "evidence-tags");
      [record.type, record.adapter, record.attempt ? `attempt ${record.attempt}` : "",
        record.simulated ? "SIMULATED" : ""]
        .filter(Boolean)
        .forEach(value => tags.append(element("span", "evidence-tag", value)));
      item.append(tags);
      elements.evidenceList.append(item);
    });

    if (!pipeline.length && !executable.length && !payload.intent) {
      const item = element("div", `evidence-item ${payload.status === "NEED_USER" ? "interrupt" : ""}`);
      const title = payload.status === "STREAMING"
        ? "streaming"
        : (payload.event_type || (payload.status === "NEED_USER" ? "interaction_required" : "execution_result"));
      appendEvidenceHeader(item, title, null, payload.agent_id);
      const hint = payload.status === "STREAMING"
        ? "流式输出中 / 若长时间停住可刷新会话"
        : (payload.status === "NEED_USER" ? "等待用户输入" : "无能力调用记录");
      item.append(element("span", "", hint));
      elements.evidenceList.append(item);
    }
  }

  function shortAgentLabel(agentId) {
    const id = String(agentId || "");
    if (!id) return "agent";
    const parts = id.split(".");
    return parts[parts.length - 1] || id;
  }

  function stageTitle(step, labels) {
    const stage = step?.stage || "";
    if (stage === "planning" && step.outcome === "replan") {
      return "调整办理计划";
    }
    if (stage === "planning" && step.outcome === "goal_decompose") {
      return "目标分解";
    }
    return labels[stage] || stage || "step";
  }

  function isAgentExecutionStep(step) {
    if (!step || step.stage !== "execution") return false;
    const type = String(step.capabilityType || step.capability_type || "").toUpperCase();
    if (type === "AGENT") return true;
    const cap = String(step.capabilityId || "");
    const owner = String(step.ownerAgentId || "");
    return cap.startsWith("agent.") || owner.startsWith("agent.");
  }

  /** Flatten pipeline_steps → tree: root agent → stages, with nested child agents under execution. */
  function buildCallChainTree(pipeline, rootAgentId) {
    const root = {
      kind: "agent",
      agentId: rootAgentId || "agent.mobile-banking-assistant",
      children: []
    };
    let i = 0;
    let seq = 0;
    while (i < pipeline.length) {
      const step = pipeline[i];
      if (step.nestedAgent) {
        // Orphan nested block (no preceding parent execution match): wrap as agent branch.
        const childAgent = resolveAgentId(step, root.agentId);
        const branch = { kind: "agent", agentId: childAgent, fromExecution: null, children: [] };
        while (i < pipeline.length && pipeline[i].nestedAgent
          && resolveAgentId(pipeline[i], "") === childAgent) {
          seq += 1;
          branch.children.push({ kind: "step", seq, step: pipeline[i], children: [] });
          i += 1;
        }
        root.children.push(branch);
        continue;
      }
      seq += 1;
      const node = { kind: "step", seq, step, children: [] };
      attachIntentPipelineChildren(node, step);
      if (isAgentExecutionStep(step)) {
        const childAgent = resolveAgentId(
          { agentId: step.ownerAgentId || step.capabilityId },
          step.capabilityId
        );
        const branch = {
          kind: "agent",
          agentId: childAgent,
          fromExecution: step,
          children: []
        };
        i += 1;
        while (i < pipeline.length && pipeline[i].nestedAgent
          && resolveAgentId(pipeline[i], "") === childAgent) {
          seq += 1;
          branch.children.push({ kind: "step", seq, step: pipeline[i], children: [] });
          i += 1;
        }
        node.children.push(branch);
        root.children.push(node);
        continue;
      }
      root.children.push(node);
      i += 1;
    }
    return root;
  }

  /** Expand IntentPipeline sub-stages under intent_recognition. */
  function attachIntentPipelineChildren(node, step) {
    const sub = step && (step.intent_pipeline || step.intentPipeline);
    if (!Array.isArray(sub) || !sub.length) return;
    let subSeq = 0;
    sub.forEach(item => {
      if (!item || typeof item !== "object") return;
      subSeq += 1;
      node.children.push({
        kind: "step",
        seq: `${node.seq}.${subSeq}`,
        step: Object.assign({ nestedIntent: true }, item),
        children: []
      });
    });
  }

  function renderCallChainTree(tree, stageLabel, payload) {
    const wrap = element("div", "evidence-tree");
    wrap.append(renderCallChainNode(tree, stageLabel, payload, 0, true));
    return wrap;
  }

  function renderCallChainNode(node, stageLabel, payload, depth, expandedDefault) {
    if (node.kind === "agent") {
      const block = element("div", `evidence-tree-agent depth-${Math.min(depth, 3)}`);
      const head = element("button", "evidence-tree-agent-head", "");
      head.type = "button";
      const open = expandedDefault !== false;
      head.setAttribute("aria-expanded", open ? "true" : "false");
      const chevron = element("span", "evidence-tree-chevron", open ? "▾" : "▸");
      const title = element("strong", "", depth === 0
        ? `入口 · ${shortAgentLabel(node.agentId)}`
        : `子 Agent · ${shortAgentLabel(node.agentId)}`);
      head.append(chevron, title);
      if (node.fromExecution) {
        const dur = formatDuration(node.fromExecution.durationMs ?? node.fromExecution.duration_ms);
        if (dur) head.append(element("em", "evidence-latency", dur));
      }
      block.append(head);
      const agentRow = element("div", "evidence-agent");
      agentRow.append(element("span", "evidence-agent-label", "Agent"), element("code", "", node.agentId));
      block.append(agentRow);

      const children = element("div", `evidence-tree-children ${open ? "" : "collapsed"}`);
      (node.children || []).forEach(child => {
        children.append(renderCallChainNode(child, stageLabel, payload, depth + 1, true));
      });
      if (!(node.children || []).length) {
        children.append(element("div", "evidence-empty", "无子步骤"));
      }
      block.append(children);
      head.addEventListener("click", () => {
        const next = head.getAttribute("aria-expanded") !== "true";
        head.setAttribute("aria-expanded", next ? "true" : "false");
        chevron.textContent = next ? "▾" : "▸";
        children.classList.toggle("collapsed", !next);
      });
      return block;
    }

    const step = node.step || {};
    const nested = Boolean(step.nestedAgent) || Boolean(step.nestedIntent) || depth > 1;
    const item = element("div",
      `evidence-item evidence-tree-step ${nested ? "nested" : ""} ${step.outcome === "preempt" || step.ok === false ? "interrupt" : ""}`);
    const title = `#${node.seq} ${stageTitle(step, stageLabel)}`;
    const detail = [
      step.outcome,
      step.path ? `path=${step.path}` : "",
      step.recallMs != null ? `召回=${step.recallMs}ms` : "",
      step.arbitrationMs != null ? `仲裁=${step.arbitrationMs}ms` : "",
      step.semanticMs != null && Number(step.semanticMs) > 0 ? `semantic=${step.semanticMs}ms` : "",
      step.intentLlmMs != null && Number(step.intentLlmMs) > 0 ? `intentLLM=${step.intentLlmMs}ms` : "",
      step.cardinalityLlmMs != null && Number(step.cardinalityLlmMs) > 0 ? `cardLLM=${step.cardinalityLlmMs}ms` : "",
      formatStreamShort("intent", step.intentStream),
      formatStreamShort("card", step.cardinalityStream),
      formatNormalizedTerms(step.normalizedTerms),
      formatEntities(step.entities),
      step.queryBefore && step.queryAfter && step.queryBefore !== step.queryAfter
        ? `${step.queryBefore} → ${step.queryAfter}` : "",
      step.cardinality ? `card=${step.cardinality}` : "",
      step.capabilityId,
      step.field ? `${step.field}=${step.normalized || step.raw || ""}` : "",
      Array.isArray(step.missing) && step.missing.length ? `缺: ${step.missing.join(",")}` : "",
      step.adapter
    ].filter(Boolean).join(" · ");
    const agentId = resolveAgentId(step, payload.agent_id);
    appendEvidenceHeader(item, title, step.durationMs ?? step.duration_ms, agentId);
    item.append(element("span", "", detail || ""));
    if (step.candidates || step.tasks) {
      const tags = element("div", "evidence-tags");
      // planning.goal_decompose historically put tasks as a count (number); only map arrays.
      const taskRows = Array.isArray(step.tasks) ? step.tasks : [];
      const candidates = step.candidates
        || taskRows.map(t => (t && t.capabilityId) || t).filter(Boolean);
      if (!Array.isArray(step.candidates) && !Array.isArray(step.tasks) && step.tasks != null) {
        tags.append(element("span", "evidence-tag", `tasks=${step.tasks}`));
      }
      (Array.isArray(candidates) ? candidates : []).forEach(value => {
        tags.append(element("span", "evidence-tag", String(value)));
      });
      item.append(tags);
    }
    (node.children || []).forEach(child => {
      item.append(renderCallChainNode(child, stageLabel, payload, depth + 1, true));
    });
    return item;
  }

  function formatStreamShort(label, stream) {
    if (!stream || typeof stream !== "object") return "";
    const parts = [];
    if (stream.ttftMs != null) parts.push(`ttft=${stream.ttftMs}ms`);
    if (stream.avgInterChunkMs != null && Number(stream.chunks) > 1) {
      parts.push(`Δchunk≈${stream.avgInterChunkMs}ms`);
    }
    if (stream.msPerOutputToken != null) parts.push(`≈${stream.msPerOutputToken}ms/tok`);
    if (stream.outputTokens != null) parts.push(`out=${stream.outputTokens}`);
    return parts.length ? `${label}[${parts.join(",")}]` : "";
  }

  function formatNormalizedTerms(terms) {
    if (!terms || typeof terms !== "object") return "";
    const pairs = Object.entries(terms).map(([k, v]) => `${k}→${v}`);
    return pairs.length ? `术语[${pairs.join(", ")}]` : "";
  }

  function formatEntities(entities) {
    if (!entities || typeof entities !== "object") return "";
    const pairs = Object.entries(entities).map(([k, v]) => `${k}=${v}`);
    return pairs.length ? `实体[${pairs.join(", ")}]` : "";
  }

  function summaryCell(label, value, options = {}) {
    const cell = element("div", "summary-cell");
    cell.append(element("span", "", label));
    const text = value == null || value === "" ? "-" : String(value);
    if (options.href && text !== "-") {
      const link = externalLink(options.href, text, "summary-link");
      link.title = options.title || options.href;
      cell.append(link);
    } else {
      const strong = element("strong", "", text);
      strong.title = options.title || text;
      cell.append(strong);
    }
    return cell;
  }

  async function resetCurrentConversation() {
    const conversation = currentConversation();
    if (!conversation || busy) return;
    busy = true;
    elements.requestState.textContent = "重置中";
    try {
      const response = await fetch("/v1/reset_conversation", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ conversation_id: conversation.id })
      });
      if (!response.ok) throw new Error(`重置失败 (${response.status})`);
      conversation.messages = [];
      conversation.evidence = null;
      conversation.title = "新会话";
      conversation.updatedAt = Date.now();
      persist();
      restoreEvidence(conversation);
      showToast("会话已重置");
      // Remount so CopilotChat clears in-memory messages for this thread.
      if (window.MbaCopilot) {
        window.MbaCopilot.unmount();
        mountCopilot();
      }
      setDemoCasePanelVisible(true);
    } catch (error) {
      showToast(error.message || "重置失败");
    } finally {
      busy = false;
      elements.requestState.textContent = "就绪";
      render();
    }
  }

  async function checkHealth() {
    try {
      const response = await fetch("/health", { cache: "no-store" });
      if (!response.ok) throw new Error("offline");
      const health = await response.json();
      elements.serviceState.className = `service-state ${health.agent_loaded ? "healthy" : ""}`;
      elements.serviceState.querySelector("strong").textContent = health.agent_loaded ? "服务正常" : "Agent 初始化中";
      elements.serviceState.querySelector("span:last-child").textContent = health.version || "运行中";
    } catch (ignored) {
      elements.serviceState.className = "service-state offline";
      elements.serviceState.querySelector("strong").textContent = "服务不可用";
      elements.serviceState.querySelector("span:last-child").textContent = "连接失败";
    }
  }

  function showToast(message) {
    clearTimeout(toastTimer);
    elements.toast.textContent = message;
    elements.toast.classList.add("visible");
    toastTimer = setTimeout(() => elements.toast.classList.remove("visible"), 2200);
  }

  function closeOverlays() {
    document.body.classList.remove("sidebar-open", "evidence-open");
  }

  window.addEventListener("mba-agui-snapshot", event => {
    const payload = normalizeSnapshot(event.detail);
    if (!payload) return;
    if (!isUsefulEvidence(payload)) return;
    latestEvidence = payload;
    captureEvidence(state.activeId, payload);
    if (payload.content) {
      captureTranscript();
    }
    renderEvidence(payload);
    renderConversationList();
  });

  window.addEventListener("mba-agui-status", event => {
    const detail = event.detail || {};
    busy = Boolean(detail.busy);
    if (elements.requestState) {
      elements.requestState.textContent = detail.label
        || (busy ? "AG-UI · 运行中" : "就绪");
    }
    if (detail.error) showToast(detail.error);
    // busy hides the homepage catalog; restore when idle if the thread is still fresh
    if (busy) {
      setDemoCasePanelVisible(false);
    } else {
      setDemoCasePanelVisible(isFreshConversation(currentConversation()));
      captureTranscript();
    }
  });

  window.addEventListener("mba-agui-transcript", (event) => {
    const detail = event.detail || {};
    captureTranscript(detail.threadId);
    renderConversationList();
    renderHeader();
  });

  window.addEventListener("mba-hitl-resolved", event => {
    const displayText = event.detail && event.detail.displayText;
    if (displayText) touchConversationTitle(displayText);
  });

  window.addEventListener("mba-toast", event => {
    const message = event.detail && event.detail.message;
    if (message) showToast(message);
  });

  document.getElementById("phoneAssistant")?.addEventListener("click", () => {
    document.querySelector(".copilotKitInput textarea")?.focus();
  });
  elements.newConversation.addEventListener("click", createConversation);
  elements.resetConversation.addEventListener("click", resetCurrentConversation);
  elements.conversationId.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(elements.conversationId.dataset.fullId);
      showToast("会话 ID 已复制");
    } catch (ignored) {
      showToast(elements.conversationId.dataset.fullId);
    }
  });
  elements.evidenceToggle.addEventListener("click", () => document.body.classList.toggle("evidence-open"));
  elements.evidenceClose.addEventListener("click", () => document.body.classList.remove("evidence-open"));
  elements.sidebarOpen.addEventListener("click", () => document.body.classList.add("sidebar-open"));
  elements.sidebarClose.addEventListener("click", () => document.body.classList.remove("sidebar-open"));
  elements.mobileScrim.addEventListener("click", closeOverlays);
  document.addEventListener("keydown", event => {
    if (event.key === "Escape") closeOverlays();
  });

  persist();
  restoreEvidence(currentConversation());
  render();
  loadDemoCases();
  checkHealth();
  setInterval(checkHealth, 30000);
  // ponytail: don't gate AGUI boot on rAF — background/automation tabs may never paint,
  // leaving "对话组件加载中" forever. setTimeout still runs.
  setTimeout(() => {
    const style = document.createElement("link");
    style.rel = "stylesheet";
    style.href = "/agui/mba-copilot.css?v=hitl-ix-66";
    const script = document.createElement("script");
    script.src = "/agui/mba-copilot.js?v=hitl-ix-66";
    let pending = 2;
    const mountWhenReady = () => {
      pending -= 1;
      if (!pending) mountCopilot();
    };
    style.onload = style.onerror = mountWhenReady;
    script.onload = mountWhenReady;
    script.onerror = () => {
      showToast("对话组件加载失败，请刷新重试");
      mountWhenReady();
    };
    document.head.append(style);
    document.body.append(script);
  }, 0);
})();
