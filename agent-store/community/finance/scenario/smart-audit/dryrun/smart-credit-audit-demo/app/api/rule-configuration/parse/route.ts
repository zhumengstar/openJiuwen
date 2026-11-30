import { NextRequest, NextResponse } from 'next/server'
import type { ParseResult } from '@/lib/types/rule-configuration'

// 硬编码模拟数据（演示项目无需真实文件读取）
// 基于《关于实施中小微企业贷款贴息政策的通知》财金〔2026〕4号
const MOCK_POLICY_DATA = {
  '审核规则与要点': [
    {
      '审核要点': '行业领域归属核实',
      '审核规则': [
        '1. 核实企业经营范围及项目投向是否属于"以人工智能等为代表的新兴领域"、"服务器"或"基础软件和工业软件"。'
      ],
      '引用法规': '《通知》一（二）投向领域：支持新能源汽车、工业母机、医药工业、医疗装备、基础软件和工业软件、民用大飞机、服务器、移动通信设备、新型显示、仪器仪表、工业机器人、轨道交通装备、船舶与海洋工程装备、农机装备等相关重点产业链及上下游产业，科技服务、物流服务、信息和软件服务、节能环保服务、生产性租赁服务、商务服务等生产性服务业领域，农、林、牧、渔、农副产品加工业领域，以人工智能等为代表的新兴领域。'
    },
    {
      '审核要点': '主体性质与额度合规性',
      '审核规则': [
        '1. 核对企业信用信息，确认主体属性为"中小微民营企业"。',
        '2. 检查单户贴息贷款规模，累计是否超过5000万元上限。'
      ],
      '引用法规': '《通知》一（三）贴息标准：对2026年1月1日起经办银行发放的、符合条件的中小微民营企业固定资产贷款和中小微民营企业参与项目使用的新型政策性金融工具资金，中央财政按照贷款本金给予年化1.5个百分点、期限不超过2年的贴息支持，单户贴息贷款规模上限5000万元。政策实施期限暂定1年，后续可视情延长。同一笔贷款不得重复享受中央财政其他贴息政策。'
    }
  ]
}

export async function POST(request: NextRequest) {
  try {
    const { policyId } = await request.json()

    // Transform mock data to match ParseResult structure
    const auditPoints = MOCK_POLICY_DATA['审核规则与要点'].map((item, index) => ({
      id: `audit-point-${index + 1}`,
      name: item['审核要点'],
      rules: item['审核规则'].map((ruleContent, ruleIndex) => ({
        id: `rule-${index + 1}-${ruleIndex + 1}`,
        content: ruleContent,
        enabled: true
      })),
      legalReference: item['引用法规'],
      enabled: true
    }))

    const result: ParseResult = {
      policyFileId: policyId,
      policyFileName: '关于实施中小微企业贷款贴息政策的通知.txt',
      policySource: '财政部 财金〔2026〕4号',
      auditPoints,
      totalRulesCount: auditPoints.reduce((sum, ap) => sum + ap.rules.length, 0),
      parsedAt: new Date().toISOString()
    }

    return NextResponse.json(result)
  } catch (error) {
    console.error('Error parsing policy file:', error)
    return NextResponse.json(
      { error: 'Failed to parse policy file' },
      { status: 500 }
    )
  }
}
