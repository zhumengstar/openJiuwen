import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  customerActivityLabel,
  customerStageLabel,
  isPolishVisible,
  isProcessVisible,
  processCurrentLabel,
  processPhaseLabel,
  progressingStepLabel,
  skillWaitLabel
} from "./mba-wait-copy.js";

describe("mba-wait-copy", () => {
  it("maps pipeline stages to customer copy", () => {
    assert.equal(customerStageLabel("intent_recognition"), "正在理解您的目标");
    assert.equal(customerStageLabel("task_cardinality"), "正在判断办理范围");
    assert.equal(customerStageLabel("goal_decompose"), "正在拆解您的目标");
    assert.equal(customerStageLabel("capability_match"), "正在匹配办理能力");
    assert.equal(customerStageLabel("planning"), "正在安排步骤");
    assert.equal(customerStageLabel("polish"), "正在整理回复");
    assert.equal(customerStageLabel("planning_gate"), "正在安排步骤");
    assert.notEqual(customerStageLabel("execution"), "AG-UI · execution");
  });

  it("names the in-progress plan step", () => {
    assert.equal(progressingStepLabel([
      { query: "查询账户余额", status: "COMPLETED" },
      { query: "推荐起购5000元的理财产品", status: "IN_PROGRESS" }
    ]), "正在推荐起购5000元的理财产品");
    assert.equal(progressingStepLabel([
      { query: "我手里有一笔闲置资金，帮我推荐一批适合我的基金产品", status: "IN_PROGRESS" }
    ]), "正在办理");
    assert.equal(progressingStepLabel([]), "");
  });

  it("hides polish chrome after it has been applied", () => {
    assert.equal(isPolishVisible({ status: "applied" }), false);
    assert.equal(isPolishVisible({ status: "running" }), true);
    assert.equal(customerActivityLabel("POLISH"), "正在整理回复");
    assert.equal(customerActivityLabel("PROCESS"), "正在准备办理");
  });

  it("names slow-path process phases with the same 正在/已 tone", () => {
    assert.equal(processPhaseLabel("task_cardinality", "running"), "正在判断办理范围");
    assert.equal(processPhaseLabel("goal_decompose", "done"), "已拆解您的目标");
    assert.equal(processCurrentLabel({
      current: "capability_match",
      phases: [
        { id: "task_cardinality", status: "done" },
        { id: "capability_match", status: "running" }
      ]
    }), "正在匹配办理能力");
    assert.equal(isProcessVisible({
      phases: [{ id: "planning", status: "running" }]
    }), true);
    assert.equal(isProcessVisible({
      phases: [{ id: "planning", status: "done" }]
    }), true);
    assert.equal(processPhaseLabel("task:t2", "running", "给客户甲转账1000元"), "正在给客户甲转账1000元");
    assert.equal(processPhaseLabel("task:t2", "done", "给客户甲转账1000元"), "已给客户甲转账1000元");
    assert.equal(processPhaseLabel("planning", "done", "agent.fund_service"), "已安排步骤");
    assert.equal(processPhaseLabel("skill.fund.topup-journey", "running", "skill.fund.topup-journey"), "正在办理");
    assert.equal(isProcessVisible({
      phases: [
        { id: "task:t1", status: "done", label: "agent.fund_service" },
        { id: "task:t2", status: "done" }
      ]
    }), false);
  });

  it("names the current skill tool on the wait indicator", () => {
    assert.equal(skillWaitLabel({}), "");
    assert.equal(skillWaitLabel({ status: "executing" }), "正在办理");
    assert.equal(skillWaitLabel({ currentTool: "account-balance-query" }), "正在办理");
    assert.equal(skillWaitLabel(
      { currentTool: "account-balance-query" },
      (name) => name === "account-balance-query" ? "查询账户余额" : name
    ), "正在查询账户余额");
    assert.equal(skillWaitLabel({ currentTool: "正在查询账户余额" }), "正在查询账户余额");
  });
});
