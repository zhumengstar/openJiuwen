import { expect, test, type Page } from "@playwright/test";

test.use({ channel: "chrome" });
test.setTimeout(30000);

interface MockState {
  providers: Array<Record<string, unknown>>;
  defaults: Record<string, string>;
  activationPending: boolean;
}

function createState(): MockState {
  return {
    providers: [
      {
        id: "provider-a", name: "Provider A", type: "openai-compatible",
        endpoint: "https://a.example/v1", apiKey: "browser-key-a", model: "model-a",
        temperature: 0.2, maxTokens: 2048, supportsToolUse: true, enabled: true,
      },
      {
        id: "provider-b", name: "Provider B", type: "openai-compatible",
        endpoint: "https://b.example/v1", apiKey: "browser-key-b", model: "model-b",
        temperature: 0.7, maxTokens: 8192, supportsToolUse: true, enabled: true,
      },
    ],
    defaults: {
      main: "provider-a", summarizer: "", embedding: "", vlm: "", tts: "",
      image_gen: "", video_gen: "", music_gen: "", audio_transcribe: "", video_understand: "",
    },
    activationPending: false,
  };
}

async function installMocks(page: Page, state: MockState): Promise<void> {
  page.on("pageerror", (error) => console.error("Browser page error:", error.message));
  page.on("console", (message) => {
    if (message.type() === "error") { console.error("Browser console:", message.text()); }
  });
  const session = {
    id: "main-model-browser-session",
    title: "主模型浏览器回归",
    kbScope: null,
    createdAt: "2026-11-25T00:00:00.000Z",
    updatedAt: "2026-11-25T00:00:00.000Z",
  };
  await page.addInitScript((sessionId) => {
    localStorage.setItem("deepanalyze-session", sessionId);
    localStorage.setItem("deepanalyze-route", `/sessions/${sessionId}`);
  }, session.id);

  // Vite also serves frontend/src/api/* modules; intercept API endpoints only.
  await page.route((url) => new URL(url).pathname.startsWith("/api/"), async (route) => {
    const request = route.request();
    const method = request.method();
    const path = new URL(request.url()).pathname;
    const json = (body: unknown, status = 200) => route.fulfill({
      status,
      contentType: "application/json",
      body: JSON.stringify(body),
    });

    if (path === "/api/sessions" && method === "GET") { return json([session]); }
    if (path === `/api/sessions/${session.id}` && method === "GET") { return json(session); }
    if (path === `/api/sessions/${session.id}/messages`) { return json([]); }
    if (path === `/api/sessions/${session.id}/workflows`) { return json({ sessionId: session.id, workflows: [] }); }
    if (path === `/api/agents/tasks/${session.id}`) { return json([]); }
    if (path === "/api/auth/mode") { return json({ mode: "none" }); }
    if (path === "/api/auth/me") { return json(null); }
    if (path === "/api/setup/state") { return json({ complete: true }); }
    if (path === "/api/modules/first-run-status") { return json({ hasBundle: false, isFirstRun: false }); }
    if (path === "/api/health") { return json({ status: "ok", version: "browser-test", llm: { providersWithKey: [] } }); }
    if (path === "/api/hub/sync-state") { return json({ serverReachable: false }); }
    if (path === "/api/knowledge/kbs") { return json({ knowledgeBases: [] }); }
    if (path === "/api/agent-skills") { return json([]); }
    if (path === "/api/reports/pushed-by-kb") { return json({ groups: [] }); }
    if (path === "/api/settings/registry") { return json([]); }
    if (path === "/api/settings/providers" && method === "GET") {
      return json({ providers: state.providers, defaults: state.defaults });
    }
    const providerMatch = path.match(/^\/api\/settings\/providers\/([^/]+)$/);
    if (providerMatch && method === "PUT") {
      const provider = request.postDataJSON() as Record<string, unknown>;
      state.providers = state.providers.map((item) => item.id === providerMatch[1] ? provider : item);
      return json({ success: true, provider, applied: true, activation: "applied" });
    }
    const testMatch = path.match(/^\/api\/settings\/providers\/([^/]+)\/test$/);
    if (testMatch && method === "POST") {
      const provider = state.providers.find((item) => item.id === testMatch[1]);
      const model = String(provider?.model ?? "");
      if (model === "model-missing") {
        return json({
          success: true,
          models: ["model-a", "model-b"],
          warning: `当前模型 "${model}" 不在 /models 返回的模型列表中，请核对模型名称。`,
        });
      }
      return json({ success: true, models: [model], testedModel: model, verification: "chat_completion" });
    }
    if (path === "/api/settings/defaults" && method === "PUT") {
      state.defaults = { ...state.defaults, ...(request.postDataJSON() as Record<string, string>) };
      if (state.activationPending) {
        return json({
          success: true,
          defaults: state.defaults,
          applied: false,
          activation: "pending",
          reason: "Java unavailable",
        });
      }
      return json({ success: true, defaults: state.defaults, applied: true, activation: "applied" });
    }
    if (path === "/api/settings/defaults" && method === "GET") { return json(state.defaults); }
    return json({});
  });
}

