'use client'

import { Badge } from '@/components/ui/badge'

export function NavigationHeader() {
  return (
    <div className="fixed top-4 right-4 z-50">
      <Badge variant="outline" className="bg-background">
        👤 系统管理员
      </Badge>
    </div>
  )
}
