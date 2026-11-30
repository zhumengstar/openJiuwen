'use client';

import { ChevronUp, ChevronDown } from 'lucide-react';
import { useState } from 'react';
import { Button } from '@/components/ui/button';
import { cn } from '@/lib/utils';

export interface RejectionReasonData {
  id: string;
  reason_category: string;
  reason_text: string;
  created_by: string;
  created_at: string;
  creator_name?: string;
  creator_role?: string;
}

interface RejectionReasonsProps {
  reasons: RejectionReasonData[];
  className?: string;
}

export function RejectionReasons({ reasons, className }: RejectionReasonsProps) {
  const [isCollapsed, setIsCollapsed] = useState(false);

  if (reasons.length === 0) {
    return null;
  }

  const latestReason = reasons[0]; // 最新的打回原因

  return (
    <div
      className={cn('border border-orange-200 rounded-lg bg-orange-50', className)}
      role="region"
      aria-label="补件原因"
    >
      {/* 标题栏 */}
      <div className="flex items-center justify-between p-4 border-b border-orange-200">
        <div className="flex items-center gap-2">
          <span className="text-orange-600">⚠️</span>
          <h3 className="text-lg font-semibold text-gray-900">补件原因</h3>
        </div>
        <Button
          variant="ghost"
          size="sm"
          onClick={() => setIsCollapsed(!isCollapsed)}
          className="text-gray-600 hover:text-gray-900"
        >
          {isCollapsed ? (
            <>
              <ChevronDown className="w-4 h-4 mr-1" />
              展开
            </>
          ) : (
            <>
              <ChevronUp className="w-4 h-4 mr-1" />
              收起
            </>
          )}
        </Button>
      </div>

      {/* 内容区域 */}
      {!isCollapsed && (
        <div className="p-4">
          {/* 提交人和时间 */}
          <div className="flex items-center gap-4 text-sm text-gray-600 mb-4">
            <div>
              <span className="font-medium">提交人: </span>
              <span>
                {latestReason.creator_role || '录审专员'} - {latestReason.creator_name || 'RFV'}
              </span>
            </div>
            <div>
              <span className="font-medium">提交时间: </span>
              <span>
                {new Date(latestReason.created_at).toLocaleString('zh-CN', {
                  year: 'numeric',
                  month: '2-digit',
                  day: '2-digit',
                  hour: '2-digit',
                  minute: '2-digit',
                  second: '2-digit',
                })}
              </span>
            </div>
          </div>

          {/* 打回原因内容 */}
          <div className="bg-white rounded-lg p-4 border border-orange-100">
            <div className="prose prose-sm max-w-none">
              <div className="whitespace-pre-wrap text-gray-700">
                {latestReason.reason_text}
              </div>
            </div>
          </div>

          {/* 如果有多个原因，显示历史记录 */}
          {reasons.length > 1 && (
            <details className="mt-4">
              <summary className="text-sm text-gray-600 cursor-pointer hover:text-gray-900">
                查看历史打回记录 ({reasons.length - 1} 条)
              </summary>
              <div className="mt-3 space-y-2">
                {reasons.slice(1).map((reason) => (
                  <div
                    key={reason.id}
                    className="text-sm p-3 bg-gray-50 rounded border border-gray-200"
                  >
                    <div className="text-gray-600 mb-1">
                      {new Date(reason.created_at).toLocaleString('zh-CN')} -{' '}
                      {reason.creator_name}
                    </div>
                    <div className="text-gray-700">{reason.reason_text}</div>
                  </div>
                ))}
              </div>
            </details>
          )}
        </div>
      )}
    </div>
  );
}
