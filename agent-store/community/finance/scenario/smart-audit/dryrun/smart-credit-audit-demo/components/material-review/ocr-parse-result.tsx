'use client'

import { useState } from 'react'
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'

interface Transaction {
  date: string
  description: string
  amount: number
  balance: number
}

interface OcrParseData {
  account_number: string
  account_name: string
  bank_name: string
  transactions: Transaction[]
}

interface OcrParseResultProps {
  materialId: string
}

/**
 * Get OCR parse data from db.json
 * In production, this would fetch from API
 */
function getOcrParseData(materialId: string): OcrParseData | null {
  // For demo: only return data for bank statement material
  if (materialId === 'CR0000000002-bank_statement' || materialId === 'c0000002-0000-0000-0000-000000000002') {
    // Combine all transactions from 3 pages
    return {
      account_number: '00000000****0000000',
      account_name: '客户甲',
      bank_name: '示例银行A',
      transactions: [
        // Page 1
        {
          date: '2025-10-15',
          description: '工资收入',
          amount: 15000.00,
          balance: 35000.00
        },
        {
          date: '2025-10-20',
          description: '消费支出',
          amount: -2500.00,
          balance: 32500.00
        },
        // Page 2
        {
          date: '2025-11-05',
          description: '工资收入',
          amount: 15000.00,
          balance: 47500.00
        },
        // Page 3
        {
          date: '2025-12-10',
          description: '工资收入',
          amount: 15000.00,
          balance: 62500.00
        },
      ]
    }
  }

  return null
}

/**
 * Get transactions by page number
 */
function getTransactionsByPage(transactions: Transaction[], page: number): Transaction[] {
  // Demo data distribution:
  // Page 1: first 2 transactions
  // Page 2: next 1 transaction
  // Page 3: last 1 transaction
  const pageMap: Record<number, number[]> = {
    1: [0, 1],
    2: [2],
    3: [3],
  }

  const indices = pageMap[page] || []
  return indices.map(i => transactions[i]).filter(Boolean)
}

export function OcrParseResult({ materialId }: OcrParseResultProps) {
  const [currentPage, setCurrentPage] = useState(1)
  const parseData = getOcrParseData(materialId)

  if (!parseData) {
    return (
      <div className="p-6">
        <div className="bg-gray-50 p-4 rounded-lg">
          <p className="text-sm text-gray-600">
            暂无解析数据
          </p>
        </div>
      </div>
    )
  }

  const currentTransactions = getTransactionsByPage(parseData.transactions, currentPage)

  return (
    <div className="p-6 space-y-6">
      {/* Account Information */}
      <div>
        <h3 className="text-lg font-medium mb-4">账户基本信息</h3>
        <div className="bg-gray-50 p-4 rounded-lg space-y-3">
          <div className="grid grid-cols-3 gap-4">
            <div>
              <span className="text-sm text-gray-500">账户名称</span>
              <p className="font-medium">{parseData.account_name}</p>
            </div>
            <div>
              <span className="text-sm text-gray-500">账号</span>
              <p className="font-medium">{parseData.account_number}</p>
            </div>
            <div>
              <span className="text-sm text-gray-500">银行名称</span>
              <p className="font-medium">{parseData.bank_name}</p>
            </div>
          </div>
        </div>
      </div>

      {/* Page Selector */}
      <div className="flex items-center justify-between">
        <h3 className="text-lg font-medium">交易流水明细</h3>
        <div className="flex gap-2">
          <Button
            variant={currentPage === 1 ? 'default' : 'outline'}
            size="sm"
            onClick={() => setCurrentPage(1)}
          >
            第1页
          </Button>
          <Button
            variant={currentPage === 2 ? 'default' : 'outline'}
            size="sm"
            onClick={() => setCurrentPage(2)}
          >
            第2页
          </Button>
          <Button
            variant={currentPage === 3 ? 'default' : 'outline'}
            size="sm"
            onClick={() => setCurrentPage(3)}
          >
            第3页
          </Button>
        </div>
      </div>

      {/* Transactions Table */}
      <div className="border rounded-lg">
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>交易日期</TableHead>
              <TableHead>交易摘要</TableHead>
              <TableHead className="text-right">收入金额（元）</TableHead>
              <TableHead className="text-right">支出金额（元）</TableHead>
              <TableHead className="text-right">账户余额（元）</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {currentTransactions.length > 0 ? (
              currentTransactions.map((transaction, index) => (
                <TableRow key={index}>
                  <TableCell>{transaction.date}</TableCell>
                  <TableCell>{transaction.description}</TableCell>
                  <TableCell className="text-right">
                    {transaction.amount > 0 ? (
                      <span className="text-green-600 font-medium">
                        {transaction.amount.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}
                      </span>
                    ) : (
                      <span className="text-gray-400">-</span>
                    )}
                  </TableCell>
                  <TableCell className="text-right">
                    {transaction.amount < 0 ? (
                      <span className="text-red-600 font-medium">
                        {Math.abs(transaction.amount).toLocaleString('zh-CN', { minimumFractionDigits: 2 })}
                      </span>
                    ) : (
                      <span className="text-gray-400">-</span>
                    )}
                  </TableCell>
                  <TableCell className="text-right font-medium">
                    {transaction.balance.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}
                  </TableCell>
                </TableRow>
              ))
            ) : (
              <TableRow>
                <TableCell colSpan={5} className="text-center text-gray-500">
                  该页暂无交易记录
                </TableCell>
              </TableRow>
            )}
          </TableBody>
        </Table>
      </div>

      {/* Page Info */}
      <div className="flex items-center justify-between text-sm text-gray-500">
        <div>
          当前显示：第 {currentPage} 页
        </div>
        <div>
          共 {currentTransactions.length} 条交易记录
        </div>
      </div>
    </div>
  )
}
