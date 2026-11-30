'use client'

import { Sheet, SheetContent, SheetHeader, SheetTitle } from '@/components/ui/sheet'
import { ScrollArea } from '@/components/ui/scroll-area'
import { OperationTimeline } from './operation-timeline'
import type { OperationLogSidebarProps } from '@/types/operation-log'
import { useOperationLogs } from '@/hooks/use-operation-logs'

export function OperationLogSidebar({
  applicationId,
  open,
  onClose,
  logs: propLogs
}: OperationLogSidebarProps) {
  // Fetch logs from API if not provided
  const { logs: fetchedLogs, isLoading } = useOperationLogs(applicationId, !propLogs)

  // Use provided logs or fetched logs
  const logs = propLogs || fetchedLogs

  return (
    <Sheet open={open} onOpenChange={onClose}>
      <SheetContent side="right" className="w-[400px] sm:w-[540px]" aria-label="操作记录">
        <SheetHeader>
          <SheetTitle className="flex items-center gap-2">
            <span>📋</span>
            <span>操作记录</span>
          </SheetTitle>
          <div className="text-sm text-zinc-600 text-left">
            <div>申请编号: {applicationId}</div>
            {logs.length > 0 && (
              <div>申请人: 客户甲</div>
            )}
          </div>
        </SheetHeader>

        <ScrollArea className="h-[calc(100vh-120px)] mt-6">
          {isLoading ? (
            <div className="flex items-center justify-center py-12 text-zinc-500">
              <p>加载中...</p>
            </div>
          ) : (
            <OperationTimeline logs={logs} />
          )}
        </ScrollArea>
      </SheetContent>
    </Sheet>
  )
}
