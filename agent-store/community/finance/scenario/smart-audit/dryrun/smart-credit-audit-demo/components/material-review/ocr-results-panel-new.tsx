'use client'

/**
 * OcrResultsPanel Component (完整数据展示 + 坐标联动修复)
 *
 * 从提取的JSON数据加载完整的表格内容
 * 使用bankFlowData来处理坐标联动
 * 点击字段触发左侧源文档红框高亮
 */

import { useState, useEffect, useRef, useMemo } from 'react'
import { useHighlightStore } from '@/stores/use-highlight-store'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'
import badCaseTableData from '@/data/ocr-table-data.json'
import goodCaseTableData from '@/data/ocr-table-data-good-case.json'
import { useBankFlowData } from '@/hooks/use-bank-flow-data'
import { Pencil, Check, X } from 'lucide-react'

interface OcrResultsPanelProps {
  onConfirm?: () => void
}

interface Cell {
  id: string
  content: string
  html: string
}

interface EditableCellData {
  pageIndex: number
  rowIndex: number
  cellIndex: number
  value: string
}

interface PageData {
  page: number
  headers: Cell[]
  rows: Cell[][]
}

export function OcrResultsPanel({ onConfirm }: OcrResultsPanelProps = {}) {
  const { setActiveField } = useHighlightStore()
  const caseType = useMaterialCaseStore((state) => state.caseType)
  const bankFlowData = useBankFlowData()
  const [hasScrolledToBottom, setHasScrolledToBottom] = useState(false)
  const panelRef = useRef<HTMLDivElement>(null)

  // 编辑状态
  const [isEditMode, setIsEditMode] = useState(false)
  const [editableData, setEditableData] = useState<PageData[]>([])
  const [editingCell, setEditingCell] = useState<EditableCellData | null>(null)
  const [tempCellValue, setTempCellValue] = useState('')

  // localStorage key for storing edited data
  const STORAGE_KEY = `ocr-edited-data-${caseType}`

  // 根据caseType动态选择表格数据
  const tableData = useMemo(() => {
    return caseType === 'good' ? goodCaseTableData : badCaseTableData
  }, [caseType])

  // 从 localStorage 加载已编辑的数据，如果没有则使用原始数据
  useEffect(() => {
    const savedData = localStorage.getItem(STORAGE_KEY)
    if (savedData) {
      try {
        setEditableData(JSON.parse(savedData))
      } catch (e) {
        console.error('Failed to parse saved data:', e)
        setEditableData(JSON.parse(JSON.stringify(tableData)))
      }
    } else {
      setEditableData(JSON.parse(JSON.stringify(tableData)))
    }
  }, [tableData, STORAGE_KEY])

  // Scroll detection logic
  useEffect(() => {
    const panel = panelRef.current
    if (!panel) return

    const handleScroll = () => {
      const { scrollTop, scrollHeight, clientHeight } = panel
      const isAtBottom = scrollTop + clientHeight >= scrollHeight - 50

      if (isAtBottom && !hasScrolledToBottom) {
        setHasScrolledToBottom(true)
      }
    }

    const checkIfScrollable = () => {
      const { scrollHeight, clientHeight } = panel
      if (scrollHeight <= clientHeight) {
        setHasScrolledToBottom(true)
      }
    }

    checkIfScrollable()
    panel.addEventListener('scroll', handleScroll)
    return () => panel.removeEventListener('scroll', handleScroll)
  }, [hasScrolledToBottom])

  // 处理字段点击 - 从bankFlowData获取坐标信息
  const handleFieldClick = (fieldId: string, currentPage: number) => {
    if (!bankFlowData.fieldsById) return

    const fieldData = bankFlowData.fieldsById[fieldId as keyof typeof bankFlowData.fieldsById]
    if (!fieldData) {
      console.log('Field not found:', fieldId)
      return
    }

    // 如果是数组，查找对应页面的数据
    if (Array.isArray(fieldData)) {
      const pageData = fieldData.find((item: any) => item.page === currentPage)
      if (pageData) {
        setActiveField(fieldId, pageData.page)
      }
    } else {
      // 单页数据
      if ((fieldData as any).page === currentPage) {
        setActiveField(fieldId, (fieldData as any).page)
      }
    }
  }

  // 尝试使用任何可用的ID来触发高亮
  const tryHighlightWithAnyId = (ids: string[], currentPage: number) => {
    for (const id of ids) {
      if (!bankFlowData.fieldsById) continue
      const fieldData = bankFlowData.fieldsById[id as keyof typeof bankFlowData.fieldsById]
      if (fieldData) {
        handleFieldClick(id, currentPage)
        return true
      }
    }
    console.log('None of the IDs found in fieldsById:', ids)
    return false
  }

  // 渲染可点击的单元格
  const renderClickableCell = (
    cell: Cell,
    currentPage: number,
    pageIndex: number,
    rowIndex: number,
    cellIndex: number,
    isHeader = false
  ) => {
    const isEditing = editingCell?.pageIndex === pageIndex &&
                      editingCell?.rowIndex === rowIndex &&
                      editingCell?.cellIndex === cellIndex

    if (isEditMode && isEditing) {
      return (
        <input
          type="text"
          value={tempCellValue}
          onChange={(e) => setTempCellValue(e.target.value)}
          autoFocus
          onBlur={() => handleCellSave(pageIndex, rowIndex, cellIndex, tempCellValue)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              handleCellSave(pageIndex, rowIndex, cellIndex, tempCellValue)
            } else if (e.key === 'Escape') {
              setEditingCell(null)
            }
          }}
          className="w-full px-1 py-0.5 text-xs border border-blue-500 rounded outline-none"
          style={{ minWidth: '60px' }}
        />
      )
    }

    return (
      <span
        dangerouslySetInnerHTML={{ __html: cell.html }}
        onClick={() => {
          if (isEditMode && !isHeader) {
            // 进入编辑模式
            setEditingCell({ pageIndex, rowIndex, cellIndex, value: cell.content })
            setTempCellValue(cell.content)
          } else {
            // 坐标联动
            const ids = cell.id.match(/\d+/g) // 提取所有数字ID
            if (ids && ids.length > 0) {
              // 尝试所有ID，直到找到一个有效的
              tryHighlightWithAnyId(ids, currentPage)
            }
          }
        }}
        style={{
          cursor: isEditMode && !isHeader ? 'text' : 'pointer',
          display: 'inline-block',
          padding: '2px 4px',
          borderRadius: '4px',
          transition: 'background-color 0.15s'
        }}
        className={isEditMode && !isHeader ? 'hover:bg-yellow-50 hover:ring-1 hover:ring-yellow-300' : 'hover:bg-blue-50'}
      />
    )
  }

  // 保存单元格修改
  const handleCellSave = (pageIndex: number, rowIndex: number, cellIndex: number, newValue: string) => {
    setEditableData(prev => {
      const newData = [...prev]
      const cell = newData[pageIndex].rows[rowIndex][cellIndex]
      cell.content = newValue
      cell.html = newValue
      // 保存到 localStorage
      localStorage.setItem(STORAGE_KEY, JSON.stringify(newData))
      return newData
    })
    setEditingCell(null)
  }

  // 取消编辑 - 保留已保存的修改
  const handleCancelEdit = () => {
    setIsEditMode(false)
    setEditingCell(null)
    // 不重置数据，保留之前的编辑
  }

  // 重置为原始数据
  const handleResetData = () => {
    setEditableData(JSON.parse(JSON.stringify(tableData)))
    localStorage.removeItem(STORAGE_KEY)
    setIsEditMode(false)
    setEditingCell(null)
  }

  // 保存所有编辑
  const handleSaveEdit = () => {
    setIsEditMode(false)
    setEditingCell(null)
    // 数据已在 handleCellSave 中保存到 localStorage
    console.log('保存编辑后的数据:', editableData)
  }

  // 确认解析结果时也保存数据
  const handleConfirmWithSave = () => {
    // 保存当前编辑状态到 localStorage
    localStorage.setItem(STORAGE_KEY, JSON.stringify(editableData))
    if (onConfirm) {
      onConfirm()
    }
  }

  // 渲染表格
  const renderTable = (pageData: PageData, pageIndex: number) => {
    const { page, headers, rows } = pageData

    return (
      <div className="overflow-x-auto">
        <table className="w-full text-xs border-collapse border" style={{ minWidth: '900px' }}>
          {/* 表头 */}
          <thead>
            <tr className="bg-gray-100">
              {headers.map((cell, idx) => (
                <th key={idx} className="border px-2 py-1 text-left whitespace-nowrap">
                  {renderClickableCell(cell, page, pageIndex, -1, idx, true)}
                </th>
              ))}
            </tr>
          </thead>

          {/* 表体 */}
          <tbody>
            {rows.map((row, rowIdx) => (
              <tr key={rowIdx} className={isEditMode ? 'hover:bg-yellow-50/30' : 'hover:bg-gray-50'}>
                {row.map((cell, cellIdx) => (
                  <td key={cellIdx} className="border px-2 py-1 align-top">
                    {renderClickableCell(cell, page, pageIndex, rowIdx, cellIdx)}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    )
  }

  // 渲染文档头部
  const renderDocumentHeader = () => {
    return (
      <div className="space-y-2">
        <h3 className="text-center text-lg font-bold">
          示例银行A 交易流水证明
        </h3>
        <p className="text-sm text-center">
          兹证明: 客户甲(证件号码:000000********0000)在其示例银行A00000000****0000000中明细信息如下:
        </p>
        <p className="text-center text-sm">
          币种: 稳定币 / 单位: 元
        </p>
      </div>
    )
  }

  // 渲染交易时间段
  const renderTransactionPeriod = () => {
    return (
      <div
        onClick={() => handleFieldClick('5', 1)}
        className="text-center bg-gray-100 py-2 font-medium text-sm cursor-pointer hover:bg-blue-50"
      >
        交易时间段: 2023-09-03 00:00:00 至 2023-12-31 23:59:59
      </div>
    )
  }

  return (
    <div ref={panelRef} className="h-full overflow-y-auto" data-testid="ocr-results-panel">
      <div className="p-4 space-y-6">
        {/* 编辑按钮栏 */}
        <div className="flex justify-end gap-2 pb-2 border-b">
          {!isEditMode ? (
            <>
              <button
                onClick={() => setIsEditMode(true)}
                className="flex items-center gap-1 px-3 py-1.5 text-sm bg-gray-100 hover:bg-gray-200 rounded transition-colors"
              >
                <Pencil className="w-4 h-4" />
                编辑表格
              </button>
              <button
                onClick={handleResetData}
                className="flex items-center gap-1 px-3 py-1.5 text-sm bg-red-100 text-red-600 hover:bg-red-200 rounded transition-colors"
                title="重置为原始数据"
              >
                重置
              </button>
            </>
          ) : (
            <>
              <button
                onClick={handleCancelEdit}
                className="flex items-center gap-1 px-3 py-1.5 text-sm bg-gray-100 hover:bg-gray-200 rounded transition-colors"
              >
                <X className="w-4 h-4" />
                取消
              </button>
              <button
                onClick={handleSaveEdit}
                className="flex items-center gap-1 px-3 py-1.5 text-sm bg-blue-500 text-white hover:bg-blue-600 rounded transition-colors"
              >
                <Check className="w-4 h-4" />
                保存
              </button>
            </>
          )}
        </div>

        {/* 渲染每一页 */}
        {(editableData as PageData[]).map((pageData, pageIndex) => (
          <div key={pageData.page} className="space-y-4">
            {/* 第x页 和 编号 在同一行 */}
            <div className="flex justify-between items-center py-2">
              <div className="text-blue-600 font-bold text-sm">
                第{pageData.page}页
              </div>
              <div className="text-sm text-gray-700">
                编号: 00000000****0000000
              </div>
            </div>

            {renderDocumentHeader()}
            {renderTransactionPeriod()}
            {renderTable(pageData, pageIndex)}

            <div className="text-right text-gray-500 text-xs mt-4">
              （业务凭证专用章）
            </div>
          </div>
        ))}

        {/* 确认按钮 - 仅在 badcase 时显示 */}
        {caseType === 'bad' && (
          <div className="flex justify-center pt-4 pb-4">
            <button
              onClick={() => {
                if (hasScrolledToBottom) {
                  handleConfirmWithSave()
                }
              }}
              disabled={!hasScrolledToBottom}
              className={`px-6 py-2 rounded text-sm transition-colors ${
                hasScrolledToBottom
                  ? 'bg-blue-500 text-white hover:bg-blue-600 cursor-pointer'
                  : 'bg-gray-300 text-gray-500 cursor-not-allowed'
              }`}
              data-testid="confirm-parsing-button"
            >
              ✓ 确认解析结果
            </button>
          </div>
        )}
      </div>
    </div>
  )
}
