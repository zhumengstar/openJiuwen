'use client'

import { Application } from '@/types/application'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Loader2 } from 'lucide-react'
import Link from 'next/link'

interface ApplicationHeaderProps {
  application: Application
  onApprove?: () => void
  isLoading?: boolean
  disabled?: boolean
}

/**
 * 面包屑导航区 + 申请信息摘要
 * 高度: 56px
 * 内容: 左侧返回按钮 + 申请信息摘要 + 右侧操作按钮
 */
export function ApplicationHeader({
  application,
  onApprove,
  isLoading = false,
  disabled = false,
}: ApplicationHeaderProps) {
  const formatAmount = (amount: number) => {
    return new Intl.NumberFormat('zh-CN', {
      style: 'currency',
      currency: 'CNY',
      minimumFractionDigits: 0,
      maximumFractionDigits: 0,
    }).format(amount)
  }

  return (
    <div
      className="h-14 flex items-center justify-between border-b border-gray-200 bg-white px-8 shrink-0"
      data-testid="breadcrumb-bar"
    >
      {/* Left: Back Button + Application Info */}
      <div className="flex items-center gap-4 text-sm" data-testid="breadcrumb">
        {/* Back Button */}
        <Link
          href="/"
          className="text-blue-500 hover:text-blue-600 hover:underline transition-colors"
          data-testid="breadcrumb-home"
        >
          ← 返回
        </Link>

        <div className="h-5 w-px bg-gray-300" />

        {/* Application Info Summary */}
        <div className="flex items-center gap-3">
          <span className="font-semibold text-gray-900">
            {application.applicationNumber}
          </span>
          <span className="text-gray-600">{application.applicantName}</span>
          <Badge variant="secondary" className="bg-blue-100 text-blue-700">
            {application.loanType}
          </Badge>
          <span className="text-gray-600">
            申请金额{' '}
            <span className="font-semibold text-gray-900">
              {formatAmount(application.applicationAmount)}
            </span>
          </span>
          <span className="text-gray-600">
            贷款用途：
            <span className="text-gray-900">
              {application.loanPurpose || '消费'}
            </span>
          </span>
        </div>
      </div>

      {/* Right: Action Button */}
      <div className="flex items-center">
        <Button
          size="sm"
          onClick={onApprove}
          disabled={disabled || isLoading}
          className="h-8 px-4 text-sm font-medium text-white bg-blue-500 hover:bg-blue-600 rounded-md disabled:opacity-50 disabled:cursor-not-allowed transition-all"
        >
          {isLoading && <Loader2 className="mr-1 h-3 w-3 animate-spin" />}
          确认提交
        </Button>
      </div>
    </div>
  )
}
