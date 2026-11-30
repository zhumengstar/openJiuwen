/**
 * Transaction Table Component
 *
 * Displays bank transaction data in a table format
 * Supports row click for coordinate highlighting
 */

'use client'

import React from 'react'
import type { OcrTransaction } from './types/ocr-results'

interface TransactionTableProps {
  transactions: OcrTransaction[]
  onRowClick?: (transaction: OcrTransaction) => void
}

export function TransactionTable({ transactions, onRowClick }: TransactionTableProps) {
  return (
    <div className="space-y-3">
      <h4 className="text-sm font-medium text-gray-700">交易明细</h4>
      <div className="overflow-x-auto">
        <table
          className="min-w-full divide-y divide-gray-200 border"
          aria-label="交易明细表"
        >
          <thead className="bg-gray-50">
            <tr>
              <th
                scope="col"
                className="px-4 py-2 text-left text-xs font-medium text-gray-500 uppercase"
              >
                交易日期
              </th>
              <th
                scope="col"
                className="px-4 py-2 text-left text-xs font-medium text-gray-500 uppercase"
              >
                交易说明
              </th>
              <th
                scope="col"
                className="px-4 py-2 text-right text-xs font-medium text-gray-500 uppercase"
              >
                交易金额
              </th>
              <th
                scope="col"
                className="px-4 py-2 text-right text-xs font-medium text-gray-500 uppercase"
              >
                余额
              </th>
            </tr>
          </thead>
          <tbody className="bg-white divide-y divide-gray-200">
            {transactions.map((transaction, index) => (
              <tr
                key={index}
                className={`hover:bg-gray-50 ${
                  onRowClick && transaction.coordinates ? 'cursor-pointer' : ''
                }`}
                onClick={() => {
                  if (onRowClick && transaction.coordinates) {
                    onRowClick(transaction)
                  }
                }}
              >
                <td className="px-4 py-2 text-sm text-gray-900">
                  {transaction.date}
                </td>
                <td className="px-4 py-2 text-sm text-gray-900">
                  {transaction.description}
                </td>
                <td
                  className={`px-4 py-2 text-sm text-right ${
                    transaction.type === 'credit' ? 'text-green-600' : 'text-red-600'
                  }`}
                >
                  {transaction.amount.toFixed(2)}
                </td>
                <td className="px-4 py-2 text-sm text-right text-gray-900">
                  {transaction.balance.toFixed(2)}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  )
}
