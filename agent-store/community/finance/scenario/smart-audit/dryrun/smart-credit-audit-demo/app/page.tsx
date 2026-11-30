import { HomepageClient } from './homepage-client'
import { User } from 'lucide-react'

export default function Home() {
  return (
    <div className="min-h-screen bg-background">
      {/* Top Right Admin Icon */}
      <div className="absolute top-6 right-6 z-10">
        <div className="flex items-center gap-2 px-4 py-2 bg-card border border-border/50 rounded-lg shadow-sm">
          <User className="h-5 w-5 text-muted-foreground" />
          <span className="text-sm font-medium text-foreground">系统管理员</span>
        </div>
      </div>

      <HomepageClient />
    </div>
  )
}
