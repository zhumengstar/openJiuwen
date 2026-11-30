'use client'

import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import { OcrResultsPanel } from './ocr-results-panel-new'
import { ValidationPanel } from './validation-panel'

interface MaterialTabsProps {
  materialId?: string
  materialName?: string
  activeTab?: string
  onTabChange?: (tab: string) => void
  onConfirmParsing?: () => void
  onUpdateMaterial?: () => void
}

export function MaterialTabs({
  materialId,
  materialName = '银行流水',
  activeTab = 'validation-result', // Default to validation tab (校验结论优先)
  onTabChange,
  onConfirmParsing,
  onUpdateMaterial
}: MaterialTabsProps) {
  if (!materialId) {
    return (
      <div className="flex-1 flex items-center justify-center bg-gray-50">
        <p className="text-gray-500">请从左侧选择要审核的材料</p>
      </div>
    )
  }

  return (
    <div className="flex-1 flex flex-col bg-white overflow-hidden" data-testid="tab-content-area">
      <Tabs value={activeTab} defaultValue="validation-result" onValueChange={onTabChange} className="flex flex-col flex-1 overflow-hidden">
        <div className="border-b border-gray-200 px-6 pt-4 pb-3">
          <TabsList>
            {/* Tab Order: 校验结论 FIRST, 解析结果 SECOND */}
            <TabsTrigger value="validation-result">完整性校验结论</TabsTrigger>
            <TabsTrigger value="parse-result">录入解析结果</TabsTrigger>
          </TabsList>
        </div>

        {/* Tab Contents in same order */}
        <TabsContent value="validation-result" className="flex-1 overflow-auto m-0 p-6">
          <ValidationPanel
            materialId={materialId}
            materialName={materialName}
            onUpdateMaterial={onUpdateMaterial}
          />
        </TabsContent>

        <TabsContent value="parse-result" className="flex-1 overflow-auto m-0 p-6">
          <OcrResultsPanel onConfirm={onConfirmParsing} />
        </TabsContent>
      </Tabs>
    </div>
  )
}
