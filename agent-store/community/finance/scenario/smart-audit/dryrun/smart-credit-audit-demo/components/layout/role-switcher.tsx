'use client'

import { Check, ChevronDown } from 'lucide-react'
import { Avatar, AvatarFallback, AvatarImage } from '@/components/ui/avatar'
import { Badge } from '@/components/ui/badge'
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu'
import { useAuthStore, demoUsers, User } from '@/lib/stores/auth-store'

const roleColors: Record<string, string> = {
  account_manager: 'bg-blue-100 text-blue-800 border-blue-300',
  reviewer: 'bg-green-100 text-green-800 border-green-300',
  approver: 'bg-purple-100 text-purple-800 border-purple-300',
  rule_manager: 'bg-orange-100 text-orange-800 border-orange-300',
}

export function RoleSwitcher() {
  const { currentUser, setCurrentUser } = useAuthStore()

  const handleRoleSwitch = (user: User) => {
    setCurrentUser(user)
  }

  if (!currentUser) {
    return null
  }

  return (
    <DropdownMenu>
      <DropdownMenuTrigger className="flex items-center gap-2 px-3 py-2 rounded-lg hover:bg-accent/50 transition-colors focus:outline-none focus:ring-2 focus:ring-ring">
        {/* Avatar - 40x40px, 符合V3规范 */}
        <Avatar className="h-10 w-10 ring-2 ring-border ring-offset-2 ring-offset-background">
          <AvatarImage src={currentUser.avatar} alt={currentUser.name} />
          <AvatarFallback className="text-sm font-medium">
            {currentUser.name.slice(0, 2)}
          </AvatarFallback>
        </Avatar>

        {/* User Info - 角色名称显示 */}
        <div className="flex flex-col items-start text-sm">
          <span className="font-semibold text-foreground">{currentUser.roleLabel}</span>
          <span className="text-xs text-muted-foreground">{currentUser.name}</span>
        </div>

        {/* Chevron - 下拉指示器 */}
        <ChevronDown className="h-4 w-4 text-muted-foreground ml-1" />
      </DropdownMenuTrigger>

      <DropdownMenuContent align="end" className="w-72">
        <DropdownMenuLabel className="text-sm font-semibold">
          切换角色
        </DropdownMenuLabel>
        <DropdownMenuSeparator />

        {/* 角色列表 - V3规范：显示所有4个角色 */}
        {demoUsers.map((user) => (
          <DropdownMenuItem
            key={user.id}
            onClick={() => handleRoleSwitch(user)}
            className="flex items-center gap-3 cursor-pointer py-2.5"
          >
            <Avatar className="h-9 w-9">
              <AvatarImage src={user.avatar} alt={user.name} />
              <AvatarFallback className="text-xs font-medium">
                {user.name.slice(0, 2)}
              </AvatarFallback>
            </Avatar>

            <div className="flex flex-col flex-1">
              <div className="flex items-center gap-2">
                <span className="font-medium text-sm text-foreground">
                  {user.roleLabel}
                </span>
                {/* 当前角色标记 */}
                {currentUser.id === user.id && (
                  <Badge
                    variant="outline"
                    className="text-xs h-5 px-1.5 border-primary/50 text-primary"
                  >
                    当前
                  </Badge>
                )}
              </div>
              <span className="text-xs text-muted-foreground">{user.name}</span>
            </div>

            {/* 选中标记 - ✓图标 */}
            {currentUser.id === user.id && (
              <Check className="h-4 w-4 text-primary flex-shrink-0" />
            )}
          </DropdownMenuItem>
        ))}

        <DropdownMenuSeparator />
        <DropdownMenuItem className="text-sm text-destructive focus:text-destructive cursor-pointer">
          退出登录
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  )
}
