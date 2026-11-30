/**
 * Generic business-result parser for MBA tool cards.
 * Turns ExecutionResult { content, data } into labeled fields + tables
 * so every domain reuses one card body (CopilotKit chrome stays outside).
 */

export const FIELD_LABELS = {
  accountAlias: "账户",
  accountName: "账户",
  accountId: "账户编号",
  accountNumberMasked: "账号",
  accountType: "账户类型",
  availableBalance: "可用余额",
  ledgerBalance: "账面余额",
  currency: "币种",
  cardRef: "信用卡",
  statementAmount: "应还金额",
  statementBalance: "账单余额",
  minimumPayment: "最低还款",
  billDate: "账单日",
  dueDate: "还款日",
  paymentDueDate: "还款日",
  payee: "收款人",
  amount: "金额",
  referenceId: "流水号",
  transactionId: "交易号",
  counterparty: "对手方",
  bookedAt: "记账时间",
  direction: "借贷方向",
  cardStatus: "卡状态",
  payrollArrived: "工资到账",
  payrollPeriod: "账期",
  creditedAt: "入账时间",
  employerNameMasked: "代发单位",
  productCode: "产品代码",
  productId: "产品编号",
  productName: "产品名称",
  productType: "产品类型",
  depositType: "存款类型",
  loanType: "贷款类型",
  requestedAmount: "申请金额",
  principal: "本金",
  outstandingPrincipal: "剩余本金",
  originalPrincipal: "原始本金",
  accruedInterest: "应计利息",
  nextRepaymentAmount: "下期还款",
  nextRepaymentDate: "下期还款日",
  creditLimit: "信用额度",
  availableLimit: "可用额度",
  cardName: "卡片",
  cardNumberMasked: "卡号（脱敏）",
  amountDue: "应缴金额",
  providerName: "缴费单位",
  serviceType: "服务类型",
  periodLabel: "账期",
  bills: "待缴账单",
  publicServices: "民生服务",
  termMonths: "期限(月)",
  bondCode: "债券代码",
  bondType: "债券类型",
  insurerName: "保险公司",
  policyType: "保险类型",
  metalCode: "贵金属代码",
  productForm: "产品形式",
  name: "名称",
  domain: "所属域",
  riskLevel: "风险等级",
  returnRate: "参考收益",
  annualRate: "年利率",
  couponRate: "票面利率",
  term: "期限",
  termMonths: "期限(月)",
  minTermMonths: "最短期限(月)",
  maxTermMonths: "最长期限(月)",
  termDescription: "期限说明",
  minimumAmount: "起存金额",
  minAmount: "起贷金额",
  maxAmount: "最高额度",
  minimumInvestment: "起投金额",
  repaymentMethod: "还款方式",
  repaymentMethods: "还款方式",
  coverageSummary: "保障范围",
  basePremium: "起始保费",
  coverageAmount: "保障金额",
  minimumGrams: "起购克数",
  gramIncrement: "递增克数",
  fineness: "成色",
  benchmarkDescription: "业绩比较基准",
  latestNav: "最新净值",
  quotaStatus: "额度状态",
  remainingQuota: "剩余额度",
  salesStatus: "销售状态",
  summary: "摘要",
  days: "查询天数",
  cardType: "卡片类型",
  found: "是否收录",
  cards: "名下账户",
  accounts: "名下账户",
  transactions: "交易明细",
  payrollTransactions: "工资入账",
  items: "列表",
  branches: "附近网点",
  faqs: "常见问题",
  holdings: "持仓明细",
  date: "日期",
  desc: "摘要",
  merchant: "商户",
  category: "分类",
  ordinal: "序号",
  alias: "别名",
  status: "状态",
  menuName: "菜单",
  menuPath: "路径",
  payable: "应缴金额",
  arrived: "是否到账",
  payrollDate: "发薪日",
  marketValue: "市值",
  todayPnl: "当日盈亏",
  holdingCount: "持仓只数",
  cashAssets: "现金资产",
  depositAssets: "存款资产",
  investmentAssets: "投资资产",
  totalAssets: "总资产",
  creditCardLiabilities: "信用卡负债",
  loanLiabilities: "贷款负债",
  totalLiabilities: "总负债",
  netAssets: "净资产",
  costBasis: "成本",
  realizedGain: "已实现收益",
  unrealizedGain: "浮动盈亏",
  incomeAmount: "收益金额",
  dailyLimit: "日限额",
  configuredLimit: "已设限额",
  usedAmount: "已用额度",
  remainingAmount: "剩余额度",
  limitType: "限额类型",
  limitId: "限额编号",
  period: "周期",
  channel: "渠道",
  points: "积分",
  availablePoints: "可用积分",
  frozenPoints: "冻结积分",
  nextExpiryDate: "积分到期日",
  activities: "活动",
  campaigns: "积分活动",
  campaignId: "活动编号",
  campaignName: "活动名称",
  ruleSummary: "活动规则",
  inventoryRemaining: "剩余名额",
  rewards: "可兑奖励",
  rewardId: "奖励编号",
  rewardName: "奖励名称",
  rewardType: "奖励类型",
  pointsCost: "所需积分",
  stockRemaining: "库存",
  participations: "参与记录",
  redemptionOrders: "兑换订单",
  catalog: "可兑清单",
  cost: "所需积分",
  expiring: "即将过期",
  annualFees: "年费记录",
  feeRecordId: "年费编号",
  feeYear: "计费年度",
  assessedAmount: "计收金额",
  waivedAmount: "减免金额",
  waiverRule: "减免规则",
  providers: "开放银行提供方",
  applications: "第三方应用",
  authorizations: "授权记录",
  assets: "跨行资产",
  branchName: "网点",
  branchId: "网点编号",
  address: "地址",
  businessHours: "营业时间",
  queueCount: "排队人数",
  estimatedWaitMinutes: "预计等待(分)",
  distance: "距离",
  question: "问题",
  answer: "解答",
  faqId: "问答编号",
  category: "分类",
  walletBalance: "钱包余额",
  balance: "余额",
  walletId: "钱包编号",
  walletNumberMasked: "钱包号",
  walletType: "钱包类型",
  pair: "货币对",
  mid: "中间价",
  baseCurrency: "基础货币",
  quoteCurrency: "报价货币",
  rate: "汇率",
  rateType: "牌价类型",
  metal: "品种",
  unit: "单位",
  pricePerGram: "元/克",
  bidPrice: "买入价",
  askPrice: "卖出价",
  spread: "点差",
  priceUnit: "计价单位",
  availableGrams: "可售克数",
  identityStrength: "身份强度",
  deviceRisk: "设备风险",
  securityStatus: "安全状态",
  sessionId: "会话",
  queue: "队列",
  deviceBound: "设备绑定",
  gestureLock: "手势锁",
  nameMasked: "姓名",
  displayName: "姓名",
  mobileMasked: "手机号",
  idNumberMasked: "证件号",
  customerLevel: "客户等级",
  profileStatus: "资料状态",
  completionPercent: "资料完整度",
  monthIn: "本月收入",
  monthOut: "本月支出",
  tier: "等级",
  benefits: "权益",
  sms: "短信通知",
  appPush: "推送通知",
  transactionNotificationsEnabled: "交易通知",
  marketingSubscriptionEnabled: "营销订阅",
  securityNotificationsEnabled: "安全通知",
  statutoryNotificationsEnabled: "法定通知",
  analysisVersion: "分析版本",
  totalIncome: "总收入",
  totalExpense: "总支出",
  fundCode: "基金代码",
  fundName: "基金名称",
  holdingUnits: "持有份额",
  availableUnits: "可用份额",
  nav: "净值",
  dividendMode: "分红方式",
  cumulativeGain: "累计收益",
  valuationDate: "估值日",
  oneWeekReturn: "近一周",
  curYearReturn: "今年以来",
  oneYearReturn: "近一年",
  isUserPicked: "自选",
  url: "详情",
  strategyName: "策略名称",
  strategyCode: "策略代码",
  asOf: "数据时间",
  sourceSystem: "数据来源",
  totalAssetsValue: "总资产",
  totalLiabilitiesValue: "总负债",
  netWorthValue: "净资产",
  liabilitiesRatio: "资产负债率",
  netWorthRatio: "净资产比率",
  investableAssets: "可投资产",
  totalAnnualIncome: "年收入",
  totalAnnualExpense: "年支出",
  annualExpenseRatio: "支出占比",
  annualSurplus: "年度结余",
  annualSurplusRatio: "结余率",
  monthlyEssentialExpense: "月必要支出",
  assetCategories: "资产构成",
  liabilityCategories: "负债构成",
  incomeItems: "收入构成",
  expenseItems: "支出构成"
};

