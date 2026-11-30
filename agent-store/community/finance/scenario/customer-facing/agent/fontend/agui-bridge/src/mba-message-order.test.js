import assert from "node:assert/strict";
import { describe, it } from "node:test";
import {
  collectAnswerToolCalls,
  orderProcessBeforeAnswer,
  stabilizeStreamMarkdown,
  toolCallAnswerRank
} from "./mba-message-order.js";

describe("stabilizeStreamMarkdown", () => {
  it("closes an odd ** so bold can render while the next tokens arrive", () => {
    assert.equal(stabilizeStreamMarkdown("总资产 **36"), "总资产 **36**");
  });
});

describe("orderProcessBeforeAnswer", () => {
  it("moves answer text below SKILL + MCP tool-only assistants", () => {
    const answer = {
      id: "a1",
      role: "assistant",
      content: "## 1. 对比维度\n\n| 对象 | 代码 |\n| --- | --- |\n| 示例基金A | DEMO000 |"
    };
    const skill = { id: "s1", role: "activity", activityType: "SKILL", content: { status: "completed" } };
    const tools = {
      id: "a2",
      role: "assistant",
      content: "",
      toolCalls: [
        { id: "t1", type: "function", function: { name: "cap.qieman.fund.detail" } },
        { id: "t2", type: "function", function: { name: "cap.qieman.get-current-time" } }
      ]
    };
    const ordered = orderProcessBeforeAnswer([answer, skill, tools]);
    assert.deepEqual(ordered.map((m) => m.id), ["s1", "a2", "a1"]);
  });

  it("leaves already-correct order alone", () => {
    const skill = { id: "s1", role: "activity", activityType: "SKILL", content: {} };
    const answer = { id: "a1", role: "assistant", content: "## 对比\n正文够长用于识别答案消息位置是否正确" };
    const input = [skill, answer];
    assert.equal(orderProcessBeforeAnswer(input), input);
  });
});

describe("toolCallAnswerRank", () => {
  it("ranks markdown tool results after process results", () => {
    const messages = [
      { role: "tool", toolCallId: "p", content: JSON.stringify({ content: "查询基金详情 已完成" }) },
      {
        role: "tool",
        toolCallId: "r",
        content: JSON.stringify({ content: "## 2. 同维度表格\n\n| 对象 | 代码 |\n| --- | --- |" })
      }
    ];
    assert.equal(toolCallAnswerRank({ id: "p" }, messages), 0);
    assert.equal(toolCallAnswerRank({ id: "r" }, messages), 1);
    assert.deepEqual(
      collectAnswerToolCalls({
        toolCalls: [{ id: "p" }, { id: "r" }]
      }, messages).map((row) => row.id),
      ["r"]
    );
  });
});
