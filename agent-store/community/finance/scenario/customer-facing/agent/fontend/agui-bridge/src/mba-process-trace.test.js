import assert from "node:assert/strict";
import { describe, it } from "node:test";
import {
  collectProcessTrace,
  customerFacingCopy,
  isProcessDumpTool,
  isTraceHost,
  isWorkNotes,
  liveTracePush,
  tracePhaseCopy,
  turnHasCustomerReply
} from "./mba-process-trace.js";

describe("isProcessDumpTool", () => {
  it("folds query dumps, keeps compare and HITL", () => {
    assert.equal(isProcessDumpTool("hitl.interaction", {}), false);
    assert.equal(isProcessDumpTool("cap.fund.holding", { content: "查询基金持仓 已完成" }), true);
    assert.equal(isProcessDumpTool("cap.x", { data: { card: "result.compare", title: "对比", columns: [] } }), false);
    assert.equal(isProcessDumpTool("列表基金同维度对比", {
      content: "两只基金均为混合型。\n\n## 1. 对比维度\n\n**收益：** 近一年。"
    }), false);
    assert.equal(isProcessDumpTool("查询基金详情", {
      content: "已返回 2 条（不构成推荐）。",
      data: { items: [{ fundCode: "DEMO000" }, { fundCode: "DEMO001" }] }
    }), true);
    assert.equal(isProcessDumpTool("查询基金产品", {
      data: { items: [{ fundCode: "DEMO000", productName: "示例基金A", oneYearReturn: 0.08 }] }
    }), false);
    assert.equal(isProcessDumpTool("cap.qieman.get-current-time", { content: "获取当前时间 已完成" }), true);
  });
});