const SKIP_KEYS = new Set([
  "resolutionMode",
  "amountBasis",
  "ownerAgentId",
  "childAgentId",
  "nestedAgent",
  "content",
  "message",
  "errorCode",
  "card",
  "title",
  "kind",
  "gateId",
  "adapter",
  "visibility",
  "opened",
  "executed",
  "pathCrumbs",
  "actionLabel",
  "deeplink",
  "resumeToolId",
  "resumeKind",
  "simulated",
  "arguments",
  "id",
  "capabilityId",
  "mcp",
  "tool",
  "raw",
  "isUserPicked",
  "taskResults",
  "executionEvidence",
  "contextWrite",
  "requestId",
  "traceId",
  "nextPageToken",
  "nextCursor",
  "hasMore",
  "stale",
  "recentTransactions",
  "sourceSystems",
  "coveredSourceSystems",
  "missingSourceSystems",
  "assumptions",
  "result",
  "overview",
  "performance",
  "riskExposure",
  "events",
  "dataQuality",
  "asOf",
  "sourceSystem",
  // upstream / orchestration plumbing — never dump to customer cards
  "failureClass",
  "sourceCode",
  "retryable",
  "fieldErrors",
  "nextActions",
  "cause",
  "stack",
  "exception",
  "httpStatus",
  "chartImages"
]);

/** Scalars shown on customer cards; anything else is skipped (not auto-dumped). */
const SCALAR_ALLOW = new Set([
  "accountAlias",
  "accountName",
  "accountNumberMasked",
  "availableBalance",
  "ledgerBalance",
  "currency",
  "cardRef",
  "statementAmount",
  "statementBalance",
  "minimumPayment",
  "billDate",
  "dueDate",
  "paymentDueDate",
  "payee",
  "amount",
  "referenceId",
  "cardStatus",
  "payrollArrived",
  "payrollPeriod",
  "creditedAt",
  "employerNameMasked",
  "productCode",
  "productId",
  "productName",
  "productType",
  "depositType",
  "loanType",
  "bondCode",
  "bondType",
  "insurerName",
  "policyType",
  "metalCode",
  "productForm",
  "riskLevel",
  "returnRate",
  "annualRate",
  "couponRate",
  "term",
  "termMonths",
  "minTermMonths",
  "maxTermMonths",
  "termDescription",
  "minimumAmount",
  "minAmount",
  "maxAmount",
  "minimumInvestment",
  "repaymentMethods",
  "coverageSummary",
  "basePremium",
  "coverageAmount",
  "minimumGrams",
  "gramIncrement",
  "fineness",
  "benchmarkDescription",
  "latestNav",
  "quotaStatus",
  "remainingQuota",
  "salesStatus",
  "days",
  "payable",
  "arrived",
  "payrollDate",
  "marketValue",
  "todayPnl",
  "holdingCount",
  "cashAssets",
  "depositAssets",
  "investmentAssets",
  "totalAssets",
  "creditCardLiabilities",
  "loanLiabilities",
  "totalLiabilities",
  "netAssets",
  "incomeAmount",
  "dailyLimit",
  "configuredLimit",
  "usedAmount",
  "remainingAmount",
  "limitType",
  "period",
  "channel",
  "points",
  "availablePoints",
  "frozenPoints",
  "nextExpiryDate",
  "cost",
  "expiring",
  "campaignName",
  "campaignId",
  "rewardName",
  "pointsCost",
  "branchName",
  "address",
  "businessHours",
  "queueCount",
  "estimatedWaitMinutes",
  "distance",
  "walletBalance",
  "balance",
  "walletType",
  "pair",
  "mid",
  "baseCurrency",
  "quoteCurrency",
  "rate",
  "rateType",
  "metal",
  "unit",
  "pricePerGram",
  "bidPrice",
  "askPrice",
  "spread",
  "priceUnit",
  "availableGrams",
  "identityStrength",
  "deviceRisk",
  "securityStatus",
  "nameMasked",
  "displayName",
  "mobileMasked",
  "idNumberMasked",
  "customerLevel",
  "profileStatus",
  "completionPercent",
  "monthIn",
  "monthOut",
  "tier",
  "sms",
  "appPush",
  "transactionNotificationsEnabled",
  "marketingSubscriptionEnabled",
  "securityNotificationsEnabled",
  "statutoryNotificationsEnabled",
  "analysisVersion",
  "totalIncome",
  "totalExpense",
  "deviceBound",
  "gestureLock",
  "holdingUnits",
  "availableUnits",
  "nav",
  "dividendMode",
  "cumulativeGain",
  "totalAssetsValue",
  "totalLiabilitiesValue",
  "netWorthValue",
  "liabilitiesRatio",
  "netWorthRatio",
  "investableAssets",
  "totalAnnualIncome",
  "totalAnnualExpense",
  "annualExpenseRatio",
  "annualSurplus",
  "annualSurplusRatio",
  "monthlyEssentialExpense"
]);

const FUND_COLUMN_ORDER = [
  "fundCode",
  "fundName",
  "oneWeekReturn",
  "curYearReturn",
  "oneYearReturn",
  "url"
];

/** Catalog rows often ship productName only — surface as fundName for 基金名称. */
function withFundDisplayName(item) {
  if (!item || typeof item !== "object") return item;
  const fundName = String(item.fundName || item.productName || "").trim();
  return fundName ? { ...item, fundName } : item;
}

const PRODUCT_COLUMN_ORDER = [
  "productName",
  "cardName",
  "cardNumberMasked",
  "providerName",
  "principal",
  "outstandingPrincipal",
  "originalPrincipal",
  "accruedInterest",
  "statementBalance",
  "creditLimit",
  "availableLimit",
  "minimumPayment",
  "amountDue",
  "amount",
  "marketValue",
  "nextRepaymentAmount",
  "productCode",
  "productId",
  "productType",
  "depositType",
  "loanType",
  "bondCode",
  "bondType",
  "insurerName",
  "policyType",
  "metalCode",
  "productForm",
  "riskLevel",
  "annualRate",
  "couponRate",
  "termMonths",
  "minTermMonths",
  "maxTermMonths",
  "termDescription",
  "minimumAmount",
  "minAmount",
  "maxAmount",
  "minimumInvestment",
  "repaymentMethods",
  "coverageSummary",
  "basePremium",
  "coverageAmount",
  "minimumGrams",
  "gramIncrement",
  "fineness",
  "benchmarkDescription",
  "latestNav",
  "quotaStatus",
  "remainingQuota",
  "salesStatus",
  "status",
  "currency"
];

const ACCOUNT_COLUMN_ORDER = [
  "accountName",
  "accountAlias",
  "alias",
  "availableBalance",
  "currency"
];

const TXN_COLUMN_ORDER = [
  "bookedAt",
  "date",
  "summary",
  "desc",
  "counterparty",
  "direction",
  "amount",
  "currency"
];

const BRANCH_COLUMN_ORDER = [
  "branchName",
  "distance",
  "address",
  "businessHours",
  "queueCount",
  "estimatedWaitMinutes"
];

const FAQ_COLUMN_ORDER = ["question", "answer"];

/** Payment / transaction limit policy rows (not txn ledger). */
const LIMIT_COLUMN_ORDER = [
  "limitType",
  "configuredLimit",
  "usedAmount",
  "remainingAmount",
  "period",
  "channel",
  "accountId"
];

const HOLDING_COLUMN_ORDER = [
  "fundName",
  "fundCode",
  "productName",
  "productType",
  "marketValue",
  "holdingUnits",
  "unrealizedGain",
  "cumulativeGain",
  "currency"
];

const CAMPAIGN_COLUMN_ORDER = [
  "campaignName",
  "category",
  "ruleSummary",
  "inventoryRemaining",
  "eligibilitySegment"
];

const REWARD_COLUMN_ORDER = [
  "rewardName",
  "rewardType",
  "pointsCost",
  "stockRemaining",
  "validDays",
  "status"
];

export function coerceResult(result) {
  if (result == null || result === "") return null;
  if (typeof result === "string") {
    const text = result.trim();
    if (!text) return null;
    if (text.startsWith("{") || text.startsWith("[")) {
      try {
        return coerceResult(JSON.parse(text));
      } catch {
        return { content: text };
      }
    }
    return { content: text };
  }
  if (typeof result === "object") return result;
  return { content: String(result) };
}

