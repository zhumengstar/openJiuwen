'use client'

import { useRouter } from 'next/navigation'
import { cn } from '@/lib/utils'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/badge'
import {
  UserPlus, ClipboardCheck, Settings, Bot, Wrench
} from 'lucide-react'
import { useAuthStore, demoUsers } from '@/lib/stores/auth-store'

const iconMap = {
  UserPlus, ClipboardCheck, Settings, Bot, Wrench
}

export interface SystemCardProps {
  id: string
  title: string
  systemType: string
  systemTypeId: string
  icon: keyof typeof iconMap
  iconBg: string
  badgeColor: string
  description: string
  route?: string | null
  externalUrl?: string
  roleSwitch?: string | null
  disabled?: boolean
}

export function SystemCard({
  id,
  title,
  systemType,
  icon,
  iconBg,
  badgeColor,
  description,
  route,
  externalUrl,
  roleSwitch,
  disabled = false,
}: SystemCardProps) {
  const router = useRouter()
  const { setCurrentUser } = useAuthStore()
  const IconComponent = iconMap[icon]

  const handleClick = () => {
    if (disabled) return

    // 根据用户名查找用户并切换
    if (roleSwitch) {
      const user = demoUsers.find(u => u.name === roleSwitch)
      if (user) {
        setCurrentUser(user)
      }
    }

    if (externalUrl) {
      window.open(externalUrl, '_blank', 'noopener,noreferrer')
    } else if (route) {
      router.push(route)
    }
  }

  return (
    <article
      aria-labelledby={`card-title-${id}`}
      className={cn(
        "bg-card rounded-xl p-4 border border-border/50",
        "flex flex-col h-full",
        "transition-all duration-200",
        !disabled && "hover:shadow-lg hover:border-primary/40 hover:-translate-y-0.5 cursor-pointer",
        "shadow-sm"
      )}
      onClick={handleClick}
    >
      <div className="flex flex-col items-center text-center mb-4">
        <div className={cn(
          "h-12 w-12 rounded-lg flex items-center justify-center mb-3",
          "shadow-sm",
          iconBg
        )}>
          <IconComponent className="h-6 w-6 text-white" />
        </div>

        <h3
          id={`card-title-${id}`}
          className="text-base font-bold text-foreground mb-1.5"
        >
          {title}
        </h3>

        <Badge className={cn("text-xs", badgeColor)} variant="outline">
          {systemType}
        </Badge>
      </div>

      <p className="text-xs text-muted-foreground leading-relaxed flex-1 mb-4 text-center">
        {description}
      </p>

      <Button
        size="sm"
        className={cn(
          "w-full",
          disabled
            ? "bg-muted text-muted-foreground cursor-not-allowed"
            : "bg-gradient-to-r from-blue-700 to-blue-400 hover:from-blue-800 hover:to-blue-500 text-white shadow-sm"
        )}
        disabled={disabled}
        aria-disabled={disabled}
      >
        {disabled ? "待开放" : "进入系统"}
      </Button>
    </article>
  )
}
