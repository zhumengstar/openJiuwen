import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  ensureFundingOptions,
  hitlShape,
  isConfirmChoice,
  isSecondaryConfirm,
  looksLikeReceiptOptions,
  sanitizeHitlPrompt,
  verifyDemoAuthCode
} from "./mba-auth.js";

describe("mba-auth", () => {
  it("gates transaction confirm, not plan bind", () => {
    assert.equal(isSecondaryConfirm({ clarificationKind: "CONFIRM" }), true);
    assert.equal(isSecondaryConfirm({ type: "confirm" }), true);
    assert.equal(isSecondaryConfirm({ clarificationKind: "MULTI_PLAN_BIND" }), false);
    assert.equal(isSecondaryConfirm({ clarificationKind: "SLOT_FILL" }), false);
  });

  it("treats confirm as auth, cancel as skip", () => {
    assert.equal(isConfirmChoice({ optionId: "confirm", label: "确认执行" }), true);
    assert.equal(isConfirmChoice({ optionId: "cancel", label: "取消" }), false);
    assert.equal(isConfirmChoice({ optionId: "cancel", label: "确认取消" }), false);
  });

  it("accepts only the demo step-up code", () => {
    assert.equal(verifyDemoAuthCode("000000"), true);
    assert.equal(verifyDemoAuthCode("00000"), false);
    assert.equal(verifyDemoAuthCode("111111"), false);
    assert.equal(verifyDemoAuthCode(""), false);
  });

  it("splits ask_user into choice, open, confirm, and receipt", () => {
    assert.equal(hitlShape(
      { clarificationKind: "OPEN", prompt: "理财目的是？" },
      [{ optionId: "稳健", label: "稳健" }, { optionId: "进取", label: "进取" }]
    ), "choice");
    assert.equal(hitlShape(
      { clarificationKind: "OPEN", prompt: "这笔金额是多少？" },
      []
    ), "open");
    assert.equal(hitlShape(
      { clarificationKind: "CONFIRM", prompt: "请确认提交" },
      [{ optionId: "confirm", label: "确认" }, { optionId: "cancel", label: "取消" }]
    ), "confirm");
    assert.equal(hitlShape(
      { prompt: "请确认办理计划" },
      [{ optionId: "a", label: "转账助手" }]
    ), "plan");
    assert.equal(hitlShape(
      { clarificationKind: "OPEN" },
      [{ label: "金额：5000 元" }, { label: "订单号：sim-1" }]
    ), "receipt");
  });

  it("treats 报执 fields as facts, not HITL choices", () => {
    assert.equal(looksLikeReceiptOptions([
      { label: "金额：5000 元" },
      { label: "扣款账户：Ⅰ类借记卡 6222 1234" },
      { label: "订单号：sim-fund-order-d983e78b" }
    ]), true);
    assert.equal(looksLikeReceiptOptions([
      { label: "确认申购" },
      { label: "取消" }
    ]), false);
    assert.equal(looksLikeReceiptOptions([
      { label: "基金 示例基金A DEMO000" },
      { label: "基金 示例基金B DEMO001" }
    ]), false);
    assert.equal(looksLikeReceiptOptions([
      { label: "产品：示例基金A" },
      { label: "产品：示例基金B" }
    ]), false);
  });

  it("injects 提前支取 when shortfall only offers 降额/中止", () => {
    const next = ensureFundingOptions(
      [{ label: "降额到 20.77 元以内" }, { label: "中止本次申购" }],
      "一类卡可用 20.77 元，不够 5000 元"
    );
    assert.equal(next[0].label, "提前支取定期后继续申购");
    assert.equal(next.length, 3);
  });

  it("strips classIMax and skill ids from HITL copy", () => {
    assert.equal(sanitizeHitlPrompt("classIMax = 20.77 agent.fund_service 一类卡不够").includes("classIMax"), false);
    assert.equal(sanitizeHitlPrompt("请选择 skill.fund.topup-journey").includes("skill."), false);
  });
});
