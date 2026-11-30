'use client'

import { useState } from 'react'
import { useRouter } from 'next/navigation'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { ApplicantInfoCard } from '@/components/new-application/applicant-info-card'
import { MaterialGrid } from '@/components/new-application/material-grid'

/**
 * 新建贷款申请页
 */

// 演示数据
const DEMO_APPLICANT = {
  applicantName: '客户甲',
  idNumber: '000000********0000',
  phone: '138****0000',
  loanType: '个人信用贷',
  amount: 600000,
  term: 36,
  monthlyIncome: 50000,
  purpose: '消费',
  employer: '示例科技有限公司',
}

export default function NewApplicationPage() {
  const router = useRouter()
  const [isSubmitting, setIsSubmitting] = useState(false)

  const handleSubmit = async () => {
    setIsSubmitting(true)
    await new Promise(resolve => setTimeout(resolve, 500))
    router.push('/material-review/CR0000000002')
  }

  const handleCancel = () => {
    router.push('/')
  }

  return (
    <div className="h-[calc(100vh-56px)] bg-background flex flex-col">
      {/* 主要内容 */}
      <main className="flex-1 overflow-auto py-4">
        <div className="max-w-4xl mx-auto px-6 space-y-4">
          {/* 申请人信息卡片 */}
          <Card>
            <CardHeader className="py-3 px-4">
              <CardTitle className="text-base">申请人信息</CardTitle>
            </CardHeader>
            <CardContent className="px-4 pb-4 pt-0">
              <ApplicantInfoCard applicant={DEMO_APPLICANT} />
            </CardContent>
          </Card>

          {/* 申请材料确认卡片 */}
          <Card>
            <CardHeader className="py-3 px-4">
              <CardTitle className="text-base">申请材料确认</CardTitle>
            </CardHeader>
            <CardContent className="px-4 pb-4 pt-0">
              <MaterialGrid />
            </CardContent>
          </Card>
        </div>
      </main>

      {/* 底部操作按钮 */}
      <footer className="border-t border-border/50 bg-background py-3">
        <div className="max-w-4xl mx-auto px-6 flex justify-end gap-3">
          <Button variant="outline" onClick={handleCancel} disabled={isSubmitting}>
            取消
          </Button>
          <Button onClick={handleSubmit} disabled={isSubmitting}>
            {isSubmitting ? '提交中...' : '提交申请'}
          </Button>
        </div>
      </footer>
    </div>
  )
}
