'use client'

import { format, formatDistanceToNow } from 'date-fns'
import { zhCN } from 'date-fns/locale'
import { Clock } from 'lucide-react'
import type { OperationLog } from '@/types/operation-log'

interface OperationTimelineProps {
  logs: OperationLog[]
}

export function OperationTimeline({ logs }: OperationTimelineProps) {
  if (logs.length === 0) {
    return (
      <div className="flex flex-col items-center justify-center py-12 text-zinc-500">
        <Clock className="h-12 w-12 mb-4 opacity-50" />
        <p>暂无操作记录</p>
      </div>
    )
  }

  // Sort logs by time (newest first)
  const sortedLogs = [...logs].sort((a, b) =>
    new Date(b.createdAt).getTime() - new Date(a.createdAt).getTime()
  )

  return (
    <div className="space-y-4 py-4">
      {sortedLogs.map((log, index) => (
        <TimelineItem key={log.id} log={log} isLast={index === sortedLogs.length - 1} />
      ))}
    </div>
  )
}

interface TimelineItemProps {
  log: OperationLog
  isLast: boolean
}

function TimelineItem({ log, isLast }: TimelineItemProps) {
  const logDate = new Date(log.createdAt)
  const timeAgo = formatDistanceToNow(logDate, { addSuffix: true, locale: zhCN })
  const timeFormatted = format(logDate, 'MM-dd HH:mm')

  // Determine color based on operation type
  const getOperationColor = (type: string) => {
    if (type.includes('通过') || type.includes('完成')) return 'bg-green-500'
    if (type.includes('打回') || type.includes('拒绝')) return 'bg-red-500'
    if (type.includes('审核') || type.includes('审批')) return 'bg-blue-500'
    return 'bg-zinc-400'
  }

  return (
    <div
      className="relative pl-8 pb-4"
      data-testid="operation-log-item"
    >
      {/* Timeline dot */}
      <div
        className={`absolute left-0 top-1 w-4 h-4 rounded-full border-2 border-white ${getOperationColor(log.operationType)}`}
      />

      {/* Timeline line */}
      {!isLast && (
        <div className="absolute left-[7px] top-5 bottom-0 w-0.5 bg-zinc-200" />
      )}

      {/* Content */}
      <div className="space-y-1">
        {/* Time */}
        <div className="flex items-center gap-2 text-xs text-zinc-500">
          <span>{timeFormatted}</span>
          <span className="text-zinc-400">·</span>
          <span>{timeAgo}</span>
        </div>

        {/* Operator */}
        <div className="flex items-center gap-2">
          <span className="font-medium text-sm text-zinc-900">{log.operatorName}</span>
          <span className="text-xs px-2 py-0.5 rounded-full bg-zinc-100 text-zinc-600">
            {log.operatorRole}
          </span>
        </div>

        {/* Operation type and content */}
        <div className="text-sm text-zinc-700">
          <span className="font-medium">{log.operationType}</span>
        </div>

        {/* Operation details */}
        <div className="text-sm text-zinc-600">
          {log.operationContent}
        </div>

        {/* Metadata (optional) */}
        {log.metadata && Object.keys(log.metadata).length > 0 && (
          <div className="text-xs text-zinc-500 mt-1">
            {typeof log.metadata.materialType === 'string' ? (
              <span>材料类型: {log.metadata.materialType}</span>
            ) : null}
          </div>
        )}
      </div>
    </div>
  )
}
