import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  calendarYearMonth,
  inspectBusinessResult,
  isNavMenuTool,
  last4FromMasked,
  parseBusinessResult,
  parseNavMenuResult,
  parseToolAction,
  resultImageUrls
} from "./mba-business-result.js";

describe("parseBusinessResult", () => {
  it("keeps masked card identity beside each status for same-name cards", () => {
    for (const money of [{}, { statementBalance: 100 }]) {
      const data = { items: [
        { cardId: "internal-a", cardName: "工资卡", cardNumberMasked: "****5678", status: "FROZEN", currency: "CNY", ...money },
        { cardId: "internal-b", cardName: "工资卡", cardNumberMasked: "****9876", status: "NORMAL", currency: "CNY", ...money }
      ] };
      const original = structuredClone(data);
      const table = inspectBusinessResult({ data }).tables[0];
      const identity = table.columns.findIndex(c => c.key === "cardNumberMasked");
      const status = table.columns.findIndex(c => c.key === "status");
      assert.notEqual(identity, -1);
      assert.notEqual(status, -1);
      assert.equal(table.columns[identity].label, "卡号（脱敏）");
      assert.deepEqual(table.rows.map(row => [row[identity], row[status]]), [["****5678", "FROZEN"], ["****9876", "NORMAL"]]);
      assert.equal(table.columns.some(c => c.key === "cardId"), false);
      assert.deepEqual(data, original);
    }
  });
  it("maps balance data into an accounts view (not a dump table)", () => {
    const view = inspectBusinessResult({
      content: "您的「工资卡」可用余额为 12,580.50 元。",
      data: {
        accountAlias: "工资卡",
        availableBalance: "12,580.50",
        resolutionMode: "EXECUTION",
        cards: [
          { ordinal: 1, alias: "工资卡", availableBalance: "12,580.50" }
        ]
      }
    });
    assert.equal(view.kind, "accounts");
    assert.equal(view.summary.includes("12,580.50"), true);
    assert.equal(view.primary.title, "工资卡");
    assert.equal(view.primary.value, "12,580.50");
    assert.equal(view.tables.length, 0);
    assert.equal(view.fields.length, 0);
  });

  it("parses debit transaction rows as compact txn rows", () => {
    const view = inspectBusinessResult(JSON.stringify({
      content: "近 2 笔模拟借记流水。",
      data: {
        accountAlias: "工资卡",
        summary: "近 2 笔模拟借记流水",
        transactions: [
          { date: "2026-08-10", desc: "超市消费", amount: "-86.50" },
          { date: "2026-08-09", desc: "工资入账", amount: "+15000.00" }
        ]
      }
    }));
    assert.equal(view.kind, "transactions");
    assert.equal(view.rows.length, 2);
    assert.equal(view.rows[0].title, "超市消费");
    assert.equal(view.tables.length, 0);
  });

  it("formats boolean payroll arrival as 是/否", () => {
    const parsed = parseBusinessResult({
      content: "本月工资已入账。",
      data: { payrollArrived: true }
    });
    assert.equal(parsed.fields[0].label, "工资到账");
    assert.equal(parsed.fields[0].value, "是");
  });

  it("promotes this-month payroll as hero and keeps history rows", () => {
    const ym = calendarYearMonth();
    const view = inspectBusinessResult({
      content: "查询工资代发状态 已完成",
      data: {
        items: [
          {
            payrollPaymentId: "p1",
            payrollPeriod: "2026-08",
            amount: 15000,
            status: "CREDITED",
            employerNameMasked: "模拟代发单位"
          },
          {
            payrollPaymentId: "p2",
            payrollPeriod: ym,
            amount: 16000,
            status: "CREDITED",
            employerNameMasked: "模拟代发单位"
          }
        ]
      }
    });
    assert.equal(view.kind, "payroll");
    assert.equal(view.primary.title, `本月工资（${ym}）`);
    assert.equal(view.primary.value.includes("16,000"), true);
    assert.equal(view.rows.length, 2);
    assert.equal(view.rows.some((row) => String(row.note).includes("本月")), true);
  });

  it("marks this-month payroll as 未入账 when period missing", () => {
    const ym = calendarYearMonth();
    const view = inspectBusinessResult({
      content: "查询工资代发状态 已完成",
      data: {
        items: [
          {
            payrollPaymentId: "p1",
            payrollPeriod: "2026-08",
            amount: 15000,
            status: "CREDITED"
          }
        ]
      }
    });
    assert.equal(view.kind, "payroll");
    assert.equal(view.primary.title, `本月工资（${ym}）`);
    assert.equal(view.primary.value, "未入账");
  });

  it("parses nav menu tool results into crumbs and open action", () => {
    assert.equal(isNavMenuTool("cap.nav.transfer_快速转账", null), true);
    const nav = parseNavMenuResult("cap.nav.transfer_快速转账", {
      content: "快速转账入口在「快速转账」菜单，可以从这里打开。",
      data: {
        card: "nav.menu",
        menuName: "快速转账",
        menuPath: "手机银行 › 转账 › 快速转账",
        pathCrumbs: ["手机银行", "转账", "快速转账"],
        actionLabel: "打开「快速转账」"
      }
    });
    assert.equal(nav.menuName, "快速转账");
    assert.deepEqual(nav.crumbs, ["手机银行", "转账", "快速转账"]);
    assert.equal(nav.actionLabel.includes("打开"), true);
    assert.equal(nav.summary.includes("入口"), true);
  });

  it("recovers human menu name from simulated content when id is ref-hash", () => {
    const nav = parseNavMenuResult("cap.nav.finance_assistant_ref-06964ee5f13d16b3", {
      content: "[SIMULATED TOOL] 打开业务预约 已完成",
      data: { simulated: true }
    });
    assert.equal(nav.menuName, "业务预约");
    assert.equal(nav.actionLabel, "打开「业务预约」");
    assert.equal(nav.summary.includes("业务预约"), true);
    assert.equal(nav.summary.includes("ref-"), false);
  });

  it("hides card pill when activity rows exist; keeps explicit actionLabel otherwise", () => {
    const parsed = parseBusinessResult({
      content: "可赚积分活动：每日签到 +10。",
      data: {
        simulated: true,
        resumeToolId: "cap.benefits.points.earn",
        activities: [
          { id: "checkin", name: "每日签到", points: 10 }
        ]
      }
    });
    assert.equal(parsed.fields.some((field) => field.key === "simulated"), false);
    assert.equal(parsed.tables[0].columns.some((col) => col.key === "id"), false);
    assert.equal(parseToolAction("cap.benefits.points.earn", {
      data: {
        actionLabel: "去完成",
        resumeToolId: "cap.benefits.points.earn",
        activities: [{ name: "每日签到", points: 10 }]
      }
    }), null);
    const action = parseToolAction("cap.benefits.points.earn", {
      data: {
        actionLabel: "去完成",
        resumeToolId: "cap.benefits.points.earn"
      }
    });
    assert.equal(action.actionLabel, "去完成");
    assert.equal(action.resumeToolId, "cap.benefits.points.earn");
    assert.equal(parseToolAction("cap.x", { data: { points: 1 } }), null);
  });

  it("labels life / fund mock fields in Chinese", () => {
    const life = parseBusinessResult({ data: { payable: 256, arrived: true } });
    assert.deepEqual(life.fields.map((field) => field.label), ["应缴金额", "是否到账"]);
    const fund = parseBusinessResult({ data: { marketValue: "36,800.00", todayPnl: "+42.10" } });
    assert.equal(fund.fields[0].label, "市值");
  });

  it("hides orchestration internals from customer fields", () => {
    const parsed = parseBusinessResult({
      content: "已受理向「客户甲」转账 300 元。",
      data: { childAgentId: "agent.transfer", payee: "客户甲", amount: 300 }
    });
    assert.equal(parsed.fields.some((field) => field.key === "childAgentId"), false);
    assert.deepEqual(parsed.fields.map((field) => field.label), ["收款人", "金额"]);
  });

  it("renders popular fund MCP list as a labeled table card", () => {
    const funds = [
      {
        fundCode: "DEMO000",
        fundName: "示例基金A",
        oneWeekReturn: 0.0321,
        curYearReturn: 0.185,
        oneYearReturn: 0.42,
        isUserPicked: false,
        url: "https://example.com/funds/DEMO000"
      },
      {
        fundCode: "DEMO001",
        fundName: "示例基金B",
        oneWeekReturn: 0.021,
        curYearReturn: 0.11,
        oneYearReturn: 0.33,
        isUserPicked: true,
        url: "https://example.com/funds/DEMO001"
      }
    ];
    const parsed = parseBusinessResult({
      content: JSON.stringify(funds),
      data: { mcp: true, tool: "GetPopularFund", raw: JSON.stringify(funds) }
    });
    assert.match(parsed.summary, /示例基金A|示例基金B/);
    assert.equal(parsed.fields.some((field) => field.key === "mcp" || field.key === "tool"), false);
    assert.equal(parsed.tables.length, 1);
    assert.equal(parsed.tables[0].title, "基金列表");
    assert.equal(parsed.tables[0].rows.length, 2);
    assert.deepEqual(
      parsed.tables[0].columns.map((col) => col.label),
      ["基金代码", "基金名称", "近一周", "今年以来", "近一年", "详情"]
    );
    assert.equal(parsed.tables[0].rows[0][2], "3.21%");
  });

  it("uses backend-normalized items without dumping JSON as summary", () => {
    const parsed = parseBusinessResult({
      content: "近期热门基金：示例基金A、示例基金B（共 2 条，不构成推荐）。",
      data: {
        mcp: true,
        tool: "GetPopularFund",
        items: [
          { fundCode: "DEMO000", fundName: "示例基金A", oneWeekReturn: 0.0321 },
          { fundCode: "DEMO001", fundName: "示例基金B", oneWeekReturn: 0.021 }
        ]
      }
    });
    assert.equal(parsed.summary.includes("不构成推荐"), true);
    assert.equal(parsed.summary.startsWith("["), false);
    assert.equal(parsed.tables[0].title, "基金列表");
  });

  it("hides child multi-taskResults from tool card tables", () => {
    const parsed = parseBusinessResult({
      content: "签到完成\n商城可兑\n积分 12800",
      data: {
        taskResults: [
          {
            status: "COMPLETED",
            taskId: "task-1",
            content: "签到完成",
            data: { points: 10 },
            executionEvidence: [{ adapter: "benefits" }]
          },
          {
            status: "COMPLETED",
            taskId: "task-2",
            content: "商城可兑",
            data: { catalog: [] },
            executionEvidence: []
          }
        ]
      }
    });
    assert.equal(parsed.summary.includes("签到完成"), true);
    assert.equal(parsed.tables.length, 0);
  });

  it("renders upstream account balance as accounts card view", () => {
    const view = inspectBusinessResult({
      content: "查询账户余额 已完成",
      data: {
        capabilityId: "account.balance.query",
        sourceSystem: "account-core-simulator",
        accountAlias: "借记卡 001",
        availableBalance: "116032.32",
        accounts: [
          {
            accountId: "acct-001",
            accountName: "借记卡 001",
            availableBalance: 116032.32,
            currency: "CNY",
            status: "NORMAL"
          }
        ]
      }
    });
    assert.equal(view.kind, "accounts");
    assert.match(view.summary, /借记卡 001|116032/);
    assert.equal(view.primary.title, "借记卡 001");
    assert.match(view.rows[0].note, /账户状态：NORMAL/);
    assert.equal(view.tables.length, 0);
  });

  it("renders upstream transaction page as txn rows", () => {
    const view = inspectBusinessResult({
      content: "已返回 2 笔交易明细。",
      data: {
        transactions: [
          { transactionId: "tx-1", amount: -86.5, summary: "超市消费", bookedAt: "2026-08-10T10:00:00Z" },
          { transactionId: "tx-2", amount: 15000, summary: "工资入账", bookedAt: "2026-08-09T09:00:00Z" }
        ]
      }
    });
    assert.equal(view.kind, "transactions");
    assert.equal(view.rows.length, 2);
    assert.equal(view.rows[0].title, "超市消费");
  });

  it("does not treat payment-limit items as transactions", () => {
    const view = inspectBusinessResult({
      content: "查询支付限额 已完成",
      data: {
        capabilityId: "security.transaction-limit.query",
        items: [
          {
            limitId: "lim-1",
            limitType: "SINGLE_TRANSACTION",
            channel: "APP",
            configuredLimit: 50000,
            usedAmount: 2000,
            remainingAmount: 48000,
            currency: "CNY"
          },
          {
            limitId: "lim-2",
            limitType: "DAILY_AGGREGATE",
            channel: "*",
            configuredLimit: 20000,
            usedAmount: 0,
            remainingAmount: 20000,
            currency: "CNY"
          }
        ]
      }
    });
    assert.notEqual(view.kind, "transactions");
    assert.equal(view.tables.length, 1);
    assert.equal(view.tables[0].title, "支付限额");
    assert.match(view.summary || "", /支付限额|已完成/);
    const labels = view.tables[0].columns.map((c) => c.label);
    assert.ok(labels.includes("已设限额"), `columns=${labels}`);
    assert.ok(labels.includes("剩余额度"), `columns=${labels}`);
    assert.ok(!labels.includes("限额编号"), "limitId is technical, not primary");
    assert.equal(view.tables[0].rows[0][0], "单笔");
  });

  it("renders upstream branch list as branch rows", () => {
    const view = inspectBusinessResult({
      content: "附近找到 1 家网点，最近为「演示支行」（1.2km）。",
      data: {
        branches: [
          { branchId: "b1", branchName: "演示支行", distance: "1.2km", address: "演示路 1 号",
            businessHours: "周一至周五 09:00-17:00", services: ["个人业务", "社保卡"] },
          { branchId: "b2", branchName: "自助银行", services: ["取款", "存款"] }
        ]
      }
    });
    assert.equal(view.kind, "branches");
    assert.equal(view.rows[0].title, "演示支行");
    assert.equal(view.rows[0].value, "1.2km");
    assert.equal(view.rows[0].note, "演示路 1 号；周一至周五 09:00-17:00；业务范围：个人业务、社保卡");
    assert.equal(view.rows[1].note, "业务范围：取款、存款");
  });

  it("renders wealth overview with hero + holdings rows", () => {
    const view = inspectBusinessResult({
      content: "财富总览：总资产 100000，净资产 80000。",
      data: {
        totalAssets: 100000,
        netAssets: 80000,
        cashAssets: 20000,
        holdings: [
          { productName: "稳健理财", productType: "理财", marketValue: 50000, unrealizedGain: 120 }
        ]
      }
    });
    assert.equal(view.kind, "holdings");
    assert.equal(view.primary.title, "总资产");
    assert.equal(view.rows[0].title, "稳健理财");
  });

  it("hides upstream failure plumbing and rewrites transport errors", () => {
    const view = inspectBusinessResult({
      content: "upstream request failed: null",
      data: {
        failureClass: "TEMPORARY_FAILURE",
        sourceCode: "UPSTREAM_TRANSPORT",
        retryable: true,
        capabilityId: "account.balance.query"
      }
    });
    assert.equal(view.kind, "failure");
    assert.equal(view.fields.length, 0);
    assert.equal(view.tables.length, 0);
    assert.match(view.summary, /无法连接|稍后重试/);
  });

  it("maps fund position items into holdings rows", () => {
    const view = inspectBusinessResult({
      content: "查询基金持仓 已完成",
      data: {
        holdings: [
          {
            fundCode: "DEMO000",
            fundName: "示例基金A",
            marketValue: 20800.5,
            holdingUnits: 1000,
            cumulativeGain: 120.5
          }
        ]
      }
    });
    assert.equal(view.kind, "holdings");
    assert.equal(view.rows.length, 1);
    assert.equal(view.rows[0].title, "示例基金A（DEMO000）");
    assert.equal(view.rows[0].value, "20,800.50");
    assert.match(view.rows[0].note, /累计/);
  });

  it("skips selection ask prose when fund list items are present", () => {
    const ask = "为您筛选出以下基金，请选择：①示例基金A (DEMO000) ②示例基金B (DEMO001) 想看哪一只？";
    const view = inspectBusinessResult({
      content: ask,
      data: {
        title: ask,
        card: "result.list",
        kind: "wealth",
        items: [
          { fundCode: "DEMO000", productName: "示例基金A", url: "https://example/1" },
          { fundCode: "DEMO001", productName: "示例基金B", url: "https://example/2" }
        ]
      }
    });
    assert.equal(view.tables.length, 1);
    assert.equal(/请选择|①|想看哪/.test(String(view.summary || "")), false);
  });

  it("fund catalog table shows code and product name together", () => {
    const view = inspectBusinessResult({
      content: "查询基金产品 已完成",
      data: {
        card: "result.list",
        kind: "wealth",
        items: [
          {
            productId: "product-fund-001",
            fundCode: "DEMO000",
            productName: "示例基金A",
            oneYearReturn: 0.086,
            latestNav: 1.2468,
            salesStatus: "ON_SALE"
          },
          {
            productId: "product-fund-002",
            fundCode: "DEMO001",
            productName: "示例基金B",
            oneYearReturn: 0.041,
            latestNav: 2.1836,
            salesStatus: "ON_SALE"
          }
        ]
      }
    });
    assert.equal(view.tables.length, 1);
    assert.equal(view.tables[0].title, "基金列表");
    const labels = view.tables[0].columns.map((col) => col.label);
    assert.equal(labels.includes("基金代码"), true);
    assert.equal(labels.includes("基金名称"), true);
    assert.equal(view.tables[0].rows[0].includes("DEMO000"), true);
    assert.equal(view.tables[0].rows[0].includes("示例基金A"), true);
  });

  it("shows customer profile scalars without plumbing fields", () => {
    const view = inspectBusinessResult({
      content: "查询个人信息 已完成",
      data: {
        displayName: "沈*",
        mobileMasked: "138****0000",
        customerLevel: "GOLD",
        capabilityId: "customer.profile.query",
        sourceSystem: "customer-core-simulator"
      }
    });
    assert.equal(view.kind, "generic");
    const labels = view.fields.map((f) => f.label);
    assert.equal(labels.includes("姓名"), true);
    assert.equal(labels.includes("手机号"), true);
    assert.equal(JSON.stringify(view.fields).includes("capabilityId"), false);
  });

  it("does not dump leftover account columns beyond the card rows", () => {
    const view = inspectBusinessResult({
      content: "余额查询完成",
      data: {
        accounts: [
          {
            accountName: "借记卡 001",
            availableBalance: 116032.32,
            currency: "CNY",
            status: "NORMAL",
            accountType: "SETTLEMENT_ACCOUNT",
            accountNumberMasked: "6214 **** **** 3311",
            ledgerBalance: 116032.32,
            internalLedgerId: "secret-ledger",
            rawPayload: { x: 1 }
          }
        ]
      }
    });
    assert.equal(view.kind, "accounts");
    assert.equal(view.rows[0].title, "借记卡 001");
    assert.equal(view.rows[0].value, "116,032.32");
    assert.equal(view.rows[0].last4, "3311");
    assert.equal(view.rows[0].note, "尾号 3311 · CNY · 账户状态：NORMAL");
    assert.equal(view.primary.note.includes("尾号 3311"), true);
    assert.equal(JSON.stringify(view).includes("SETTLEMENT_ACCOUNT"), false);
    assert.equal(JSON.stringify(view).includes("secret-ledger"), false);
  });

  it("extracts last4 from masked account number", () => {
    assert.equal(last4FromMasked("6214 **** **** 3311"), "3311");
    assert.equal(last4FromMasked("**** **** **** 1234"), "1234");
    assert.equal(last4FromMasked(""), "");
  });

  it("renders customer points balance with Chinese labels", () => {
    const view = inspectBusinessResult({
      content: "客户积分查询 已完成",
      data: {
        availablePoints: 1280,
        frozenPoints: 100,
        nextExpiryDate: "2026-12-31",
        transactions: [
          { transactionId: "points-tx-001", transactionType: "EARN", amount: 50, summary: "签到" }
        ]
      }
    });
    assert.equal(view.kind, "points");
    assert.equal(view.primary.title, "可用积分");
    assert.equal(view.primary.value, "1280");
    assert.deepEqual(
      view.fields.map((f) => f.label).slice(0, 3),
      ["可用积分", "冻结积分", "积分到期日"]
    );
    assert.equal(view.tables[0].title, "积分明细");
  });

  it("renders special-service workspace tables", () => {
    const view = inspectBusinessResult({
      content: "特殊客群无障碍服务查询 已完成",
      data: {
        service: { serviceName: "特殊客群无障碍服务", serviceCode: "accessible-customer" },
        objects: [{ objectName: "服务档案A", status: "AVAILABLE_SIMULATED" }],
        requests: [{ requestId: "req-1", status: "PENDING" }]
      }
    });
    assert.equal(view.kind, "special_service");
    assert.match(view.summary || "", /无障碍|工作台/);
    assert.equal(view.tables.length, 2);
    assert.equal(view.tables[0].title, "服务对象");
  });

  it("uses one allowlisted product table across banking product domains", () => {
    const products = [
      { productName: "安心存款", productId: "d1", depositType: "TIME", termMonths: 12, annualRate: 0.018 },
      { productName: "消费贷", productId: "l1", loanType: "CONSUMER", maxAmount: 200000, annualRate: 0.036 },
      { productName: "储蓄国债", productId: "b1", bondCode: "B2026", couponRate: 0.025, riskLevel: "R1" },
      { productName: "安心保险", productId: "i1", insurerName: "演示保险", policyType: "HEALTH", basePremium: 300 },
      { productName: "示例贵金属积存", productId: "m1", metalCode: "AU9999", productForm: "ACCUMULATION", minimumGrams: 1 },
      { productName: "稳健理财", productId: "w1", riskLevel: "R2", termDescription: "180天", benchmarkDescription: "2.0%-3.0%" }
    ];
    const requiredColumns = ["depositType", "loanType", "bondCode", "insurerName", "metalCode", "termDescription"];

    products.forEach((product, index) => {
      const view = inspectBusinessResult({
        content: "产品查询 已完成",
        data: { items: [{ ...product, internalRuleId: "hidden", _debug: true }] }
      });
      const columns = view.tables[0].columns.map((column) => column.key);
      assert.equal(view.kind, "list");
      assert.equal(columns.includes("productName"), true);
      assert.equal(columns.includes(requiredColumns[index]), true);
      assert.equal(columns.includes("internalRuleId"), false);
      assert.equal(columns.includes("_debug"), false);
    });

    const unknown = inspectBusinessResult({
      data: {
        items: [{ name: "未知项", domain: "demo", status: "ACTIVE", menuName: "入口", payable: 1, capabilityId: "hidden" }]
      }
    });
    assert.equal(unknown.tables[0].columns.length, 4);
    assert.equal(unknown.tables[0].columns.some((column) => column.key === "capabilityId"), false);
  });

  it("keeps position money on deposit, loan, card and bill tables", () => {
    const deposit = inspectBusinessResult({
      data: { items: [{ productName: "三年期整存整取", depositType: "TIME_DEPOSIT", principal: 51875, annualRate: 0.025, accruedInterest: 666.77, status: "ACTIVE", currency: "CNY" }] }
    });
    assert.equal(deposit.kind, "holdings");
    assert.equal(deposit.rows[0].title, "三年期整存整取");
    assert.equal(deposit.rows[0].value, "51,875.00");
    assert.match(deposit.rows[0].note, /定期/);
    assert.match(deposit.rows[0].note, /2\.50%/);

    const loan = inspectBusinessResult({
      data: { items: [{ productName: "个人住房贷款", loanType: "MORTGAGE", outstandingPrincipal: 986420.18, annualRate: 0.031, status: "NORMAL", currency: "CNY" }] }
    });
    assert.equal(loan.rows[0].title, "个人住房贷款");
    assert.equal(loan.rows[0].value, "986,420.18");

    const card = inspectBusinessResult({
      data: { items: [{ cardName: "白金卡", status: "NORMAL", currency: "CNY", statementBalance: 13123.5 }] }
    });
    assert.equal(card.tables[0].columns.some((col) => col.key === "statementBalance"), true);

    const bills = inspectBusinessResult({
      data: { bills: [{ providerName: "市水务", amountDue: 86.5, status: "UNPAID", currency: "CNY" }] }
    });
    assert.equal(bills.tables[0].columns.some((col) => col.key === "amountDue"), true);
  });

  it("labels benefit workspace campaign and reward tables", () => {
    const view = inspectBusinessResult({
      content: "积分商城与权益工作台 已完成",
      data: {
        capabilityId: "benefit.workspace.query",
        campaigns: [
          { campaignId: "campaign-summer-001", campaignName: "盛夏积分加速", ruleSummary: "消费加速", inventoryRemaining: 1280 }
        ],
        rewards: [
          { rewardId: "r1", rewardName: "咖啡券", rewardType: "COUPON", pointsCost: 500, stockRemaining: 120 }
        ],
        participations: [
          { participationId: "p1", campaignId: "campaign-summer-001", status: "ENROLLED" }
        ],
        attributions: [
          { decisionId: "d1", campaignId: "campaign-summer-001", placementCode: "X" }
        ]
      }
    });
    assert.deepEqual(view.tables.map((t) => t.title), ["积分活动", "可兑奖励"]);
    const campaign = view.tables.find((t) => t.title === "积分活动");
    assert.equal(campaign.columns[0].label, "活动名称");
    assert.equal(campaign.rowActions?.[0]?.kind, "campaign_enroll");
    assert.equal(campaign.rowActions?.[0]?.campaignId, "campaign-summer-001");
  });

  it("shows only campaigns when rewards were sliced away upstream", () => {
    const view = inspectBusinessResult({
      content: "积分活动列表 已完成",
      data: {
        capabilityId: "benefit.workspace.query",
        campaigns: [
          { campaignId: "campaign-summer-001", campaignName: "盛夏积分加速", ruleSummary: "消费加速", inventoryRemaining: 1280 }
        ]
      }
    });
    assert.equal(view.tables.length, 1);
    assert.equal(view.tables[0].title, "积分活动");
  });

  it("shows annualFees for credit-card.annual-fee.query slice", () => {
    const view = inspectBusinessResult({
      content: "信用卡年费查询 已完成",
      data: {
        capabilityId: "credit-card.annual-fee.query",
        annualFees: [
          {
            feeRecordId: "fee-1",
            cardId: "card-1",
            feeYear: 2026,
            assessedAmount: 360,
            waivedAmount: 360,
            waiverRule: "消费满免"
          }
        ],
        requests: [{ requestId: "r1" }]
      }
    });
    assert.equal(view.tables.length, 1);
    assert.equal(view.tables[0].title, "年费记录");
    assert.equal(view.tables[0].columns[0].label, "年费编号");
  });

  it("renders FAQ rows for service.faq.query", () => {
    const view = inspectBusinessResult({
      content: "查询服务常见问题 已完成",
      data: {
        capabilityId: "service.faq.query",
        items: [
          {
            faqId: "faq-annual-001",
            category: "信用卡服务",
            question: "在哪里查询年费并预约卡片权益？",
            answer: "可在信用卡服务中查询年费。"
          }
        ]
      }
    });
    assert.equal(view.kind, "faqs");
    assert.equal(view.primary.title, "在哪里查询年费并预约卡片权益？");
    assert.match(view.primary.value, /年费/);
    assert.equal(view.rows.length, 0);
  });

  it("renders knowledge direct-answer as a single Q&A", () => {
    const view = inspectBusinessResult({
      content: "查询服务常见问题 已完成",
      data: {
        capabilityId: "service.faq.query",
        resultType: "ANSWER",
        faqId: "faq-bm-transfer-limit",
        answer: "限额由渠道、账户、认证强度、客户分层和风险规则共同决定。"
      }
    });
    assert.equal(view.kind, "faqs");
    assert.equal(view.primary.title, "问答");
    assert.match(view.primary.value, /限额由渠道/);
    assert.equal(view.rows.length, 0);
  });

  it("shows the bank fallback when approved knowledge is missing", () => {
    const view = inspectBusinessResult({
      content: "未命中当前有效的审批知识，不能生成直答",
      data: {
        capabilityId: "service.faq.query",
        sourceCode: "APPROVED_KNOWLEDGE_NOT_FOUND",
        failureClass: "NOT_ELIGIBLE"
      }
    });
    assert.equal(view.kind, "faqs");
    assert.match(view.summary, /未命中当前有效的审批知识/);
    assert.equal(view.primary, null);
    assert.equal(view.rows.length, 0);
  });

  it("keeps OpenSearch FAQ as Q&A, not a 20-row dump", () => {
    const items = Array.from({ length: 20 }, (_, i) => ({
      faqId: `faq-${i}`,
      question: i === 0 ? "转账限额规则是什么？" : `相关问题${i}`,
      answer: i === 0 ? "限额由渠道、账户、认证强度决定。" : `答${i}`
    }));
    const view = inspectBusinessResult({
      content: "查询服务常见问题 已完成",
      data: { capabilityId: "service.faq.query", items }
    });
    assert.equal(view.kind, "faqs");
    assert.match(view.primary.value, /限额由渠道/);
    assert.equal(view.rows.length, 3);
    assert.equal(view.rows[0].title, "相关问题1");
    assert.equal(view.rows[0].note, "");
    assert.match(view.summary, /相关问答 3 条/);
  });

  it("prefers Adapter-declared kind over shape-guess", () => {
    const view = inspectBusinessResult({
      content: "查询账户余额 已完成",
      data: {
        card: "result.list",
        title: "查询账户余额",
        kind: "accounts",
        // Misleading txn-shaped noise must not override declared accounts.
        items: [{ transactionId: "tx-1", amount: 1, summary: "噪声" }],
        accounts: [
          { accountName: "工资卡", availableBalance: 100, accountNumberMasked: "****1234" }
        ]
      }
    });
    assert.equal(view.kind, "accounts");
    assert.equal(view.primary.title, "工资卡");
  });

  it("renders result.compare from server-filled columns", () => {
    const view = inspectBusinessResult({
      content: "对比 已完成",
      data: {
        card: "result.compare",
        title: "贷种对比",
        kind: "compare",
        dimensionKeys: ["annualRate", "termMonths"],
        columns: [
          { title: "消费贷", cells: { annualRate: "3.6%", termMonths: "12" } },
          { title: "经营贷", cells: { annualRate: "4.2%", termMonths: "24" } }
        ]
      }
    });
    assert.equal(view.kind, "compare");
    assert.equal(view.primary.title, "贷种对比");
    assert.equal(view.tables.length, 1);
    assert.equal(view.tables[0].rows.length, 2);
    assert.equal(view.tables[0].rows[0][1], "3.6%");
  });

  it("renders guide card as faqs sections", () => {
    const view = inspectBusinessResult({
      content: "说明 已完成",
      data: {
        card: "guide",
        title: "转账限额说明",
        sections: [
          { title: "日累计限额", body: "视认证强度而定。" },
          { title: "单笔限额", body: "以渠道公示为准。" }
        ]
      }
    });
    assert.equal(view.kind, "faqs");
    assert.equal(view.primary.title, "日累计限额");
    assert.match(view.primary.value, /认证强度/);
    assert.equal(view.rows.length, 1);
  });

  it("turns nested category breakdowns into charts, not [object Object]", () => {
    const view = inspectBusinessResult({
      content: "资产负债分析 已完成",
      data: {
        totalAssetsValue: 762653.27,
        totalLiabilitiesValue: 999543.68,
        liabilitiesRatio: 1.3106,
        netWorthValue: -236890.41,
        assetCategories: [
          {
            key: "liquidAssets",
            name: "流动性资产",
            totalValue: 166870.52,
            items: [
              { key: "cash", name: "流动资金", value: 166870.52 },
              { key: "stock", name: "股票", value: 0 }
            ]
          }
        ],
        liabilityCategories: [
          {
            key: "personalUseLiabilities",
            name: "自用性负债",
            totalValue: 986420.18,
            items: [{ key: "residentialPropertyLoan", name: "房屋（自用）贷款", value: 986420.18 }]
          }
        ]
      }
    });
    assert.equal(view.kind, "breakdown");
    assert.equal(view.primary.title, "净资产");
    assert.match(view.primary.value, /-/);
    assert.equal(view.tables.length, 0);
    assert.equal(JSON.stringify(view).includes("[object Object]"), false);
    const assets = view.charts.find((chart) => chart.key === "assetCategories");
    assert.ok(assets);
    assert.equal(assets.slices.length, 1);
    assert.equal(assets.slices[0].label, "流动资金");
    assert.equal(view.charts.some((chart) => chart.key === "liabilityCategories"), true);
  });

  it("charts flat income/expense item arrays", () => {
    const view = inspectBusinessResult({
      content: "收支分析 已完成",
      data: {
        totalAnnualIncome: 216000,
        annualSurplus: 40600,
        annualSurplusRatio: 0.188,
        incomeItems: [
          { key: "salary", name: "工资", value: 180000 },
          { key: "bonus", name: "奖金", value: 24000 }
        ],
        expenseItems: [
          { key: "mortgagePayment", name: "房贷", value: 72000 }
        ]
      }
    });
    assert.equal(view.kind, "breakdown");
    assert.equal(view.primary.title, "年度结余");
    assert.equal(view.charts.length, 2);
    assert.equal(view.charts[0].slices[0].label, "工资");
  });

  it("strips skill resume job logs from the customer summary", () => {
    const view = inspectBusinessResult({
      content: "【本轮客户回复：确认申购】\n基金申购认购 已完成",
      data: { orderId: "sim-fund-order-d983e78b" }
    });
    assert.equal(String(view.summary || "").includes("本轮客户回复"), false);
  });

  it("reads RenderEchart image urls without a frontend chart component", () => {
    assert.deepEqual(resultImageUrls({
      content: "ECharts图表渲染 已完成",
      data: { url: "https://cdn.example/assets/charts/x.png" }
    }), ["https://cdn.example/assets/charts/x.png"]);
  });
});
