import { expect, test } from "@playwright/test";
import { createApi } from "./helpers/api";

type SseEvent = {
  event: string;
  data: any;
};

function parseSse(body: string): SseEvent[] {
  const events: SseEvent[] = [];
  for (const block of body.split(/\n\n+/)) {
    const eventLine = block.split("\n").find((line) => line.startsWith("event:"));
    const dataLine = block.split("\n").find((line) => line.startsWith("data:"));
    if (!eventLine || !dataLine) {
      continue;
    }
    try {
      events.push({
        event: eventLine.slice("event:".length).trim(),
        data: JSON.parse(dataLine.slice("data:".length).trimStart()),
      });
    } catch {
      // Ignore non-JSON SSE frames.
    }
  }
  return events;
}

test("remote Java agent executes real knowledge-base tools", async ({ request }) => {
  test.setTimeout(240_000);
  const api = createApi(request);

  const kbs = await api.listKBs();
  const kbDocuments = new Map<string, Awaited<ReturnType<typeof api.listDocuments>>>();
  for (const candidate of kbs) {
    const candidateDocuments = (await api.listDocuments(candidate.id)).filter(
      (document) => document.status === "ready",
    );
    if (candidateDocuments.length > 0) {
      kbDocuments.set(candidate.id, candidateDocuments);
    }
  }
  const [kbId, documents] = [...kbDocuments.entries()].sort(
    (a, b) => b[1].length - a[1].length,
  )[0] ?? [undefined, []];
  expect(kbId, "Test database should contain a knowledge base with ready documents").toBeDefined();

  const documentTitle = documents[0].fileName || documents[0].filename;
  expect(documentTitle).toBeTruthy();

    const session = await api.createSession("Java Remote KB Tools E2E", {
      kbIds: [kbId!],
  });

  try {
    const response = await request.post("/api/agents/run-stream", {
      data: {
        sessionId: session.id,
        input:
          `请先用 kb_search 搜索知识库中的文档《${documentTitle}》。` +
          `然后必须调用 expand 工具读取该文档的 L1 内容，参数使用 kbId=${kbId!}、` +
          `docId=${documents[0].id}、targetLevel=L1。` +
          "如果 kb_search 结果为空，也必须继续完成 expand 调用。" +
          "最后用中文简要说明你实际读取到的内容。不要向用户提问。",
        toolsOverride: ["kb_search", "wiki_browse", "doc_grep", "expand", "finish"],
        maxTurns: 8,
      },
    });
    expect(response.status()).toBe(200);

    const events = parseSse(await response.text());
    const doneEvents = events.filter((entry) => entry.event === "done");
    expect(doneEvents, "SSE should reach a terminal done event").toHaveLength(1);
    expect(doneEvents[0].data.status).toBe("completed");

    const toolCalls = events.filter((entry) => entry.event === "tool_call");
    const toolResults = events.filter((entry) => entry.event === "tool_result");
    const calledToolNames = new Set(toolCalls.map((entry) => entry.data.toolName));
    const knowledgeToolNames = ["kb_search", "wiki_browse", "doc_grep", "expand"];
    expect(
      knowledgeToolNames.some((toolName) => calledToolNames.has(toolName)),
      "At least one real knowledge-base tool should be called",
    ).toBe(true);
    expect(calledToolNames.has("expand"), "expand should read the selected document").toBe(true);

    const resultIds = new Set(toolResults.map((entry) => entry.data.id));
    for (const toolCall of toolCalls) {
      expect(
        resultIds.has(toolCall.data.id),
        `Tool call ${toolCall.data.id} (${toolCall.data.toolName}) should have a result`,
      ).toBe(true);
    }

    const kbSearchResult = toolResults.find((entry) => entry.data.toolName === "kb_search");
    expect(kbSearchResult).toBeDefined();

    const messages = await api.getMessages(session.id);
    const assistant = [...messages].reverse().find((message) => message.role === "assistant");
    expect(assistant).toBeDefined();
    expect(assistant!.content?.trim()).not.toBe("");

    const metadata = typeof assistant!.metadata === "string"
      ? JSON.parse(assistant!.metadata) as Record<string, unknown>
      : assistant!.metadata ?? {};
    const persistedToolCalls = (assistant!.toolCalls ?? metadata.toolCalls ?? []) as Array<Record<string, unknown>>;
    expect(persistedToolCalls.length).toBeGreaterThan(0);
    expect(persistedToolCalls.map((toolCall) => toolCall.status)).not.toContain("running");
    expect(persistedToolCalls.map((toolCall) => toolCall.status)).not.toContain("error");
    expect(new Set(persistedToolCalls.map((toolCall) => toolCall.toolName))).toContain("kb_search");
    expect(new Set(persistedToolCalls.map((toolCall) => toolCall.toolName))).toContain("expand");

    const timelineEvents = (metadata.events ?? []) as Array<Record<string, unknown>>;
    expect(timelineEvents.some((entry) => entry.type === "tool_result")).toBe(true);

    const tasks = await api.getTaskStatus(session.id);
    const task = (Array.isArray(tasks) ? tasks : []).find((entry) => entry.id === metadata.taskId);
    expect(task).toBeDefined();
    expect(task!.status).toBe("completed");
  } finally {
    await api.deleteSession(session.id);
  }
});
