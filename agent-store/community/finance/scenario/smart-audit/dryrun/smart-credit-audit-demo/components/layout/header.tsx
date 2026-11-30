'use client'

import { RoleSwitcher } from './role-switcher'
import { NotificationList } from '@/components/notification/notification-list'

interface HeaderProps {
  title?: string
}

export function Header({ title }: HeaderProps) {
  return (
    <header className="sticky top-0 z-50 w-full border-b border-border bg-white">
      <div className="flex h-14 items-center px-6">
        {/* 左侧：系统标识 */}
        <div className="flex items-center gap-2 min-w-[200px]">
          <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-gradient-to-br from-primary to-primary/80 text-primary-foreground shadow-sm">
            <span className="font-bold text-sm">智审</span>
          </div>
          <span className="text-base font-semibold text-foreground">智能信贷审核系统</span>
        </div>

        {/* 中间：页面标题 */}
        <div className="flex-1 flex justify-center">
          {title && (
            <span className="text-base font-semibold bg-gradient-to-r from-blue-700 to-blue-400 bg-clip-text text-transparent">
              {title}
            </span>
          )}
        </div>

        {/* 右侧：通知 + 用户 */}
        <div className="flex items-center gap-3 min-w-[200px] justify-end">
          <NotificationList />
          <RoleSwitcher />
        </div>
      </div>
    </header>
  )
}
