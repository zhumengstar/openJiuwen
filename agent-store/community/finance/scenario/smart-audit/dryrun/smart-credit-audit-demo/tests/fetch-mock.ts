/**
 * 全局 fetch mock
 *
 * jsdom 环境下 lib/api/* 使用相对 URL 调 fetch 会直接抛
 * "Failed to parse URL"，这里按 URL 路由返回 data/*.json 中的
 * 真实演示数据（与 app/api 路由行为保持一致）。
 */

import fs from 'node:fs'
import path from 'node:path'
import { vi } from 'vitest'

const DATA_DIR = path.join(process.cwd(), 'data', 'credit-approval')

function jsonResponse(data: unknown, status = 200): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => data,
    text: async () => JSON.stringify(data),
  } as unknown as Response
}

// 与 app/api/rule-configuration/policies/route.ts 保持一致
const POLICY_FILES = [
  {
    id: 'policy-personal-loan-mgmt',
    name: '《个人贷款管理办法》&《示例分行个人信贷业务审核实施细则（示例）》.txt',
    source: '示例金融监督管理总局',
    category: '个人贷款',
    filePath: 'docs/展示材料/规则配置/个人/个人贷款管理办法.txt',
  },
  {
    id: 'policy-sme-subsidy-2026',
    name: '《关于实施中小微企业贷款贴息政策的通知》.txt',
    source: '财政部 财金〔2026〕4号',
    category: '企业贷款',
    filePath: 'docs/展示材料/规则配置/企业/关于实施中小微企业贷款贴息政策的通知.txt',
  },
  {
    id: 'policy-sme-financial-service',
    name: '《商业银行小微企业金融服务监管评价办法》.txt',
    source: '示例金融监督管理总局',
    category: '企业贷款',
    filePath: 'docs/展示材料/规则配置/企业/商业银行小微企业金融服务监管评价办法.txt',
  },
]

// 与 app/api/rule-configuration/parse/route.ts 保持一致
const MOCK_POLICY_DATA = [
  {
    name: '行业领域归属核实',
    rules: [
      '1. 核实企业经营范围及项目投向是否属于"以人工智能等为代表的新兴领域"、"服务器"或"基础软件和工业软件"。',
    ],
    legalReference:
      '《通知》一（二）投向领域：支持新能源汽车、工业母机、医药工业、医疗装备、基础软件和工业软件、民用大飞机、服务器、移动通信设备、新型显示、仪器仪表、工业机器人、轨道交通装备、船舶与海洋工程装备、农机装备等相关重点产业链及上下游产业，科技服务、物流服务、信息和软件服务、节能环保服务、生产性租赁服务、商务服务等生产性服务业领域，农、林、牧、渔、农副产品加工业领域，以人工智能等为代表的新兴领域。',
  },
  {
    name: '主体性质与额度合规性',
    rules: [
      '1. 核对企业信用信息，确认主体属性为"中小微民营企业"。',
      '2. 检查单户贴息贷款规模，累计是否超过5000万元上限。',
    ],
    legalReference:
      '《通知》一（三）贴息标准：对2026年1月1日起经办银行发放的、符合条件的中小微民营企业固定资产贷款和中小微民营企业参与项目使用的新型政策性金融工具资金，中央财政按照贷款本金给予年化1.5个百分点、期限不超过2年的贴息支持，单户贴息贷款规模上限5000万元。政策实施期限暂定1年，后续可视情延长。同一笔贷款不得重复享受中央财政其他贴息政策。',
  },
]

function buildParseResult(policyId: string) {
  const auditPoints = MOCK_POLICY_DATA.map((item, index) => ({
    id: `audit-point-${index + 1}`,
    name: item.name,
    rules: item.rules.map((ruleContent, ruleIndex) => ({
      id: `rule-${index + 1}-${ruleIndex + 1}`,
      content: ruleContent,
      enabled: true,
    })),
    legalReference: item.legalReference,
    enabled: true,
  }))

  return {
    policyFileId: policyId,
    policyFileName: '关于实施中小微企业贷款贴息政策的通知.txt',
    policySource: '财政部 财金〔2026〕4号',
    auditPoints,
    totalRulesCount: auditPoints.reduce((sum, ap) => sum + ap.rules.length, 0),
    parsedAt: new Date().toISOString(),
  }
}

async function handleFetch(input: unknown, init?: RequestInit): Promise<Response> {
  const url = typeof input === 'string' ? input : (input as Request).url
  const method = (init?.method ?? 'GET').toUpperCase()

  // GET /api/credit-approval/:applicationNumber
  const creditApprovalMatch = url.match(/^\/api\/credit-approval\/([^/]+)$/)
  if (creditApprovalMatch) {
    const applicationNumber = creditApprovalMatch[1]
    if (!/^CR\d{10}$/.test(applicationNumber)) {
      return jsonResponse({ error: '无效的申请编号格式' }, 400)
    }
    const dataPath = path.join(DATA_DIR, `${applicationNumber}.json`)
    if (!fs.existsSync(dataPath)) {
      return jsonResponse({ error: '申请数据不存在' }, 404)
    }
    return jsonResponse(JSON.parse(fs.readFileSync(dataPath, 'utf-8')))
  }

  // POST /api/credit-approval/:applicationNumber/decision
  const decisionMatch = url.match(/^\/api\/credit-approval\/([^/]+)\/decision$/)
  if (decisionMatch && method === 'POST') {
    const body = JSON.parse(String(init?.body ?? '{}'))
    return jsonResponse({
      success: true,
      message: '审批决定已提交',
      data: {
        applicationNumber: decisionMatch[1],
        ...body,
        approvalTime: new Date().toISOString(),
      },
    })
  }

  // GET /api/rule-configuration/policies
  if (url === '/api/rule-configuration/policies') {
    return jsonResponse(POLICY_FILES)
  }

  // POST /api/rule-configuration/parse
  if (url === '/api/rule-configuration/parse' && method === 'POST') {
    const body = JSON.parse(String(init?.body ?? '{}'))
    if (!POLICY_FILES.some((p) => p.id === body.policyId)) {
      return jsonResponse({ error: 'Policy not found' }, 404)
    }
    return jsonResponse(buildParseResult(body.policyId))
  }

  return jsonResponse({ error: 'Not found' }, 404)
}

export function installFetchMock() {
  const mock = vi.fn(handleFetch)
  vi.stubGlobal('fetch', mock)
  return mock
}