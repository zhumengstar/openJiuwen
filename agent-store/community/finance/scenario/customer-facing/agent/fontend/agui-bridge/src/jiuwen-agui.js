import { HttpAgent, EventType } from "@ag-ui/client";

/**
 * Maps AG-UI RunAgentInput onto OpenJiuwen {@code POST /v1/query} while keeping
 * the official HttpAgent SSE event parser.
 *
 * Note: @ag-ui/client AbstractAgent.prepareRunAgentInput() takes messages from
 * {@code agent.messages} (set via setMessages / addMessage / initialMessages),
 * not from runAgent({ messages }). Same for threadId.
 */
export class JiuwenHttpAgent extends HttpAgent {
  constructor(config = {}) {
    super({
      url: config.url || "/v1/query",
      headers: config.headers || {},
      threadId: config.threadId,
      initialMessages: config.initialMessages,
      initialState: config.initialState || {
        intent: null,
        plan: null,
        pendingToolCall: null,
        assistant: { content: "" },
        interaction: null,
        children: {}
      }
    });
  }

  requestInit(input) {
    const messages = Array.isArray(this.messages) && this.messages.length > 0
      ? this.messages
      : (Array.isArray(input?.messages) ? input.messages : []);
    const toolResults = toolResultsSincePreviousUser(messages);
    const lastUser = [...messages].reverse().find((message) => message?.role === "user");
    const forwarded = input?.forwardedProps || {};
    const userText = typeof lastUser?.content === "string" && lastUser.content.trim()
      ? lastUser.content
      : (typeof forwarded.message === "string" ? forwarded.message : "");
    const threadId = this.threadId || input?.threadId || forwarded.conversationId || "";
    const body = {
      conversation_id: threadId,
      message: userText,
      stream: true,
      messages: [
        {
          role: "user",
          content: userText,
          metadata: {
            ag_ui: {
              threadId,
              runId: input?.runId || "",
              tools: input?.tools || []
            },
            ...(toolResults.length ? { tool_results: toolResults } : {}),
            ...(forwarded.hitl_passthrough || forwarded.hitlPassthrough
              ? {
                  hitl_passthrough: true,
                  signals: {
                    ...(typeof forwarded.signals === "object" && forwarded.signals ? forwarded.signals : {}),
                    hitl_passthrough: true
                  }
                }
              : {}),
            ...(forwarded.resume && typeof forwarded.resume === "object"
              ? { resume: forwarded.resume }
              : {}),
            ...(forwarded.arguments && typeof forwarded.arguments === "object"
              ? { arguments: forwarded.arguments }
              : {}),
            ...(forwarded.targetCapabilityId
              ? {
                  targetCapabilityId: forwarded.targetCapabilityId,
                  signals: {
                    ...(typeof forwarded.signals === "object" && forwarded.signals ? forwarded.signals : {}),
                    ...(forwarded.hitl_passthrough || forwarded.hitlPassthrough
                      ? { hitl_passthrough: true }
                      : {}),
                    intent: forwarded.targetCapabilityId
                  },
                  arguments: {
                    ...(forwarded.arguments && typeof forwarded.arguments === "object"
                      ? forwarded.arguments
                      : {}),
                    targetCapabilityId: forwarded.targetCapabilityId
                  }
                }
              : {})
          }
        },
        ...toolResults.map((result) => ({
          role: "tool",
          toolCallId: result.toolCallId,
          content: result.content
        }))
      ]
    };
    return {
      method: "POST",
      headers: {
        ...this.headers,
        "Content-Type": "application/json",
        Accept: "text/event-stream"
      },
      body: JSON.stringify(body),
      signal: this.abortController?.signal
    };
  }
}

/** Only replay tool results between the previous and latest user utterance (HITL resume). */
export function toolResultsSincePreviousUser(messages) {
  if (!Array.isArray(messages) || messages.length === 0) return [];
  const userIndices = [];
  messages.forEach((message, index) => {
    if (message && String(message.role || "").toLowerCase() === "user") {
      userIndices.push(index);
    }
  });
  if (userIndices.length === 0) return [];
  const lastUserIdx = userIndices[userIndices.length - 1];
  const prevUserIdx = userIndices.length >= 2 ? userIndices[userIndices.length - 2] : -1;
  return messages
    .slice(prevUserIdx + 1, lastUserIdx)
    .filter((message) => message && String(message.role || "").toLowerCase() === "tool")
    .map((message) => ({
      toolCallId: message.toolCallId || message.tool_call_id || "",
      content: typeof message.content === "string"
        ? message.content
        : JSON.stringify(message.content ?? ""),
      role: "tool"
    }));
}

export function createJiuwenAgent(options = {}) {
  return new JiuwenHttpAgent(options);
}

export { EventType, HttpAgent };
