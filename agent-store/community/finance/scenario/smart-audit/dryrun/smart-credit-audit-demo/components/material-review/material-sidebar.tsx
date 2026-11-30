'use client'

import { Material, MaterialCategory } from '@/types/material'
import { ChevronRight, ChevronDown } from 'lucide-react'
import { useState } from 'react'

interface MaterialSidebarProps {
  materials: Material[]
  currentMaterialId?: string
  onMaterialSelect: (material: Material) => void
  progress: { completed: number; total: number }
}

export function MaterialSidebar({
  materials,
  currentMaterialId,
  onMaterialSelect,
  progress,
}: MaterialSidebarProps) {
  const [expandedCategories, setExpandedCategories] = useState<Set<MaterialCategory>>(
    new Set(['基础身份类', '还款能力类'])
  )

  const toggleCategory = (category: MaterialCategory) => {
    const newExpanded = new Set(expandedCategories)
    if (newExpanded.has(category)) {
      newExpanded.delete(category)
    } else {
      newExpanded.add(category)
    }
    setExpandedCategories(newExpanded)
  }

  // Group materials by category
  const materialsByCategory = materials.reduce((acc, material) => {
    if (!acc[material.category]) {
      acc[material.category] = []
    }
    acc[material.category].push(material)
    return acc
  }, {} as Record<MaterialCategory, Material[]>)

  const categories: MaterialCategory[] = [
    '基础身份类',
    '还款能力类',
    '信用历史类',
    '业务申请类',
  ]

  const getStatusIcon = (status: Material['status']) => {
    switch (status) {
      case 'passed':
        return <span className="text-green-600" data-testid="status-icon-check">✓</span>
      case 'pending':
        return <span className="text-gray-400" data-testid="status-icon">○</span>
      case 'warning':
        return <span className="text-orange-500" data-testid="status-icon">⚠</span>
      case 'failed':
        return <span className="text-red-600" data-testid="status-icon">✗</span>
    }
  }

  // Helper function to convert material name to testid (matches 4类11种)
  const getMaterialTestId = (materialName: string) => {
    const nameMap: Record<string, string> = {
      // 基础身份类 (3)
      '身份证': 'id-card',
      '人脸校验': 'face-verification',
      '户口本': 'household-register',
      // 还款能力类 (5)
      '银行流水': 'bank-statement',
      '收入证明': 'income-certificate',
      '个税完税证明': 'tax-certificate',
      '社保参保证明': 'social-security',
      '不动产权证书': 'property-certificate',
      // 信用历史类 (1)
      '贷款结清证明': 'loan-clearance',
      // 业务申请类 (2)
      '贷款申请表': 'loan-application',
      '授权协议': 'authorization-agreement',
    }
    return nameMap[materialName] || materialName.toLowerCase().replace(/\s+/g, '-')
  }

  return (
    <nav
      className="w-[240px] shrink-0 bg-white border-r border-gray-200 flex flex-col overflow-y-auto"
      aria-label="材料导航"
      data-testid="material-navigation"
    >
      {/* Header */}
      <div className="px-4 pt-6 pb-4">
        <h2 className="text-lg font-semibold text-gray-900 mb-4" data-testid="nav-title">材料录入审核</h2>
        <div className="border-b-2 border-gray-200 mb-4" />
        <div className="py-3">
          <div className="text-sm font-medium text-gray-500 mb-2" data-testid="progress-label">进度</div>
          <div className="w-full bg-gray-200 rounded h-2 overflow-hidden">
            <div
              className="bg-blue-500 h-2 rounded transition-all duration-300"
              style={{ width: `${(progress.completed / progress.total) * 100}%` }}
              data-testid="progress-fill"
            />
          </div>
          <div className="text-base font-semibold text-blue-600 text-center mt-2" data-testid="progress-text">
            {progress.completed}/{progress.total}
          </div>
        </div>
        <div className="border-b border-gray-200 mt-4" />
      </div>

      {/* Material List */}
      <div className="flex-1 overflow-y-auto px-4">
        {categories.map((category) => {
          const categoryMaterials = materialsByCategory[category] || []
          const isExpanded = expandedCategories.has(category)

          return (
            <div key={category} className="mb-2">
              <button
                onClick={() => toggleCategory(category)}
                className="w-full h-10 px-3 py-2 flex items-center gap-2 hover:bg-gray-50 text-sm font-semibold text-gray-700 rounded-md transition-colors"
              >
                <span className="text-gray-500 text-xs w-3 transition-transform duration-200" style={{ transform: isExpanded ? 'rotate(0deg)' : 'rotate(-90deg)' }}>
                  ▼
                </span>
                <span>{category}</span>
              </button>

              {isExpanded && (
                <div>
                  {categoryMaterials.map((material) => {
                    const isActive = material.id === currentMaterialId
                    return (
                      <button
                        key={material.id}
                        onClick={() => onMaterialSelect(material)}
                        className={`
                          w-full h-11 pl-8 pr-3 py-2 flex items-center gap-2.5 text-sm font-medium rounded-md my-0.5 transition-all duration-200
                          ${isActive
                            ? 'bg-blue-50 text-blue-800 font-semibold border-2 border-blue-500 border-l-4'
                            : material.status === 'passed'
                              ? 'text-gray-500 hover:bg-gray-50'
                              : 'text-gray-700 hover:bg-gray-50'
                          }
                        `}
                        data-testid={`material-item-${getMaterialTestId(material.materialName)}`}
                      >
                        {getStatusIcon(material.status)}
                        <span>{material.materialName}</span>
                      </button>
                    )
                  })}
                </div>
              )}
            </div>
          )
        })}
      </div>
    </nav>
  )
}
