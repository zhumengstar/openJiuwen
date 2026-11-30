'use client'

import Link from 'next/link'
import { usePathname } from 'next/navigation'
import {
  Home,
  Upload,
  FileCheck,
  CheckCircle,
  Settings,
  Users,
} from 'lucide-react'
import { cn } from '@/lib/utils'

const menuItems = [
  {
    title: '首页',
    href: '/',
    icon: Home,
  },
  {
    title: '材料上传',
    href: '/upload',
    icon: Upload,
  },
  {
    title: '材料审核',
    href: '/review',
    icon: FileCheck,
  },
  {
    title: '信贷审批',
    href: '/approval',
    icon: CheckCircle,
  },
  {
    title: '规则配置',
    href: '/rules',
    icon: Settings,
  },
  {
    title: '用户管理',
    href: '/users',
    icon: Users,
  },
]

export function Sidebar() {
  const pathname = usePathname()

  return (
    <aside className="fixed left-0 top-16 z-40 h-[calc(100vh-4rem)] w-64 border-r bg-background">
      <nav className="flex flex-col gap-1 p-4">
        {menuItems.map((item) => {
          const Icon = item.icon
          const isActive = pathname === item.href

          return (
            <Link
              key={item.href}
              href={item.href}
              className={cn(
                'flex items-center gap-3 rounded-lg px-3 py-2 text-sm font-medium transition-colors',
                isActive
                  ? 'bg-primary text-primary-foreground'
                  : 'text-muted-foreground hover:bg-accent hover:text-accent-foreground'
              )}
            >
              <Icon className="h-5 w-5" />
              <span>{item.title}</span>
            </Link>
          )
        })}
      </nav>
    </aside>
  )
}