export function fieldLabel(key) {
  if (FIELD_LABELS[key]) return FIELD_LABELS[key];
  const spaced = String(key || "")
    .replace(/[_-]+/g, " ")
    .replace(/([a-z])([A-Z])/g, "$1 $2")
    .trim();
  return spaced || String(key);
}

const LIMIT_TYPE_LABELS = {
  SINGLE_TRANSACTION: "单笔",
  ACCOUNT_DAILY_AGGREGATE: "账户日累计",
  DAILY_AGGREGATE: "日累计",
  CHANNEL_DAILY_AGGREGATE: "渠道日累计",
  MONTHLY_AGGREGATE: "月累计"
};

const PERIOD_LABELS = {
  PER_TRANSACTION: "按笔",
  DAILY: "按日",
  MONTHLY: "按月"
};

const STATUS_LABELS = {
  CREDITED: "已入账",
  PENDING: "处理中",
  FAILED: "失败"
};

const DEPOSIT_TYPE_LABELS = {
  TIME_DEPOSIT: "定期",
  TIME: "定期",
  DEMAND_DEPOSIT: "活期",
  DEMAND: "活期",
  NOTICE: "通知存款"
};

/** Calendar yyyy-MM in local TZ — UI prefers this month's payroll row. */
export function calendarYearMonth(now = new Date()) {
  const y = now.getFullYear();
  const m = String(now.getMonth() + 1).padStart(2, "0");
  return `${y}-${m}`;
}

