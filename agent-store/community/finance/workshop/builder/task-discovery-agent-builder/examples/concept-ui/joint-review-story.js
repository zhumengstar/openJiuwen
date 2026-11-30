/* FEAT-015 deterministic joint-review story controller. */
(() => {
  "use strict";

  const STEP_IDS = ["knowledge", "people", "tasks", "schedule"];
  const TITLES = {
    knowledge: ["Knowledge Preparation", "从多表人员名册构建可溯源知识图谱"],
    people: ["Graph-grounded People", "用人物关系图谱确认联创复盘应该找谁"],
    tasks: ["Task Discovery", "查看所选人物的联创复盘任务与安排"],
    schedule: ["Scheduling Handoff Preview", "把人物与任务上下文交给日程安排"],
  };

  let storyData = null;
  let currentStep = "knowledge";
  let currentQueryId = "";
  let selectedCandidateId = "";

  const el = (id) => document.getElementById(id);
  const all = (selector) => [...document.querySelectorAll(selector)];
  const clear = (node) => {
    while (node.firstChild) node.removeChild(node.firstChild);
  };
  const appendText = (node, tag, value, className = "") => {
    const child = document.createElement(tag);
    if (className) child.className = className;
    child.textContent = String(value ?? "");
    node.appendChild(child);
    return child;
  };

  function queryById(queryId) {
    return storyData?.queries.find((query) => query.id === queryId) || null;
  }

  function currentQuery() {
    return queryById(currentQueryId) || storyData?.queries[0] || null;
  }

  function selectedCandidate() {
    return currentQuery()?.candidates.find(
      (candidate) => candidate.id === selectedCandidateId
    ) || null;
  }

  function graphElement(elementId) {
    if (!trace?.graph) return null;
    return [...trace.graph.nodes, ...trace.graph.edges].find(
      (item) => item.id === elementId
    ) || null;
  }

  function pathLabel(path) {
    return path.map((elementId) => {
      const item = graphElement(elementId);
      return item?.label || item?.type || elementId;
    }).join("  →  ");
  }

  function knowledgeReady() {
    return Boolean(
      trace && scenario === "success" && runIndex >= 7 && !running
    );
  }

  function ensureKnowledgeComplete() {
    if (!trace || runIndex >= 7) return;
    running = false;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    scenario = "success";
    runIndex = 7;
    selectedIndex = 7;
    all("[data-scenario]").forEach((button) => {
      button.classList.toggle("on", button.dataset.scenario === "success");
    });
    renderAll();
  }

  function activateView(view) {
    const ids = {knowledge: "knowledgeView", people: "peopleView", discovery: "discoveryView"};
    Object.entries(ids).forEach(([name, id]) => {
      el(id).classList.toggle("on", name === view);
    });
    all(".task-nav button").forEach((button) => {
      button.classList.toggle("on", button.dataset.view === view);
    });
  }

  function renderTimeline() {
    const activeIndex = STEP_IDS.indexOf(currentStep);
    all("[data-story-step]").forEach((button) => {
      const index = STEP_IDS.indexOf(button.dataset.storyStep);
      button.classList.toggle("completed", activeIndex >= 0 && index < activeIndex);
      button.classList.toggle("current", index === activeIndex);
      button.disabled = (
        button.dataset.storyStep === "people" && !knowledgeReady() && currentStep === "knowledge"
      ) || (
        ["tasks", "schedule"].includes(button.dataset.storyStep) && !selectedCandidate()
      );
    });
  }

  function writeUrl() {
    if (!storyData || !currentStep) return;
    const url = new URL(window.location.href);
    url.searchParams.set("story", storyData.story.id);
    url.searchParams.set("step", currentStep);
    if (currentQueryId) url.searchParams.set("query", currentQueryId);
    else url.searchParams.delete("query");
    const candidate = selectedCandidate();
    if (candidate) url.searchParams.set("person", candidate.person_id);
    else url.searchParams.delete("person");
    history.replaceState(null, "", url);
  }

  function renderQueries() {
    const container = el("storyQueries");
    clear(container);
    storyData.queries.forEach((query) => {
      const button = document.createElement("button");
      button.className = `query-choice${query.id === currentQueryId ? " on" : ""}`;
      button.type = "button";
      appendText(button, "b", query.question);
      appendText(
        button,
        "small",
        query.ambiguous ? `${query.candidates.length} 个合理候选 · 需要确认` : "唯一证据路径"
      );
      button.addEventListener("click", () => {
        currentQueryId = query.id;
        selectedCandidateId = "";
        focusIds = [];
        selectedElement = null;
        renderPeople();
        renderTimeline();
        writeUrl();
      });
      container.appendChild(button);
    });
  }

  function renderProvenance(query, candidate) {
    const container = el("storyProvenance");
    clear(container);
    const candidates = candidate ? [candidate] : query.candidates;
    const seen = new Set();
    const references = candidates.flatMap((item) => item.evidence_refs).filter((reference) => {
      const key = `${reference.element_id}|${reference.sheet}|${reference.record}|${reference.rule}`;
      if (seen.has(key)) return false;
      seen.add(key);
      return true;
    });
    references.forEach((reference) => {
      const item = document.createElement("div");
      item.className = "provenance-item";
      appendText(item, "b", `${reference.sheet} · ${reference.record}`);
      appendText(item, "span", `${reference.element_id} · 规则：${reference.rule}`);
      container.appendChild(item);
    });
  }

  function chooseCandidate(candidate) {
    selectedCandidateId = candidate.id;
    focusIds = [...candidate.path];
    selectedElement = graphElement(candidate.person_id);
    if (trace) renderGraph();
    renderPeople();
    renderTimeline();
    writeUrl();
  }

  function renderPeople() {
    if (!storyData) return;
    renderQueries();
    const query = currentQuery();
    if (!query) return;
    el("peopleQuestion").textContent = query.question;
    el("querySummary").textContent = query.summary;
    const ambiguity = el("ambiguityNotice");
    clear(ambiguity);
    if (query.ambiguous) {
      appendText(
        ambiguity,
        "div",
        "存在多个合理候选：请比较职责与证据后明确选择，系统不会自动采用第一名。",
        "ambiguity"
      );
    }

    const candidateList = el("candidateList");
    clear(candidateList);
    query.candidates.forEach((candidate) => {
      const selected = candidate.id === selectedCandidateId;
      const card = document.createElement("article");
      card.className = `candidate${selected ? " selected" : ""}`;
      appendText(card, "span", candidate.person_id, "candidate-id");
      appendText(card, "h3", `${candidate.name} · ${candidate.title}`);
      appendText(card, "p", candidate.reason);
      appendText(card, "div", pathLabel(candidate.path), "relation-path");
      const button = appendText(
        card,
        "button",
        selected ? "✓ 已明确选择" : "选择此人",
        selected ? "secondary" : ""
      );
      button.type = "button";
      button.addEventListener("click", () => chooseCandidate(candidate));
      candidateList.appendChild(card);
    });

    const candidate = selectedCandidate();
    el("peopleDecision").textContent = candidate
      ? `已选择 ${candidate.name}（${candidate.person_id}），可携带稳定身份继续找事。`
      : "尚未选择人物；系统不会静默替你决定。";
    el("continueToTasks").disabled = !candidate;
    renderProvenance(query, candidate);
  }

  function renderHandoff(candidate) {
    const preview = el("handoffPreview");
    clear(preview);
    const payload = {
      story_id: storyData.story.id,
      person_id: candidate.person_id,
      topic: storyData.story.topic,
      task_ids: candidate.task_ids.join(", "),
    };
    Object.entries(payload).forEach(([key, value]) => {
      appendText(preview, "dt", key);
      appendText(preview, "dd", value);
    });
    el("handoffNotice").textContent = storyData.handoff.notice;
  }

  function renderDiscovery() {
    const candidate = selectedCandidate();
    const storyMode = Boolean(candidate && ["tasks", "schedule"].includes(currentStep));
    el("storyContext").classList.toggle("on", storyMode);
    el("storyTaskPanel").classList.toggle("on", storyMode);
    el("scheduleCard").classList.toggle("on", storyMode && currentStep === "schedule");
    el("taskLayout").classList.toggle("story-on", storyMode);
    if (!storyMode) return;

    el("storyPerson").textContent = `${candidate.name} · ${candidate.person_id}`;
    el("storyTopic").textContent = `${storyData.story.topic} · 来源于 ${currentQuery().question}`;
    el("storyEvidence").textContent = `图谱证据：${candidate.evidence_refs.map(
      (reference) => `${reference.sheet} · ${reference.record}（${reference.rule}）`
    ).join(" / ")}`;
    const taskContainer = el("storyTasks");
    clear(taskContainer);
    candidate.task_ids.map((taskId) => storyData.tasks.find((task) => task.id === taskId))
      .filter(Boolean)
      .forEach((task) => {
        const row = document.createElement("div");
        row.className = "story-task-row";
        appendText(row, "b", task.title);
        appendText(row, "span", `${task.id} · ${task.status} · ${task.due} · ${task.source}`);
        taskContainer.appendChild(row);
      });
    el("openSchedulePreview").textContent = currentStep === "schedule"
      ? "✓ 已生成日程交接预览"
      : "生成日程交接预览 →";
    renderHandoff(candidate);
  }

  function setStep(requestedStep, {updateUrl = true, restore = false} = {}) {
    let step = STEP_IDS.includes(requestedStep) ? requestedStep : "knowledge";
    if (["people", "tasks", "schedule"].includes(step)) {
      if (!knowledgeReady() && !restore) return;
      ensureKnowledgeComplete();
    }
    if (["tasks", "schedule"].includes(step) && !selectedCandidate()) step = "people";
    currentStep = step;
    const view = step === "knowledge" ? "knowledge" : step === "people" ? "people" : "discovery";
    activateView(view);
    const [eyebrow, title] = TITLES[step];
    el("pageEyebrow").textContent = eyebrow;
    el("pageTitle").textContent = title;
    renderTimeline();
    renderPeople();
    renderDiscovery();
    if (updateUrl) writeUrl();
  }

  function showGenericDiscovery() {
    currentStep = "";
    activateView("discovery");
    el("pageEyebrow").textContent = "Task Discovery";
    el("pageTitle").textContent = "从日程、待办、OA 与邮件中发现个人事务";
    renderTimeline();
    renderDiscovery();
    const url = new URL(window.location.href);
    ["story", "step", "query", "person"].forEach((key) => url.searchParams.delete(key));
    history.replaceState(null, "", url);
  }

  function restoreFromUrl() {
    if (!storyData) return;
    const params = new URLSearchParams(window.location.search);
    const requestedStory = params.get("story");
    if (requestedStory && requestedStory !== storyData.story.id) {
      resetStory();
      return;
    }
    currentQueryId = queryById(params.get("query"))?.id || storyData.queries[0].id;
    const requestedPerson = params.get("person");
    const candidate = currentQuery()?.candidates.find(
      (item) => item.person_id === requestedPerson
    );
    selectedCandidateId = candidate?.id || "";
    setStep(params.get("step") || "knowledge", {updateUrl: true, restore: true});
  }

  function resetStory() {
    running = false;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    currentStep = "knowledge";
    scenario = "success";
    runIndex = 0;
    selectedIndex = 0;
    focusIds = [];
    selectedElement = null;
    currentQueryId = storyData?.queries[0]?.id || "";
    selectedCandidateId = "";
    resetProbe();
    all("[data-scenario]").forEach((button) => {
      button.classList.toggle("on", button.dataset.scenario === "success");
    });
    if (trace) renderAll();
    setStep("knowledge", {updateUrl: false});
    const url = new URL(window.location.href);
    ["story", "step", "query", "person"].forEach((key) => url.searchParams.delete(key));
    history.replaceState(null, "", url);
  }

  all(".task-nav button").forEach((button) => {
    button.onclick = () => {
      if (button.dataset.view === "knowledge") setStep("knowledge");
      else if (button.dataset.view === "people") setStep("people");
      else if (selectedCandidate()) setStep("tasks");
      else showGenericDiscovery();
    };
  });
  all("[data-story-step]").forEach((button) => {
    button.addEventListener("click", () => setStep(button.dataset.storyStep));
  });
  el("enterPeopleBtn").addEventListener("click", () => setStep("people"));
  el("continueToTasks").addEventListener("click", () => setStep("tasks"));
  el("openSchedulePreview").addEventListener("click", () => setStep("schedule"));
  el("backToPeople").addEventListener("click", () => setStep("people"));
  el("resetStory").addEventListener("click", resetStory);
  document.addEventListener("knowledge-ready", (event) => {
    if (storyData && currentStep !== "knowledge" && !event.detail?.ready) {
      ensureKnowledgeComplete();
    }
    renderTimeline();
  });
  window.addEventListener("popstate", restoreFromUrl);

  fetch("/api/joint-review-story")
    .then((response) => {
      if (!response.ok) throw new Error("story unavailable");
      return response.json();
    })
    .then((data) => {
      storyData = data;
      currentQueryId = data.queries[0].id;
      el("knowledgeMode").textContent = data.story.mode_label;
      restoreFromUrl();
    })
    .catch(() => {
      el("knowledgeMode").textContent = "联创故事数据不可用";
      const error = document.createElement("div");
      error.className = "story-error";
      error.textContent = "本地故事轨迹暂时不可用；未生成或伪造人物查询结果。";
      clear(el("storyQueries"));
      el("storyQueries").appendChild(error);
      clear(el("candidateList"));
      el("candidateList").appendChild(error.cloneNode(true));
    });
})();
