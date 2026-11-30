interface FlowCardProps {
  step: string
  highlight: string
  value: string
}

export function FlowCard({ step, highlight, value }: FlowCardProps) {
  return (
    <div className="bg-card border border-border/50 rounded-xl px-6 py-4 min-w-[200px] max-w-[220px] shadow-sm hover:shadow-md transition-all duration-200 hover:border-primary/30">
      <h3 className="text-lg font-bold text-foreground mb-2">
        {step}
      </h3>
      <p className="text-sm font-semibold text-primary mb-1">
        {highlight}
      </p>
      <p className="text-xs text-muted-foreground leading-relaxed">
        {value}
      </p>
    </div>
  )
}
