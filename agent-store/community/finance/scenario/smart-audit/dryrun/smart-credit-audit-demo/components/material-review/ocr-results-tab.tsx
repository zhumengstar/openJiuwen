/**
 * OCR Results Tab Component
 *
 * Displays OCR-parsed data from bank statements:
 * - Account information (bank name, account number, holder name)
 * - Transaction details table
 * - Multi-page navigation
 * - Field click highlighting support
 * - Confirm parsing results button
 */

'use client'

import React from 'react'
import { OcrResultsTabProps } from './types/ocr-results'
import { OcrFieldGroup } from './ocr-field-group'
import { OcrField } from './ocr-field'
import { TransactionTable } from './transaction-table'
import { PageSelector } from './page-selector'
import { Check } from 'lucide-react'

export function OcrResultsTab({
  ocrData,
  currentPage,
  onPageChange,
  onFieldClick,
  onConfirm,
  isLoading = false
}: OcrResultsTabProps) {
  // Loading state
  if (isLoading) {
    return (
      <div
        role="region"
        aria-label="解析结果"
        className="space-y-6"
        data-testid="loading-skeleton"
      >
        <div className="h-8 bg-gray-200 rounded animate-pulse" />
        <div className="h-40 bg-gray-200 rounded animate-pulse" />
        <div className="h-60 bg-gray-200 rounded animate-pulse" />
      </div>
    )
  }

  // Error state - no data
  if (!ocrData || !ocrData.pages || ocrData.pages.length === 0) {
    return (
      <div
        role="region"
        aria-label="解析结果"
        className="flex items-center justify-center p-12 text-gray-500"
      >
        暂无解析结果
      </div>
    )
  }

  // Get current page data
  const pageData = ocrData.pages.find((page) => page.pageNumber === currentPage)

  // Error state - invalid page
  if (!pageData) {
    return (
      <div
        role="region"
        aria-label="解析结果"
        className="flex items-center justify-center p-12 text-gray-500"
      >
        页面不存在
      </div>
    )
  }

  const { accountInfo, transactions } = pageData

  const handleFieldClick = (fieldName: string) => {
    if (!onFieldClick || !accountInfo.coordinates) return

    const coordinates = accountInfo.coordinates[fieldName as keyof typeof accountInfo.coordinates]
    if (coordinates) {
      onFieldClick({
        pageNumber: currentPage,
        coordinates
      })
    }
  }

  return (
    <div role="region" aria-label="解析结果" className="space-y-6">
      {/* Page Selector */}
      <PageSelector
        currentPage={currentPage}
        totalPages={ocrData.pages.length}
        onChange={onPageChange}
      />

      {/* Page Header */}
      <h3 className="text-lg font-semibold border-b pb-2">
        第{currentPage}页银行流水
      </h3>

      {/* Basic Info Section */}
      <OcrFieldGroup title="基本信息">
        <OcrField
          label="账号"
          value={accountInfo.accountNumber}
          onClick={() => handleFieldClick('accountNumber')}
        />
        <OcrField
          label="银行名称"
          value={accountInfo.bankName}
          onClick={() => handleFieldClick('bankName')}
        />
        <OcrField
          label="户名"
          value={accountInfo.accountHolder}
          onClick={() => handleFieldClick('accountHolder')}
        />
        <OcrField
          label="交易时间段"
          value={accountInfo.period}
          onClick={() => handleFieldClick('period')}
        />
      </OcrFieldGroup>

      {/* Transaction Table */}
      <TransactionTable
        transactions={transactions}
        onRowClick={(transaction) => {
          if (!onFieldClick || !transaction.coordinates) return
          onFieldClick({
            pageNumber: currentPage,
            coordinates: transaction.coordinates
          })
        }}
      />

      {/* Confirm Button */}
      <div className="flex justify-end pt-4 border-t">
        <button
          type="button"
          onClick={onConfirm}
          className="flex items-center gap-2 px-6 py-2 bg-blue-600 text-white rounded-md hover:bg-blue-700 transition-colors"
          aria-label="确认解析结果"
        >
          <Check className="w-4 h-4" />
          确认解析结果
        </button>
      </div>
    </div>
  )
}