describe("collectProcessTrace", () => {
  it("batches completed names and keeps a running row", () => {
    const trace = collectProcessTrace([
      { role: "user", content: "买理财" },
      {
        id: "a1",
        role: "assistant",
        toolCalls: [
          { id: "t1", function: { name: "cap.fund.holding" } },
          { id: "t2", function: { name: "cap.fund.suitability" } },
          { id: "t3", function: { name: "cap.fund.product" } }
        ]
      },
      { role: "tool", toolCallId: "t1", content: JSON.stringify({ content: "查询基金持仓 已完成" }) },
      { role: "tool", toolCallId: "t2", content: JSON.stringify({ content: "基金适当性状态 已完成" }) }
    ]);
    assert.equal(trace.running, false);
    assert.deepEqual(trace.batches[0], {
      status: "done",
      labels: ["查询基金持仓", "基金适当性状态"]
    });
    const named = collectProcessTrace([
      { role: "assistant", toolCalls: [{ function: { name: "财富产品目录" } }] },
      { role: "tool", name: "财富产品目录", content: JSON.stringify({ content: "财富产品目录 已完成" }) }
    ]);
    assert.equal(named.running, false);
    assert.equal(named.labels[0], "财富产品目录");
    const lone = collectProcessTrace([
      { role: "assistant", toolCalls: [{ name: "查询账户余额" }] },
      { role: "tool", toolCallId: "other", content: JSON.stringify({ content: "查询账户余额 已完成" }) }
    ]);
    assert.equal(lone.running, false);
    assert.equal(lone.labels[0], "查询账户余额");
    const chineseName = collectProcessTrace([
      { role: "assistant", toolCalls: [{ function: { name: "查询账户余额" } }] }
    ]);
    assert.equal(chineseName.labels[0], "查询账户余额");
    assert.equal(tracePhaseCopy(trace, true), "正在分析中");
    assert.equal(tracePhaseCopy({ count: 0, batches: [] }, true), "正在办理");
    assert.equal(tracePhaseCopy({
      count: 1,
      batches: [{ status: "running", labels: ["查询基金产品"] }]
    }, true), "正在查询基金产品");
    assert.equal(tracePhaseCopy({ count: 4, batches: [] }, false), "已完成分析，查询4个数据源");
    assert.equal(isTraceHost([
      { role: "user" },
      { id: "a1", role: "assistant" },
      { id: "a2", role: "assistant" }
    ], "a1"), true);
    assert.equal(isTraceHost([
      { role: "user" },
      { id: "a1", role: "assistant" },
      { id: "a2", role: "assistant" }
    ], "a2"), false);
    assert.equal(isTraceHost([
      { role: "user" },
      { id: "p1", role: "activity", activityType: "PROCESS" },
      { id: "a1", role: "assistant" },
      { role: "user" },
      { id: "a2", role: "assistant" }
    ], "p1"), true);
    assert.equal(isTraceHost([
      { role: "user" },
      { id: "p1", role: "activity", activityType: "PROCESS" },
      { role: "user" },
      { id: "a2", role: "assistant" }
    ], "a2"), true);
    const live = liveTracePush({ calls: [] }, { id: "t1", name: "持仓基金", done: false });
    const mid = collectProcessTrace([{ role: "user" }], live);
    assert.equal(mid.running, true);
    assert.deepEqual(mid.batches[0], { status: "running", labels: ["持仓基金"] });
    const stub = collectProcessTrace([
      { role: "assistant", toolCalls: [{ id: "t9", name: "持仓基金" }] },
      { role: "tool", toolCallId: "t9", content: "" }
    ], live);
    assert.equal(stub.running, true);
    assert.equal(stub.batches[0].status, "running");
    const finished = collectProcessTrace([{ role: "user" }], liveTracePush(live, {
      id: "t1",
      done: true
    }));
    assert.equal(finished.running, false);
    assert.equal(finished.batches[0].status, "done");
    const mixed = collectProcessTrace([{ role: "user" }], {
      calls: [
        { name: "agent.fund_service", label: "基金服务", done: false },
        { name: "持仓基金", label: "持仓基金", done: false }
      ]
    });
    assert.deepEqual(mixed.labels, ["持仓基金"]);
    assert.equal(turnHasCustomerReply([
      { role: "assistant", toolCalls: [{ id: "t1" }], content: "这一批基金如下，想看哪一只？" }
    ]), true);
    assert.equal(turnHasCustomerReply([
      { role: "assistant", toolCalls: [{ id: "t1" }], content: "查询基金持仓 已完成" }
    ]), false);
    assert.equal(turnHasCustomerReply([
      { role: "assistant", toolCalls: [{ id: "t1" }] },
      {
        role: "tool",
        toolCallId: "t1",
        content: JSON.stringify({ content: "两只均为混合型。\n\n## 1. 对比维度\n\n**收益：** 近一年。" })
      }
    ]), true);
    assert.equal(turnHasCustomerReply([
      { role: "assistant", content: "我已经收集了所有银行查询数据，让我再核对一下。" }
    ]), false);
  });
});

describe("customerFacingCopy", () => {
  it("keeps the ask, hides ReAct notes, and yields to HITL", () => {
    assert.equal(isWorkNotes("我已经收集了所有银行查询数据"), true);
    assert.equal(isWorkNotes("根据您的持仓，权益占比偏高。"), false);
    assert.equal(customerFacingCopy("让我先查一下账户。", { streaming: true }), "");
    assert.equal(
      customerFacingCopy("让我先查一下。\n\n请问您更关心收益还是风险？"),
      "请问您更关心收益还是风险？"
    );
    assert.equal(
      customerFacingCopy("请问您更关心收益还是风险？", { hitlOpen: true }),
      ""
    );
    assert.equal(customerFacingCopy("根据您的持仓，权益占比偏高。"), "根据您的持仓，权益占比偏高。");
    assert.equal(customerFacingCopy("Failed to invoke agent"), "办理未完成，请稍后重试。");
    assert.equal(customerFacingCopy("Failed to invoke agent", { hitlOpen: true }), "");
  });
});