function formatMoney(value) {
  return Number(value).toLocaleString("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function formatScalar(key, value) {
  if (value === true) return "是";
  if (value === false) return "否";
  if (value == null) return "";
  if (typeof value === "object") return "";
  if (key === "limitType" && LIMIT_TYPE_LABELS[value]) return LIMIT_TYPE_LABELS[value];
  if (key === "period" && PERIOD_LABELS[value]) return PERIOD_LABELS[value];
  if ((key === "status" || key === "cardStatus") && STATUS_LABELS[value]) return STATUS_LABELS[value];
  if (key === "depositType" && DEPOSIT_TYPE_LABELS[value]) return DEPOSIT_TYPE_LABELS[value];
  if (key === "annualRate" && typeof value === "number") {
    return `${(value * 100).toFixed(2)}%`;
  }
  if (key === "channel" && (value === "*" || value === "")) return "全部";
  if (typeof value === "number" && /Ratio$/i.test(String(key || ""))) {
    return `${(value * 100).toFixed(1)}%`;
  }
  if (typeof value === "string" && /Ratio$/i.test(String(key || "")) && /^-?\d+(\.\d+)?$/.test(value.trim())) {
    return `${(Number(value) * 100).toFixed(1)}%`;
  }
  if (typeof value === "number" && /Return$/i.test(String(key || ""))) {
    return `${(value * 100).toFixed(2)}%`;
  }
  if (typeof value === "string" && /Return$/i.test(String(key || "")) && /^-?\d+(\.\d+)?$/.test(value.trim())) {
    return `${(Number(value) * 100).toFixed(2)}%`;
  }
  if (typeof value === "number" && /Value$|Assets$|Liabilities$|Income$|Expense$|Surplus$|Amount$|Principal$|Balance$|Limit$|Interest$|^principal$|^amount$/i.test(String(key || ""))) {
    return formatMoney(value);
  }
  return String(value);
}

function isRowArray(value) {
  return Array.isArray(value) && value.length > 0 && value.every((item) => item && typeof item === "object" && !Array.isArray(item));
}

function sliceLabel(row) {
  const label = row?.name || row?.label || row?.title || row?.category;
  return typeof label === "string" && label.trim() ? label.trim() : "";
}

function sliceAmount(row) {
  const value = row?.totalValue ?? row?.value ?? row?.amount;
  return typeof value === "number" && Number.isFinite(value) ? value : null;
}

function looksLikeSlice(row) {
  return Boolean(sliceLabel(row) && sliceAmount(row) != null);
}

/** Named numeric rows (or nested items) → donut slices. Zeros dropped. */
function collectCharts(data) {
  const charts = [];
  if (!data || typeof data !== "object") return charts;
  for (const [key, value] of Object.entries(data)) {
    if (SKIP_KEYS.has(key) || !isRowArray(value) || !value.some(looksLikeSlice)) continue;
    const raw = [];
    for (const row of value) {
      if (isRowArray(row.items) && row.items.some(looksLikeSlice)) {
        for (const item of row.items) {
          const amount = sliceAmount(item);
          if (amount != null && amount > 0 && sliceLabel(item)) raw.push({ label: sliceLabel(item), value: amount });
        }
      } else {
        const amount = sliceAmount(row);
        if (amount != null && amount > 0 && sliceLabel(row)) raw.push({ label: sliceLabel(row), value: amount });
      }
    }
    if (!raw.length) continue;
    const total = raw.reduce((sum, slice) => sum + slice.value, 0);
    charts.push({
      key,
      title: fieldLabel(key),
      slices: raw.map((slice) => ({
        label: slice.label,
        value: slice.value,
        display: formatMoney(slice.value),
        pct: total > 0 ? `${((slice.value / total) * 100).toFixed(1)}%` : ""
      }))
    });
  }
  return mergeChartImages(charts, data);
}

function mergeChartImages(charts, data) {
  const images = Array.isArray(data?.chartImages) ? data.chartImages : [];
  const url = images
    .map((item) => (item && typeof item.url === "string" ? item.url.trim() : ""))
    .find((item) => /^https?:\/\//i.test(item));
  if (!url) return charts;
  return [{ key: "chartImages", title: "", url, slices: [] }, ...charts];
}

const BREAKDOWN_FIELDS = [
  "totalAssetsValue",
  "totalLiabilitiesValue",
  "liabilitiesRatio",
  "netWorthRatio",
  "investableAssets",
  "totalAnnualIncome",
  "totalAnnualExpense",
  "annualExpenseRatio",
  "annualSurplus",
  "annualSurplusRatio",
  "monthlyEssentialExpense"
];

function breakdownPrimary(data) {
  if (data.netWorthValue != null) {
    return {
      title: fieldLabel("netWorthValue"),
      value: formatScalar("netWorthValue", data.netWorthValue),
      note: data.liabilitiesRatio != null
        ? `${fieldLabel("liabilitiesRatio")} ${formatScalar("liabilitiesRatio", data.liabilitiesRatio)}`
        : ""
    };
  }
  if (data.annualSurplus != null) {
    return {
      title: fieldLabel("annualSurplus"),
      value: formatScalar("annualSurplus", data.annualSurplus),
      note: data.annualSurplusRatio != null
        ? `${fieldLabel("annualSurplusRatio")} ${formatScalar("annualSurplusRatio", data.annualSurplusRatio)}`
        : ""
    };
  }
  if (data.totalAssetsValue != null) {
    return {
      title: fieldLabel("totalAssetsValue"),
      value: formatScalar("totalAssetsValue", data.totalAssetsValue),
      note: ""
    };
  }
  return null;
}

function breakdownFields(data, hide) {
  return BREAKDOWN_FIELDS
    .filter((key) => data[key] != null && !hide.has(key))
    .map((key) => ({ key, label: fieldLabel(key), value: formatScalar(key, data[key]) }));
}

function tryParseRowArray(value) {
  if (isRowArray(value)) return value;
  if (typeof value !== "string") return null;
  const text = value.trim();
  if (!text.startsWith("[")) return null;
  try {
    const parsed = JSON.parse(text);
    return isRowArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function looksLikeJsonBlob(text) {
  if (typeof text !== "string") return false;
  const trimmed = text.trim();
  return (trimmed.startsWith("[") || trimmed.startsWith("{")) && trimmed.length > 40;
}

function hydrateListData(obj, data) {
  let next = { ...data };
  if (!isRowArray(next.items)) {
    const fromContent = tryParseRowArray(obj.content);
    if (fromContent) next = { ...next, items: fromContent };
    else {
      const fromRaw = tryParseRowArray(next.raw);
      if (fromRaw) {
        next = { ...next, items: fromRaw };
        delete next.raw;
      }
    }
  }
  const declaredKind = typeof next.kind === "string" ? next.kind.trim() : "";
  // When Adapter declared kind, do not shape-guess into another list type.
  if (declaredKind) {
    if (declaredKind === "accounts" && isRowArray(next.accounts) && next.accounts[0]
        && typeof next.accounts[0] === "object") {
      const first = next.accounts[0];
      if (next.accountAlias == null && first.accountName) next.accountAlias = first.accountName;
      if (next.availableBalance == null && first.availableBalance != null) {
        next.availableBalance = first.availableBalance;
      }
      if (next.cardStatus == null && first.status) next.cardStatus = first.status;
    }
    if (declaredKind === "branches" && !isRowArray(next.branches) && isRowArray(next.items)) {
      next = { ...next, branches: next.items };
    }
    if (declaredKind === "transactions" && !isRowArray(next.transactions) && isRowArray(next.items)) {
      next = {
        ...next,
        transactions: next.items.map((item) => ({
          ...item,
          merchant: item.merchant || item.merchantName,
          date: item.date || (typeof item.bookedAt === "string" ? item.bookedAt.slice(0, 10) : item.bookedAt),
          desc: item.desc || item.summary
        }))
      };
    }
    if (declaredKind === "faqs" && !isRowArray(next.faqs) && isRowArray(next.items)) {
      next = { ...next, faqs: next.items };
    }
    if (declaredKind === "holdings" && !isRowArray(next.holdings) && isRowArray(next.items)) {
      next = { ...next, holdings: next.items };
    }
    if (declaredKind === "points" && next.availablePoints == null && isRowArray(next.items)
        && next.items[0]?.availablePoints != null) {
      const row = next.items[0];
      next = {
        ...next,
        availablePoints: row.availablePoints,
        points: row.availablePoints,
        cardRef: next.cardRef || row.cardId
      };
    }
    // Still alias fund display name so catalog tables show 基金名称 under any declared kind.
    if (isRowArray(next.items) && next.items[0] && typeof next.items[0] === "object") {
      const row = next.items[0];
      if ((row.fundCode || row.productId) && (row.productName || row.fundName)
          && (row.oneYearReturn != null || row.latestNav != null || row.salesStatus
            || row.minimumInvestment != null || row.oneWeekReturn != null)) {
        next = { ...next, items: next.items.map(withFundDisplayName) };
      }
    }
    if (isRowArray(next.holdings)) {
      next = { ...next, holdings: next.holdings.map(withFundDisplayName) };
    }
    return next;
  }
  // MBA presentation: promote generic items by row shape (not framework).
  if (isRowArray(next.items) && next.items[0] && typeof next.items[0] === "object") {
    const row = next.items[0];
    if (row.payrollPaymentId) {
      const ym = calendarYearMonth();
      const current = next.items.find((item) => String(item.payrollPeriod || "") === ym) || null;
      const credited = current
        && String(current.status || "").toUpperCase() === "CREDITED";
      next = {
        ...next,
        kind: next.kind || "payroll",
        card: next.card || "payroll.credits",
        payrollPeriod: ym,
        payrollArrived: Boolean(credited),
        amount: current?.amount ?? null,
        creditedAt: current?.creditedAt ?? null,
        employerNameMasked: current?.employerNameMasked ?? null,
        items: next.items.map((item) => ({
          ...item,
          currentMonth: String(item.payrollPeriod || "") === ym
        }))
      };
    } else if (!isRowArray(next.branches) && (row.branchName || row.branchId)) {
      next = { ...next, branches: next.items };
    } else if (!isRowArray(next.faqs) && (row.question || row.faqId)) {
      next = { ...next, faqs: next.items };
    } else if (!isRowArray(next.transactions)
        && !row.limitId && !row.configuredLimit && !row.benefitId
        && (row.transactionId || row.merchantName || row.bookedAt
          || (row.amount != null && row.summary))) {
      next = {
        ...next,
        transactions: next.items.map((item) => ({
          ...item,
          merchant: item.merchant || item.merchantName,
          date: item.date || (typeof item.bookedAt === "string" ? item.bookedAt.slice(0, 10) : item.bookedAt),
          desc: item.desc || item.summary
        }))
      };
    } else if (!isRowArray(next.holdings) && row.fundCode
        && (row.marketValue != null || row.holdingUnits != null)) {
      next = { ...next, holdings: next.items };
    } else if (!isRowArray(next.holdings)
        && (row.fundCode || row.productId)
        && (row.productName || row.fundName)
        && (row.oneYearReturn != null || row.latestNav != null || row.salesStatus || row.minimumInvestment != null)) {
      // Catalog / browse lists: expose a single 基金名称 column (fundName) alongside fundCode.
      next = { ...next, items: next.items.map(withFundDisplayName) };
    } else if (next.availablePoints == null && row.availablePoints != null) {
      next = {
        ...next,
        availablePoints: row.availablePoints,
        points: row.availablePoints,
        cardRef: next.cardRef || row.cardId
      };
    }
  }
  if (isRowArray(next.accounts) && next.accounts[0] && typeof next.accounts[0] === "object") {
    const first = next.accounts[0];
    if (next.accountAlias == null && first.accountName) next.accountAlias = first.accountName;
    if (next.availableBalance == null && first.availableBalance != null) {
      next.availableBalance = first.availableBalance;
    }
    if (next.cardStatus == null && first.status) next.cardStatus = first.status;
  }
  return next;
}

function presentKeys(rows) {
  const keys = new Set();
  for (const row of rows) {
    for (const col of Object.keys(row)) {
      if (SKIP_KEYS.has(col) || col.startsWith("_")) continue;
      if (row[col] != null && typeof row[col] === "object") continue;
      keys.add(col);
    }
  }
  return keys;
}

const PAYROLL_COLUMN_ORDER = [
  "payrollPeriod",
  "amount",
  "status",
  "creditedAt",
  "employerNameMasked"
];

const PRODUCT_IDENTITY = new Set([
  "productName",
  "productCode",
  "productId",
  "depositType",
  "loanType",
  "bondCode",
  "insurerName",
  "metalCode",
  "cardName"
]);

const POSITION_COLUMN_ORDER = [
  "productName",
  "cardName",
  "cardNumberMasked",
  "providerName",
  "serviceType",
  "periodLabel",
  "principal",
  "outstandingPrincipal",
  "accruedInterest",
  "statementBalance",
  "creditLimit",
  "availableLimit",
  "minimumPayment",
  "amountDue",
  "amount",
  "marketValue",
  "nextRepaymentAmount",
  "annualRate",
  "depositType",
  "loanType",
  "status",
  "currency"
];

const POSITION_MONEY = new Set([
  "principal",
  "outstandingPrincipal",
  "originalPrincipal",
  "statementBalance",
  "amountDue",
  "amount",
  "marketValue",
  "creditLimit",
  "availableLimit",
  "accruedInterest",
  "nextRepaymentAmount"
]);

/** Prefer domain column allowlist only — never dump leftover technical columns. */
function orderedColumns(rows) {
  const columns = presentKeys(rows);
  const preferredOrders = [
    PAYROLL_COLUMN_ORDER,
    LIMIT_COLUMN_ORDER,
    FUND_COLUMN_ORDER,
    POSITION_COLUMN_ORDER,
    PRODUCT_COLUMN_ORDER,
    ACCOUNT_COLUMN_ORDER,
    TXN_COLUMN_ORDER,
    BRANCH_COLUMN_ORDER,
    FAQ_COLUMN_ORDER,
    HOLDING_COLUMN_ORDER,
    CAMPAIGN_COLUMN_ORDER,
    REWARD_COLUMN_ORDER
  ];
  for (const preferred of preferredOrders) {
    const hit = preferred.filter((col) => columns.has(col));
    if (preferred === PAYROLL_COLUMN_ORDER && columns.has("payrollPeriod") && hit.length >= 2) {
      return hit;
    }
    if (preferred === POSITION_COLUMN_ORDER
        && !(hit.some((col) => POSITION_MONEY.has(col))
          && hit.some((col) => PRODUCT_IDENTITY.has(col) || col === "providerName" || col === "serviceType"))) {
      continue;
    }
    // status+currency alone is not a product catalog — that hid position money.
    if (preferred === PRODUCT_COLUMN_ORDER && !hit.some((col) => PRODUCT_IDENTITY.has(col))) {
      continue;
    }
    if (hit.length >= 2 || (hit.length === 1 && preferred === FUND_COLUMN_ORDER && columns.has("fundCode"))) {
      return hit;
    }
  }
  // Unknown list shape: at most 4 labeled customer fields.
  return [...columns].filter((col) => FIELD_LABELS[col]).slice(0, 4);
}

function isDirectAnswer(data) {
  return data.resultType === "ANSWER"
    || (typeof data.answer === "string" && data.answer.trim() && data.faqId);
}

function isKnowledgeMiss(data, summary, obj) {
  const code = String(data.sourceCode || data.errorCode || "");
  const text = [summary, obj.content, obj.message, data.message]
    .filter((item) => typeof item === "string")
    .join(" ");
  return code === "APPROVED_KNOWLEDGE_NOT_FOUND"
    || /未命中当前有效的审批知识/.test(text);
}

function knowledgeMissSummary(summary, obj, data) {
  const text = [summary, obj.content, obj.message, data.message]
    .find((item) => typeof item === "string" && /未命中当前有效的审批知识/.test(item));
  return text
    ? text.trim()
    : "未命中当前有效的审批知识，不能生成直答。您可以换个说法再问。";
}

function isFailurePayload(data) {
  return data.failureClass != null
    || data.sourceCode != null
    || data.retryable != null
    || (typeof data.errorCode === "string" && data.errorCode.length > 0);
}

function tableTitle(key, rows) {
  const row = rows[0] || {};
  if ((key === "items" || key === "funds") && (row.fundName || row.fundCode)) {
    return "基金列表";
  }
  if (key === "accounts" || key === "cards") return "名下账户";
  if (key === "transactions" || (key === "items" && (row.transactionId || row.bookedAt || row.counterparty)
      && !row.limitId && !row.configuredLimit)) {
    return "交易明细";
  }
  if (key === "items" && (row.limitId || row.configuredLimit)) return "支付限额";
  if (key === "items" && row.payrollPaymentId) return "工资入账";
  if (key === "items" && row.benefitId) return "客户权益";
  if (key === "campaigns" || (key === "items" && row.campaignName)) return "积分活动";
  if (key === "rewards" || (key === "items" && row.rewardName && row.pointsCost != null)) {
    return "可兑奖励";
  }
  if (key === "annualFees" || (key === "items" && row.feeRecordId)) return "年费记录";
  if (key === "authorizations" || (key === "items" && row.authorizationId)) return "授权记录";
  if (key === "applications" || (key === "items" && row.applicationName)) return "第三方应用";
  if (key === "assets" || (key === "items" && row.assetType && row.marketValue != null)) {
    return "跨行资产";
  }
  if (key === "items" && row.availablePoints != null && row.cardId) return "信用卡积分";
  if (key === "branches" || (key === "result" && (row.branchName || row.branchId))) {
    return "附近网点";
  }
  if (key === "faqs" || (key === "items" && (row.question || row.faqId))) {
    return "常见问题";
  }
  if (key === "holdings" || key === "fundList") return "持仓明细";
  return fieldLabel(key);
}

/** Workspace GET is fat; on-card UI only keeps earn/spend lists (keep slices already thinner). */
function allowWorkspaceTable(capabilityId, key, rows) {
  const row = rows[0] || {};
  if (capabilityId === "marketing.attribution.query") {
    return key === "attributions" || (key === "items" && row.decisionId);
  }
  if (capabilityId === "credit-card.annual-fee.query") {
    return key === "annualFees" || (key === "items" && row.feeRecordId);
  }
  if (capabilityId === "benefit.campaigns.query") {
    return key === "campaigns"
      || (key === "items" && (row.campaignName || row.campaignId));
  }
  if (capabilityId === "benefit.rewards.query") {
    return key === "rewards"
      || (key === "items" && row.rewardName && row.pointsCost != null);
  }
  if (capabilityId === "benefit.workspace.query"
      || row.campaignId || row.campaignName || row.rewardId || row.rewardName) {
    return key === "campaigns" || key === "rewards"
      || (key === "items" && (row.campaignName || row.campaignId))
      || (key === "items" && row.rewardName && row.pointsCost != null);
  }
  return true;
}

function summaryFromItems(items) {
  const row = items[0] || {};
  if (row.limitId || row.configuredLimit != null) {
    return `已返回 ${items.length} 条支付限额。`;
  }
  if (row.payrollPaymentId) {
    const ym = calendarYearMonth();
    const current = items.find((item) => String(item.payrollPeriod || "") === ym);
    if (current && String(current.status || "").toUpperCase() === "CREDITED") {
      return `本月（${ym}）工资已入账 ${formatMoney(current.amount ?? 0)} 元；另有历史 ${items.length - 1} 笔。`;
    }
    if (current) {
      return `本月（${ym}）工资状态：${formatScalar("status", current.status)}；共 ${items.length} 笔记录。`;
    }
    return `本月（${ym}）尚未入账；历史共 ${items.length} 笔。`;
  }
  if (row.benefitId) {
    return `已返回 ${items.length} 项客户权益。`;
  }
  if (row.availablePoints != null && (row.cardId || row.customerId)) {
    return `已返回 ${items.length} 条积分余额。`;
  }
  const names = items
    .map((item) => item.fundName || item.name || item.strategyName || item.title || item.branchName || item.question)
    .filter((name) => typeof name === "string" && name.trim())
    .map((name) => name.trim())
    .slice(0, 6);
  if (!names.length) return `已返回 ${items.length} 条（不构成推荐）。`;
  if (row.branchName) {
    return `附近网点：${names.join("、")}${items.length > names.length ? " 等" : ""}（共 ${items.length} 家）。`;
  }
  if (row.question) {
    return `相关问答 ${items.length} 条。`;
  }
  if (row.transactionId || row.bookedAt) {
    return `已返回 ${items.length} 笔交易明细。`;
  }
  const joined = names.join("、") + (items.length > names.length ? " 等" : "");
  return `近期热门：${joined}（共 ${items.length} 只，不构成推荐）。`;
}

/** Image URLs already returned by MCP (e.g. RenderEchart). Not a frontend chart. */
export function resultImageUrls(result) {
  const obj = coerceResult(result);
  if (!obj) return [];
  const data = (obj.data && typeof obj.data === "object" && !Array.isArray(obj.data)) ? obj.data : obj;
  const urls = [];
  const push = (value) => {
    const url = String(value || "").trim();
    if (!/^https?:\/\//i.test(url)) return;
    if (!(/\.(png|jpe?g|gif|webp)(\?|#|$)/i.test(url) || /\/charts\//i.test(url))) return;
    if (!urls.includes(url)) urls.push(url);
  };
  push(data.url);
  if (Array.isArray(data.chartImages)) {
    for (const item of data.chartImages) push(item?.url);
  }
  return urls;
}

export function parseBusinessResult(result) {
  const view = inspectBusinessResult(result);
  return { summary: view.summary, fields: view.fields, tables: view.tables };
}

/**
 * kinds: failure | accounts | transactions | branches | faqs | holdings | wealth | points | compare | generic
 * Prefer data.card / data.kind from Adapter; hydrateListData only when kind undeclared.
 */
export function inspectBusinessResult(result) {
  const obj = coerceResult(result);
  if (!obj) {
    return emptyView();
  }
  let data = (obj.data && typeof obj.data === "object" && !Array.isArray(obj.data))
    ? { ...obj.data }
    : { ...obj };
  data = hydrateListData(obj, data);
  const summary = pickSummary(obj, data);

  if (isKnowledgeMiss(data, summary, obj)) {
    const miss = knowledgeMissSummary(summary, obj, data);
    return {
      kind: "faqs",
      summary: miss,
      primary: null,
      rows: [],
      fields: [],
      tables: []
    };
  }

  if (isDirectAnswer(data)) {
    return {
      kind: "faqs",
      summary: null,
      primary: {
        title: "问答",
        value: String(data.answer || "").trim(),
        note: ""
      },
      rows: [],
      fields: [],
      tables: []
    };
  }

  if (isFailurePayload(data) || looksLikeFailureContent(summary, obj)) {
    return {
      kind: "failure",
      summary: customerFailureSummary(summary, obj, data),
      primary: null,
      rows: [],
      fields: [],
      tables: []
    };
  }

  const declaredCard = typeof data.card === "string" ? data.card.trim() : "";
  const declaredKind = typeof data.kind === "string" ? data.kind.trim() : "";

  // result.compare: server-filled columns; model only picks ids/dimensions.
  if (declaredCard === "result.compare" || declaredKind === "compare") {
    const columns = Array.isArray(data.columns) ? data.columns : [];
    const dimensionKeys = Array.isArray(data.dimensionKeys)
      ? data.dimensionKeys.map((k) => String(k))
      : [];
    return {
      kind: "compare",
      summary: summary || (typeof data.title === "string" ? data.title : null),
      primary: typeof data.title === "string" && data.title.trim()
        ? { title: data.title.trim(), value: "", note: "" }
        : null,
      rows: [],
      fields: [],
      tables: columns.length
        ? [{
            key: "compare",
            title: typeof data.title === "string" ? data.title : "对比",
            columns: dimensionKeys.length
              ? [
                  { key: "_label", label: "维度" },
                  ...columns.map((col, i) => ({
                    key: `c${i}`,
                    label: String(col?.title || col?.name || col?.productName || `方案${i + 1}`)
                  }))
                ]
              : columns.map((col, i) => ({
                  key: `c${i}`,
                  label: String(col?.title || col?.name || `方案${i + 1}`)
                })),
            rows: compareTableRows(dimensionKeys, columns)
          }]
        : [],
      dimensionKeys,
      columns
    };
  }

  // guide: FAQ / policy explanation card.
  if (declaredCard === "guide") {
    if (isRowArray(data.faqs) || isRowArray(data.sections)) {
      const faqs = isRowArray(data.faqs) ? data.faqs : data.sections.map((section) => ({
        question: section.title || section.heading || "说明",
        answer: section.body || section.content || section.text || ""
      }));
      const top = faqs[0] || {};
      const related = faqs.slice(1, 4);
      return {
        kind: "faqs",
        summary: typeof data.title === "string" ? data.title : (summary || null),
        primary: {
          title: String(top.question || data.title || "说明").trim(),
          value: String(top.answer || "").trim(),
          note: ""
        },
        rows: related.map((row) => ({
          title: String(row.question || "相关").trim(),
          value: "",
          note: ""
        })),
        fields: [],
        tables: []
      };
    }
  }

  if (isRowArray(data.accounts) || isRowArray(data.cards)) {
    const rows = (data.accounts || data.cards).map(accountRow);
    const primary = rows[0] || null;
    return {
      kind: "accounts",
      summary: summary || (primary
        ? `「${primary.title}」${primary.last4 ? `尾号 ${primary.last4}，` : ""}可用余额 ${primary.value}`
        : null),
      primary,
      rows,
      fields: [],
      tables: []
    };
  }

  // Payroll credits: hero = this calendar month; history stays in rows.
  if (declaredKind === "payroll" || declaredCard === "payroll.credits"
      || (isRowArray(data.items) && data.items[0]?.payrollPaymentId)) {
    const ym = String(data.payrollPeriod || calendarYearMonth());
    const items = isRowArray(data.items) ? data.items : [];
    const arrived = data.payrollArrived === true
      || items.some((item) => String(item.payrollPeriod || "") === ym
        && String(item.status || "").toUpperCase() === "CREDITED");
    const amountText = data.amount != null ? formatMoney(data.amount) : "";
    return {
      kind: "payroll",
      summary: summary || summaryFromItems(items.length ? items : [{ payrollPaymentId: "x" }]),
      primary: {
        title: `本月工资（${ym}）`,
        value: arrived ? (amountText ? `${amountText} 元` : "已入账") : "未入账",
        note: arrived
          ? (data.employerNameMasked ? `代发：${data.employerNameMasked}` : "状态：已入账")
          : "本月尚无 CREDITED 记录"
      },
      rows: items.map((item) => ({
        title: String(item.payrollPeriod || "账期"),
        value: item.amount != null ? `${formatMoney(item.amount)} 元` : formatScalar("status", item.status),
        note: [
          item.currentMonth || String(item.payrollPeriod || "") === ym ? "本月" : "",
          formatScalar("status", item.status),
          item.employerNameMasked || ""
        ].filter(Boolean).join(" · ")
      })),
      fields: [],
      tables: []
    };
  }

  // Points ledger rows often ship with availablePoints — prefer points card over txn dump.
  if (data.availablePoints != null || data.frozenPoints != null) {
    const fields = scalarFields(data);
    const tables = [];
    if (isRowArray(data.transactions)) {
      const columns = orderedColumns(data.transactions);
      if (columns.length) {
        tables.push({
          key: "transactions",
          title: "积分明细",
          columns: columns.map((col) => ({ key: col, label: fieldLabel(col) })),
          rows: data.transactions.map((row) => columns.map((col) => formatScalar(col, row[col])))
        });
      }
    }
    return {
      kind: "points",
      summary: summary || `可用积分 ${formatScalar("availablePoints", data.availablePoints)}`,
      primary: data.availablePoints != null
        ? { title: "可用积分", value: formatScalar("availablePoints", data.availablePoints), note: "" }
        : null,
      rows: [],
      fields,
      tables
    };
  }

  if (isRowArray(data.transactions)) {
    return {
      kind: "transactions",
      summary: summary || summaryFromItems(data.transactions),
      primary: null,
      rows: data.transactions.map(txnRow),
      fields: [],
      tables: []
    };
  }

  if (isRowArray(data.branches)) {
    return {
      kind: "branches",
      summary: summary || summaryFromItems(data.branches),
      primary: null,
      rows: data.branches.map(branchRow),
      fields: [],
      tables: []
    };
  }

  if (isRowArray(data.faqs)) {
    const faqs = data.faqs;
    const top = faqs[0] || {};
    const related = faqs.slice(1, 4);
    return {
      kind: "faqs",
      summary: related.length ? `相关问答 ${related.length} 条` : (summary || null),
      primary: {
        title: String(top.question || "问答").trim(),
        value: String(top.answer || "").trim(),
        note: ""
      },
      rows: related.map((row) => ({
        title: String(row.question || "相关问答").trim(),
        value: "",
        note: ""
      })),
      fields: [],
      tables: []
    };
  }

  if ((data.service && (isRowArray(data.objects) || isRowArray(data.requests)))
      || String(data.queryCapabilityId || "").startsWith("special-service.")
      || (data.serviceCode && (isRowArray(data.objects) || isRowArray(data.items)))) {
    const objects = isRowArray(data.objects) ? data.objects : [];
    const requests = isRowArray(data.requests) ? data.requests : [];
    const tables = [];
    if (objects.length) {
      const columns = orderedColumns(objects);
      tables.push({
        key: "objects",
        title: "服务对象",
        columns: columns.map((col) => ({ key: col, label: fieldLabel(col) })),
        rows: objects.map((row) => columns.map((col) => formatScalar(col, row[col])))
      });
    }
    if (requests.length) {
      const columns = orderedColumns(requests);
      tables.push({
        key: "requests",
        title: "服务申请",
        columns: columns.map((col) => ({ key: col, label: fieldLabel(col) })),
        rows: requests.map((row) => columns.map((col) => formatScalar(col, row[col])))
      });
    }
    const serviceName = typeof data.service === "object"
      ? (data.service.serviceName || data.service.name || data.service.label)
      : String(data.service);
    return {
      kind: "special_service",
      summary: summary || (serviceName ? `${serviceName}工作台已加载` : "特色服务工作台已加载"),
      primary: serviceName
        ? { title: "特色服务", value: String(serviceName), note: "" }
        : null,
      rows: [],
      fields: scalarFields(typeof data.service === "object" ? data.service : {}),
      tables
    };
  }

  if (isRowArray(data.holdings) || isRowArray(data.fundList)
      || (isRowArray(data.items) && looksLikeHoldings(data.items))) {
    const holdings = data.holdings || data.fundList || data.items;
    return {
      kind: "holdings",
      summary: summary || `持仓 ${holdings.length} 笔`,
      primary: wealthPrimary(data),
      rows: holdings.map(holdingRow),
      fields: wealthFields(data),
      tables: []
    };
  }

  if (isRowArray(data.items) && looksLikeMoneyPositions(data.items)) {
    return {
      kind: "holdings",
      summary: summary && !/已完成$/.test(String(summary)) ? summary : null,
      primary: null,
      rows: data.items.map(positionRow),
      fields: [],
      tables: []
    };
  }

  const charts = collectCharts(data);
  if (charts.length
      || data.totalAssetsValue != null
      || data.netWorthValue != null
      || data.totalAnnualIncome != null
      || data.annualSurplus != null) {
    const primary = breakdownPrimary(data);
    const hide = new Set();
    if (primary?.title === fieldLabel("netWorthValue")) hide.add("netWorthValue").add("liabilitiesRatio");
    if (primary?.title === fieldLabel("annualSurplus")) hide.add("annualSurplus").add("annualSurplusRatio");
    if (primary?.title === fieldLabel("totalAssetsValue")) hide.add("totalAssetsValue");
    return {
      kind: "breakdown",
      summary,
      primary,
      rows: [],
      fields: breakdownFields(data, hide),
      tables: [],
      charts
    };
  }

  if (data.totalAssets != null || data.netAssets != null || data.availableBalance != null) {
    const fields = wealthFields(data);
    return {
      kind: "wealth",
      summary,
      primary: wealthPrimary(data) || balancePrimary(data),
      rows: [],
      fields: fields.length ? fields : scalarFields(data),
      tables: []
    };
  }

  // Funds / activities / catalog / unknown — fall back to labeled tables (already allowlisted).
  const fields = [];
  const tables = [];
  const leftoverCharts = collectCharts(data);
  const chartKeys = new Set(leftoverCharts.map((chart) => chart.key));
  const capabilityId = String(data.capabilityId || "").trim();
  for (const [key, value] of Object.entries(data)) {
    if (SKIP_KEYS.has(key) || key.startsWith("_") || key === "content" || key === "message") continue;
    if (chartKeys.has(key)) continue;
    if (isRowArray(value)) {
      if (!allowWorkspaceTable(capabilityId, key, value)) continue;
      const columns = orderedColumns(value);
      if (!columns.length) continue;
      const table = {
        key,
        title: tableTitle(key, value),
        columns: columns.map((col) => ({ key: col, label: fieldLabel(col) })),
        rows: value.map((row) => columns.map((col) => formatScalar(col, row[col])))
      };
      if (key === "campaigns" || (key === "items" && value[0]?.campaignName && value[0]?.campaignId)) {
        table.rowActions = value.map((row) => ({
          kind: "campaign_enroll",
          campaignId: String(row.campaignId || "").trim(),
          label: String(row.campaignName || row.campaignId || "活动").trim()
        }));
      }
      if (key === "activities" || key === "catalog") {
        table.rowActions = value.map((row) => ({
          kind: "local_complete",
          label: String(row.title || row.name || row.activityName || row[columns[0]] || "该项").trim()
        }));
      }
      tables.push(table);
      continue;
    }
    if (value != null && typeof value !== "object" && SCALAR_ALLOW.has(key)) {
      fields.push({ key, label: fieldLabel(key), value: formatScalar(key, value) });
    }
  }
  return {
    kind: tables.length ? "list" : "generic",
    summary,
    primary: null,
    rows: [],
    fields,
    tables,
    charts: leftoverCharts
  };
}

function emptyView() {
  return { kind: "empty", summary: null, primary: null, rows: [], fields: [], tables: [], charts: [] };
}

function looksLikeFailureContent(summary, obj) {
  const text = [summary, obj.content, obj.message].filter((x) => typeof x === "string").join(" ");
  return /upstream request failed|UPSTREAM_TRANSPORT|TEMPORARY_FAILURE/i.test(text);
}

function accountRow(row) {
  const title = String(row.accountName || row.accountAlias || row.alias || "账户").trim();
  const value = formatScalar("availableBalance", row.availableBalance ?? row.ledgerBalance ?? "");
  const last4 = last4FromMasked(row.accountNumberMasked || row.cardNumberMasked || row.cardNoMasked);
  const noteParts = [];
  if (last4) noteParts.push(`尾号 ${last4}`);
  if (row.currency) noteParts.push(String(row.currency));
  if (row.status) noteParts.push(`账户状态：${formatScalar("status", row.status)}`);
  return { title, value, note: noteParts.join(" · "), last4 };
}

/** Prefer last 4 digits from masked PAN / account number. */
export function last4FromMasked(masked) {
  const digits = String(masked || "").replace(/\D/g, "");
  if (digits.length >= 4) return digits.slice(-4);
  const m = String(masked || "").match(/(\d{4})\s*$/);
  return m ? m[1] : "";
}

function txnRow(row) {
  const title = String(row.summary || row.desc || row.counterparty || "交易").trim();
  const value = formatScalar("amount", row.amount ?? "");
  const note = String(row.bookedAt || row.date || "").replace("T", " ").slice(0, 16);
  return { title, value, note };
}

function branchRow(row) {
  const title = String(row.branchName || "网点").trim();
  const value = String(row.distance || "").trim();
  const services = Array.isArray(row.services) ? row.services.join("、") : "";
  const note = [row.address, row.businessHours, services && `业务范围：${services}`]
    .filter(Boolean).join("；").trim();
  return { title, value, note };
}

function faqRow(row) {
  return {
    title: String(row.question || "问答").trim(),
    value: "",
    note: String(row.answer || "").trim()
  };
}

function holdingRow(row) {
  const name = String(row.productName || row.fundName || "").trim();
  const code = String(row.fundCode || row.productId || "").trim();
  const title = name && code ? `${name}（${code}）`
    : (name || code || "持仓");
  const value = formatScalar("marketValue", row.marketValue ?? row.holdingUnits ?? "");
  const note = row.unrealizedGain != null
    ? `浮动 ${formatScalar("unrealizedGain", row.unrealizedGain)}`
    : row.cumulativeGain != null
      ? `累计 ${formatScalar("cumulativeGain", row.cumulativeGain)}`
      : String(row.productType || "").trim();
  return { title, value, note };
}

function positionRow(row) {
  const title = String(row.productName || row.cardName || "持仓").trim();
  const value = formatScalar(
    "principal",
    row.principal ?? row.outstandingPrincipal ?? row.statementBalance ?? ""
  );
  const type = formatScalar("depositType", row.depositType || row.loanType || "");
  const rate = row.annualRate != null ? `年利率 ${formatScalar("annualRate", row.annualRate)}` : "";
  const interest = row.accruedInterest != null
    ? `应计利息 ${formatScalar("accruedInterest", row.accruedInterest)}`
    : "";
  return { title, value, note: [type, rate, interest].filter(Boolean).join(" · ") };
}

function looksLikeMoneyPositions(rows) {
  const first = rows[0];
  if (first == null || typeof first !== "object") return false;
  return first.principal != null
    || first.outstandingPrincipal != null
    || first.accruedInterest != null;
}

function looksLikeHoldings(rows) {
  const first = rows[0];
  if (first == null || typeof first !== "object") return false;
  // Positions have units / positionId / cost; catalog/MCP popular funds have returns/url.
  if (first.oneWeekReturn != null || first.url != null) return false;
  return first.holdingUnits != null
    || first.positionId != null
    || first.availableUnits != null
    || first.costBasis != null
    || (first.marketValue != null && first.fundCode != null);
}

/** Build compare table rows from dimension keys × server-filled columns. */
function compareTableRows(dimensionKeys, columns) {
  if (!Array.isArray(dimensionKeys) || !dimensionKeys.length || !Array.isArray(columns)) {
    return [];
  }
  return dimensionKeys.map((key) => {
    const label = fieldLabel(key) || String(key);
    const cells = [label];
    for (const col of columns) {
      const cellsMap = col && typeof col === "object" ? (col.cells || col.values || col) : {};
      const raw = cellsMap[key];
      cells.push(raw == null || raw === "" ? "—" : String(raw));
    }
    return cells;
  });
}

function balancePrimary(data) {
  const title = data.accountAlias || data.accountName;
  const value = data.availableBalance ?? data.balance;
  if (title == null && value == null) return null;
  return {
    title: String(title || "可用余额"),
    value: formatScalar("availableBalance", value ?? ""),
    note: data.currency ? String(data.currency) : ""
  };
}

function wealthPrimary(data) {
  if (data.totalAssets == null && data.netAssets == null) return null;
  return {
    title: data.totalAssets != null ? "总资产" : "净资产",
    value: formatScalar("totalAssets", data.totalAssets ?? data.netAssets),
    note: data.netAssets != null && data.totalAssets != null
      ? `净资产 ${formatScalar("netAssets", data.netAssets)}`
      : ""
  };
}

function wealthFields(data) {
  return ["cashAssets", "depositAssets", "investmentAssets", "totalLiabilities", "netAssets", "totalAssets"]
    .filter((key) => data[key] != null && !(key === "totalAssets" || key === "netAssets"))
    .map((key) => ({ key, label: fieldLabel(key), value: formatScalar(key, data[key]) }));
}

function scalarFields(data) {
  return Object.entries(data)
    .filter(([key, value]) => SCALAR_ALLOW.has(key) && value != null && typeof value !== "object")
    .map(([key, value]) => ({ key, label: fieldLabel(key), value: formatScalar(key, value) }));
}

function customerFailureSummary(summary, obj, data) {
  if (typeof summary === "string" && summary.trim() && !/failureClass|sourceCode|UPSTREAM_|TEMPORARY_/i.test(summary)) {
    // Prefer adapter Chinese copy when present; rewrite bare transport nulls.
    if (/upstream request failed/i.test(summary)) {
      return "暂时无法连接银行服务，请稍后重试。";
    }
    return summary.trim();
  }
  const raw = [obj.content, obj.message, data.message].find((item) => typeof item === "string" && item.trim());
  if (raw && /upstream request failed/i.test(raw)) {
    return "暂时无法连接银行服务，请稍后重试。";
  }
  return "办理未完成，请稍后重试或换一种说法。";
}

function isInlineAskProse(text) {
  if (typeof text !== "string") return false;
  const t = text.trim();
  if (!t) return false;
  if (/[①②③④⑤⑥⑦⑧⑨⑩]/.test(t)) return true;
  if (/(?:请选择|请问你想|还哪张|确认吗|还是自定义|想看哪)/.test(t)) return true;
  return false;
}

function hasListRows(data) {
  return isRowArray(data.items) || isRowArray(data.fundList) || isRowArray(data.holdings)
    || isRowArray(data.catalog);
}

function stripJobLog(text) {
  return String(text || "").replace(/^【本轮客户回复：[^\]]+】\s*/g, "").trim();
}

function pickSummary(obj, data) {
  if (typeof data.title === "string" && data.title.trim()) {
    const content = stripJobLog(obj.content);
    const title = stripJobLog(data.title);
    // Prefer structured title over transport "查询X 已完成".
    // Skip selection/ask prose — that belongs in the assistant bubble, not the tool card.
    if ((!content || /已完成$/.test(content)) && !(hasListRows(data) && isInlineAskProse(title))) {
      return title;
    }
  }
  const candidates = [obj.content, obj.message, obj.summary, data.summary];
  let soft = null;
  for (const item of candidates) {
    if (typeof item === "string" && item.trim() && !looksLikeJsonBlob(item)) {
      const text = stripJobLog(item);
      if (!text) continue;
      // Prefer derived summaries over generic "…已完成" when structured data exists.
      if (/已完成$/.test(text)) {
        soft = soft || text;
        continue;
      }
      // Ask/selection prose belongs in the assistant bubble, not the tool card.
      if (hasListRows(data) && isInlineAskProse(text)) {
        continue;
      }
      return text;
    }
  }
  if (isRowArray(data.accounts) || isRowArray(data.cards)) {
    const rows = data.accounts || data.cards;
    const first = rows[0] || {};
    const name = first.accountName || first.accountAlias || first.alias || data.accountAlias;
    const balance = first.availableBalance ?? data.availableBalance;
    if (name && balance != null) return `「${name}」可用余额 ${balance}`;
    if (balance != null) return `余额 ${balance}`;
    return `已查询到 ${rows.length} 个账户。`;
  }
  if (isRowArray(data.transactions)) {
    return summaryFromItems(data.transactions);
  }
  if (isRowArray(data.branches)) {
    return summaryFromItems(data.branches);
  }
  if (isRowArray(data.faqs)) {
    return summaryFromItems(data.faqs);
  }
  if (isRowArray(data.holdings) || isRowArray(data.fundList)
      || (isRowArray(data.items) && looksLikeHoldings(data.items))) {
    const rows = data.holdings || data.fundList || data.items;
    return `持仓 ${rows.length} 笔` + (data.totalAssets != null ? `，总资产 ${data.totalAssets}` : "") + "。";
  }
  if (isRowArray(data.items)) {
    return summaryFromItems(data.items);
  }
  const balance = data.availableBalance ?? data.balance ?? data.amount;
  if (balance != null && (data.accountAlias || data.accountName)) {
    return `「${data.accountAlias || data.accountName}」可用余额 ${balance}`;
  }
  if (balance != null) return `余额 ${balance}`;
  if (data.totalAssets != null || data.netAssets != null) {
    const parts = [];
    if (data.totalAssets != null) parts.push(`总资产 ${data.totalAssets}`);
    if (data.netAssets != null) parts.push(`净资产 ${data.netAssets}`);
    return parts.join("，");
  }
  if (data.netWorthValue != null && data.totalAssetsValue != null) {
    return `总资产 ${formatScalar("totalAssetsValue", data.totalAssetsValue)}，净资产 ${formatScalar("netWorthValue", data.netWorthValue)}`;
  }
  if (data.annualSurplus != null && data.totalAnnualIncome != null) {
    return `年收入 ${formatScalar("totalAnnualIncome", data.totalAnnualIncome)}，结余 ${formatScalar("annualSurplus", data.annualSurplus)}`;
  }
  return stripJobLog(soft);
}

export function isNavMenuTool(name, result) {
  if (String(name || "").startsWith("cap.nav.")) return true;
  const obj = coerceResult(result);
  if (!obj) return false;
  const data = (obj.data && typeof obj.data === "object" && !Array.isArray(obj.data))
    ? obj.data
    : obj;
  return data.card === "nav.menu"
    || data.adapter === "nav-menu"
    || data.visibility === "MENU";
}

/**
 * Optional card-level primary action (e.g. resume after leave-app).
 * Activity / catalog lists use per-row「去完成」only — no duplicate card pill.
 */
export function parseToolAction(name, result) {
  const obj = coerceResult(result);
  if (!obj) return null;
  const data = (obj.data && typeof obj.data === "object" && !Array.isArray(obj.data))
    ? obj.data
    : obj;
  if (isRowArray(data.activities) || isRowArray(data.catalog)) {
    return null;
  }
  const actionLabel = String(data.actionLabel || "").trim();
  if (!actionLabel) return null;
  const toolId = String(data.resumeToolId || data.capabilityId || name || "").trim();
  return {
    actionLabel,
    deeplink: String(data.deeplink || "").trim(),
    resumeKind: String(data.resumeKind || "benefits_lead_out").trim(),
    resumeToolId: toolId,
    toast: String(data.actionToast || `${actionLabel}（演示：已跳转活动页）`).trim()
  };
}

export function parseNavMenuResult(name, result, parameters) {
  const obj = coerceResult(result) || {};
  const data = (obj.data && typeof obj.data === "object" && !Array.isArray(obj.data))
    ? obj.data
    : obj;
  const args = parameters && typeof parameters === "object" && !Array.isArray(parameters)
    ? parameters
    : {};
  const menuName = String(
    data.menuName
    || args.menuName
    || menuNameFromContent(obj.content)
    || menuNameFromId(name)
    || "相关服务"
  ).trim();
  const crumbs = Array.isArray(data.pathCrumbs) && data.pathCrumbs.length
    ? data.pathCrumbs.map((item) => String(item)).filter(Boolean)
    : String(data.menuPath || "").split(/\s*[›>／/]\s*/).map((item) => item.trim()).filter(Boolean);
  const path = crumbs.length ? crumbs : ["手机银行", menuName];
  const summary = typeof obj.content === "string" && obj.content.trim()
    && !/\[SIMULATED\s+TOOL\]/i.test(obj.content)
    ? obj.content.trim()
    : `${menuName}入口在「${menuName}」菜单，可以从这里打开。`;
  return {
    menuName,
    crumbs: path,
    menuPath: String(data.menuPath || path.join(" › ")),
    summary,
    capabilityId: String(data.capabilityId || name || ""),
    actionLabel: String(data.actionLabel || `打开「${menuName}」`)
  };
}

function menuNameFromContent(content) {
  const text = String(content || "").trim();
  if (!text) return "";
  let match = text.match(/\[SIMULATED\s+TOOL\]\s*打开(.+?)\s*已完成/);
  if (match) return match[1].trim();
  match = text.match(/打开(.+?)\s*已完成/);
  if (match) return match[1].trim();
  match = text.match(/(.+?)入口在「([^」]+)」/);
  if (match) return String(match[2] || match[1]).trim();
  return "";
}

function menuNameFromId(name) {
  const id = String(name || "");
  const sep = id.lastIndexOf("_");
  if (id.startsWith("cap.nav.") && sep > 0) {
    const suffix = id.slice(sep + 1);
    if (!suffix || /^ref-/i.test(suffix)) return "";
    return suffix;
  }
  return "";
}
