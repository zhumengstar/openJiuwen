import { LucideIcon } from 'lucide-react'
import { Badge } from '@/components/ui/badge'

interface HighlightCardProps {
  icon: LucideIcon
  title: string
  dataValue: string
  dataLabel: string
  description: string[]
  techBadge: string
}

export function HighlightCard({
  icon: Icon,
  title,
  dataValue,
  dataLabel,
  description,
  techBadge,
}: HighlightCardProps) {
  return (
    <div className="flex-1 min-w-[200px] max-w-[280px] bg-card border border-border/50 rounded-2xl p-6 shadow-sm hover:shadow-lg hover:-translate-y-0.5 hover:border-primary/40 transition-all duration-200">
      {/* 顶部：图标 + 能力名称 */}
      <div className="flex items-center gap-2 mb-6">
        <div className="h-10 w-10 rounded-lg bg-primary/10 flex items-center justify-center flex-shrink-0">
          <Icon className="h-5 w-5 text-primary" />
        </div>
        <h3 className="text-2xl font-bold bg-gradient-to-r from-blue-700 to-blue-400 bg-clip-text text-transparent">{title}</h3>
      </div>

      {/* 中间：核心数据（视觉焦点） */}
      <div className="text-center mb-6">
        <div className="text-[32px] font-bold text-primary leading-none mb-1">
          {dataValue}
        </div>
        <div className="text-xs text-muted-foreground h-4">
          {dataLabel}
        </div>
      </div>

      {/* 场景描述 */}
      <div className="text-center mb-6 space-y-1">
        {description.map((line, index) => (
          <p key={index} className="text-sm text-foreground leading-relaxed">
            {line}
          </p>
        ))}
      </div>

      {/* 底部：技术标签 */}
      <div className="flex justify-center">
        <Badge
          variant="outline"
          className="bg-primary/5 border-primary/20 text-primary text-xs font-medium px-3 py-1"
        >
          {techBadge}
        </Badge>
      </div>
    </div>
  )
}
