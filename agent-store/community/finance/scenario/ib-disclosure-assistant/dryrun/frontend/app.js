
const state = { files: [], streaming: false };

function nowTs() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, "0");
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

function renderAttachBar() {
  const bar = document.getElementById("attachBar");
  if (!bar) return;
  if (!state.files.length) {
    bar.innerHTML = "";
    bar.hidden = true;
    return;
  }
  bar.hidden = false;
  bar.innerHTML = state.files.map((f, i) =>
    `<span class="chip">${f.name}<button type="button" data-i="${i}" aria-label="移除">×</button></span>`
  ).join("");
  bar.querySelectorAll("button").forEach((btn) => {
    btn.onclick = () => {
      state.files.splice(Number(btn.getAttribute("data-i")), 1);
      renderAttachBar();
    };
  });
}

async function refreshHealth() {
  const meta = document.getElementById("healthMeta");
  const sl = document.getElementById("skillList");
  try {
    const j = await (await fetch("/health")).json();
    if (meta) meta.textContent = `${j.status} · ${j.port}${j.demo_mode ? " · demo" : ""}`;
    const catalog = j.skill_catalog || (j.skills || []).map((id) => ({ id, title_zh: id }));
    if (sl) {
      sl.innerHTML = catalog.map((s) =>
        `<li data-id="${s.id}"><strong>${s.title_zh || s.id}</strong><em>${s.id}</em></li>`
      ).join("");
    }
    const pills = document.getElementById("skillPills");
    if (pills) {
      pills.innerHTML = catalog.map((s) =>
        `<span class="pill">${s.title_zh || s.id}</span>`
      ).join("");
    }
  } catch (_) {
    if (meta) meta.textContent = "服务不可用";
  }
}

function addBubble(role, text) {
  const box = document.getElementById("messages");
  const row = document.createElement("div");
  row.className = "row " + role;
  row.innerHTML = `<div class="bubble-wrap"><div class="meta">${role === "user" ? "我" : "助手"} · ${nowTs()}</div><div class="bubble"></div></div>`;
  row.querySelector(".bubble").textContent = text;
  box.appendChild(row);
  box.scrollTop = box.scrollHeight;
  return row.querySelector(".bubble");
}

async function uploadSelected() {
  if (!state.files.length) return [];
  const fd = new FormData();
  state.files.forEach((f) => fd.append("files", f, f.name));
  const resp = await fetch("/api/v1/upload", { method: "POST", body: fd });
  if (!resp.ok) throw new Error("上传失败 " + resp.status);
  return (await resp.json()).items || [];
}

async function send(q) {
  q = (q || "").trim();
  if ((!q && !state.files.length) || state.streaming) return;
  state.streaming = true;
  const btn = document.getElementById("btnSend");
  if (btn) btn.disabled = true;
  try {
    let items = [];
    if (state.files.length) {
      addBubble("user", (q ? q + "\n\n" : "") + "附件 ×" + state.files.length + "：" + state.files.map((f) => f.name).join("、"));
      items = await uploadSelected();
      state.files = [];
      renderAttachBar();
    } else {
      addBubble("user", q);
    }
    const input = document.getElementById("input");
    if (input) input.value = "";
    const botBubble = addBubble("bot", "…");
    const resp = await fetch("/api/v1/chat/stream", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: q || "请基于附件分析", attachments: items }),
    });
    const reader = resp.body.getReader();
    const dec = new TextDecoder();
    let buf = "", acc = "", mode = null;
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      const parts = buf.split("\n\n");
      buf = parts.pop();
      for (const p of parts) {
        if (!p.startsWith("data: ")) continue;
        try {
          const evt = JSON.parse(p.slice(6));
          if (evt.type === "final_answer_chunk" && evt.content) {
            if (mode === null) {
              mode = evt.content.trimStart().startsWith("{") ? "replace" : "append";
              acc = evt.content;
            } else if (mode === "replace") acc = evt.content;
            else acc += evt.content;
            botBubble.textContent = acc;
          }
          if (evt.type === "final_answer_end" && evt.content) {
            acc = evt.content;
            botBubble.textContent = acc;
          }
          if (evt.type === "error") botBubble.textContent = evt.content || "error";
        } catch (_) {}
      }
      document.getElementById("messages").scrollTop = 1e9;
    }
    if (!acc) botBubble.textContent = "(空响应)";
  } catch (e) {
    addBubble("bot", "请求失败：" + (e.message || e));
  } finally {
    state.streaming = false;
    if (btn) btn.disabled = false;
  }
}

function wireCommon() {
  const sendBtn = document.getElementById("btnSend");
  const attachBtn = document.getElementById("btnAttach");
  const fileInput = document.getElementById("fileInput");
  const input = document.getElementById("input");
  if (sendBtn) sendBtn.onclick = () => send(input ? input.value : "");
  if (attachBtn && fileInput) attachBtn.onclick = () => fileInput.click();
  if (fileInput) fileInput.onchange = (e) => {
    state.files = state.files.concat(Array.from(e.target.files || []));
    e.target.value = "";
    renderAttachBar();
  };
  if (input) input.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); send(input.value); }
  });
  document.querySelectorAll("[data-q]").forEach((b) => b.onclick = () => send(b.getAttribute("data-q")));
  const drop = document.getElementById("dropZone");
  if (drop && fileInput) {
    drop.onclick = () => fileInput.click();
    drop.ondragover = (e) => { e.preventDefault(); drop.classList.add("drag"); };
    drop.ondragleave = () => drop.classList.remove("drag");
    drop.ondrop = (e) => {
      e.preventDefault(); drop.classList.remove("drag");
      state.files = state.files.concat(Array.from(e.dataTransfer.files || []));
      renderAttachBar();
    };
  }
  renderAttachBar();
  refreshHealth();
}

document.querySelectorAll('.nav-q').forEach(b=>b.onclick=()=>send(b.getAttribute('data-q')));
wireCommon();
