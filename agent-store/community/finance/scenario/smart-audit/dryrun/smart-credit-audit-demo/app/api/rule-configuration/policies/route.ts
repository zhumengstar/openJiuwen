import { NextResponse } from 'next/server'
import type { PolicyFile } from '@/lib/types/rule-configuration'

export async function GET() {
  const policies: PolicyFile[] = [
    {
      id: 'policy-personal-loan-mgmt',
      name: '《个人贷款管理办法》&《示例分行个人信贷业务审核实施细则（示例）》.txt',
      source: '示例金融监督管理总局',
      category: '个人贷款',
      filePath: 'docs/展示材料/规则配置/个人/个人贷款管理办法.txt'
    },
    {
      id: 'policy-sme-subsidy-2026',
      name: '《关于实施中小微企业贷款贴息政策的通知》.txt',
      source: '财政部 财金〔2026〕4号',
      category: '企业贷款',
      filePath: 'docs/展示材料/规则配置/企业/关于实施中小微企业贷款贴息政策的通知.txt'
    },
    {
      id: 'policy-sme-financial-service',
      name: '《商业银行小微企业金融服务监管评价办法》.txt',
      source: '示例金融监督管理总局',
      category: '企业贷款',
      filePath: 'docs/展示材料/规则配置/企业/商业银行小微企业金融服务监管评价办法.txt'
    }
  ]

  return NextResponse.json(policies)
}