async function openMainModelSettings(page: Page): Promise<void> {
  await page.goto("/#/", { waitUntil: "domcontentloaded" });
  await page.locator('button[title="设置"]').click();
  await expect(page.getByRole("heading", { name: "主模型", exact: true })).toBeVisible();
  await expect(page.getByLabel("提供商", { exact: true })).toHaveValue("provider-a");
}

test("A-B-A selection survives saves and default changes", async ({ page }) => {
  const state = createState();
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await installMocks(page, state);
  await openMainModelSettings(page);

  const providerSelect = page.getByLabel("提供商", { exact: true });
  await providerSelect.selectOption("provider-b");
  await expect(page.getByLabel("模型名称", { exact: true }).last()).toHaveValue("model-b");
  await expect(page.getByLabel(/温度:/)).toHaveValue("0.7");
  await expect(page.getByLabel("最大 Tokens", { exact: true })).toHaveValue("8192");
  await page.getByRole("button", { name: "保存配置", exact: true }).click();
  await expect(page.getByText("主模型配置已保存", { exact: true })).toBeVisible();
  await expect(providerSelect).toHaveValue("provider-b");
  await expect(page.getByLabel("模型名称", { exact: true }).last()).toHaveValue("model-b");
  await page.getByRole("button", { name: "设为默认主模型", exact: true }).click();
  await expect(page.getByText("当前主模型:").locator("..")).toContainText("Provider B / model-b");

  await providerSelect.selectOption("provider-a");
  await page.getByRole("button", { name: "保存配置", exact: true }).click();
  await expect(providerSelect).toHaveValue("provider-a");
  await page.getByRole("button", { name: "设为默认主模型", exact: true }).click();
  await expect(page.getByText("当前主模型:").locator("..")).toContainText("Provider A / model-a");
  expect(state.defaults.main).toBe("provider-a");
  expect(errors).toEqual([]);
});

test("test results follow the visible model and missing models are warnings", async ({ page }) => {
  const state = createState();
  await installMocks(page, state);
  await openMainModelSettings(page);

  await page.getByRole("button", { name: "测试连接", exact: true }).last().click();
  await expect(page.getByText(/连接成功，当前模型/)).toBeVisible();
  await page.getByLabel("提供商", { exact: true }).selectOption("provider-b");
  await expect(page.getByText(/连接成功，当前模型/)).toHaveCount(0);

  await page.getByLabel("模型名称", { exact: true }).last().fill("model-missing");
  await page.getByRole("button", { name: "测试连接", exact: true }).last().click();
  await expect(page.getByText(/端点可连接，但目标模型未验证/)).toBeVisible();
  expect(state.providers.find((provider) => provider.id === "provider-b")?.model).toBe("model-missing");
});

test("pending Java activation is not shown as a successful default update", async ({ page }) => {
  const state = createState();
  state.activationPending = true;
  await installMocks(page, state);
  await openMainModelSettings(page);

  await page.getByLabel("提供商", { exact: true }).selectOption("provider-b");
  await page.getByRole("button", { name: "设为默认主模型", exact: true }).click();
  await expect(page.getByText("配置已保存，但执行引擎尚未应用新配置: Java unavailable", { exact: true })).toBeVisible();
  await expect(page.getByText("默认模型已更新", { exact: true })).toHaveCount(0);
});

test("provider management renders a missing model as a yellow warning", async ({ page }) => {
  const state = createState();
  await installMocks(page, state);
  await openMainModelSettings(page);

  const providerForm = page.getByText("Provider 管理", { exact: true }).locator("..");
  await providerForm.getByLabel("模型名称", { exact: true }).fill("model-missing");
  await providerForm.getByRole("button", { name: "测试连接", exact: true }).click();

  const warning = providerForm.getByRole("alert");
  await expect(warning).toHaveAttribute("data-status", "warning");
  await expect(warning).toContainText("端点可连接，但目标模型未验证");
  await expect(warning).toHaveCSS("color", "rgb(245, 158, 11)");
  await expect(warning).toHaveCSS("background-color", "rgb(255, 251, 235)");
});
