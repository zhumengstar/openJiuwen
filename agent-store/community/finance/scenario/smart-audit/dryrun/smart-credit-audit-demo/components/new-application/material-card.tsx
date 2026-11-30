interface MaterialCardProps {
  name: string
  status: string
  icon: string
}

/**
 * 单个材料卡片
 *
 * 展示材料名称、缩略图、状态
 */
export function MaterialCard({ name, status, icon }: MaterialCardProps) {
  return (
    <div
      className="bg-card border border-border/50 rounded-xl p-4 shadow-sm hover:shadow-lg hover:-translate-y-0.5 hover:border-primary/40 transition-all duration-200"
      data-testid="material-card"
    >
      <div className="space-y-3">
        {/* 缩略图占位符 */}
        <div
          className="w-full aspect-square bg-muted rounded-lg flex items-center justify-center text-4xl"
          data-testid="material-thumbnail"
        >
          {icon}
        </div>

        {/* 材料名称 */}
        <div className="space-y-1">
          <div className="text-sm font-medium text-foreground">{name}</div>
          <div className="text-xs text-muted-foreground">{status}</div>
        </div>
      </div>
    </div>
  )
}
