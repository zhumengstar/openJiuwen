'use client'

import { Zap, Sparkles, Target, TrendingUp, LucideIcon } from 'lucide-react'

interface StatItemProps {
  icon: LucideIcon
  title: string
  points: string[]
  isLast?: boolean
}

function StatItem({ icon: Icon, title, points, isLast }: StatItemProps) {
  return (
    <div className={`flex-1 flex flex-col items-start py-6 px-6 ${!isLast ? 'border-r border-gray-200' : ''}`}>
      {/* 图标 + 标题 */}
      <div className="flex items-center gap-2 mb-4">
        <Icon className="h-5 w-5 text-blue-600" />
        <span className="text-base font-semibold text-gray-800">{title}</span>
      </div>

      {/* 要点列表 */}
      <ul className="space-y-2 text-sm text-gray-600">
        {points.map((point, index) => (
          <li key={index} className="flex items-start">
            <span className="text-blue-500 mr-1.5">•</span>
            <span>{point}</span>
          </li>
        ))}
      </ul>
    </div>
  )
}

const highlights = [
  {
    icon: Zap,
    title: 'AI辅助录入',
    points: [
      '减少90%人工录入工作量',
      '多模态增强AI实现新单据1小时极速适配',
    ],
  },
  {
    icon: Sparkles,
    title: 'AI预审',
    points: [
      '智能拦截错漏，资料退回率直降30%',
      '当场纠错，缩短无效等待周期1-2天',
    ],
  },
  {
    icon: Target,
    title: 'AI辅助审核',
    points: [
      '效率跃升，审查耗时从3天降至1小时',
      '大模型深度推理，提供专家级决策依据',
    ],
  },
  {
    icon: TrendingUp,
    title: 'AI规则生成',
    points: [
      '政策文档一键解析，自动转译审核规则',
      '规避人工理解差异，快速响应政策刷新',
    ],
  },
]

export function FlowHighlights() {
  return (
    <section className="py-6 bg-background">
      <div className="max-w-6xl mx-auto px-4">
        {/* 统计条容器 */}
        <div className="bg-gradient-to-r from-blue-50 to-indigo-50 rounded-xl border border-blue-100 shadow-sm">
          <div className="flex flex-col md:flex-row">
            {highlights.map((item, index) => (
              <StatItem
                key={index}
                {...item}
                isLast={index === highlights.length - 1}
              />
            ))}
          </div>
        </div>
      </div>
    </section>
  )
}