'use client'

import { useState } from 'react'
import { useRouter } from 'next/navigation'
import { Application } from '@/types/application'
import { Material } from '@/types/material'
import { MaterialSidebar } from '@/components/material-review/material-sidebar'
import { ApplicationHeader } from '@/components/material-review/application-header'
import { MaterialTabs } from '@/components/material-review/material-tabs'
import { DocumentPreviewContainer } from '@/components/material-review/document-preview-container'
import { UpdateMaterialDialog } from '@/components/material-review/update-material-dialog'
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter,
} from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'
import { useNotificationStore } from '@/lib/stores/notification-store'
import { useToast } from '@/hooks/use-toast'
import { useAuthStore } from '@/lib/stores/auth-store'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'
import { approveMaterial } from '@/lib/api/materials'
import { updateApplicationStatus } from '@/lib/api/applications'
import { createOperationLog } from '@/lib/api/operation-logs'

interface MaterialReviewClientProps {
  application: Application
  materials: Material[]
  progress: { completed: number; total: number }
}

export function MaterialReviewClient({
  application,
  materials,
  progress,
}: MaterialReviewClientProps) {
  const router = useRouter()
  const { toast } = useToast()
  const addNotification = useNotificationStore((state) => state.addNotification)
  const currentUser = useAuthStore((state) => state.currentUser)

  // Find the first pending material (default selection)
  const defaultMaterial = materials.find(m => m.status === 'pending') || materials[0]
  const [currentMaterial, setCurrentMaterial] = useState<Material | undefined>(defaultMaterial)
  const [localMaterials, setLocalMaterials] = useState<Material[]>(materials)
  const [isCompleteDialogOpen, setIsCompleteDialogOpen] = useState(false)
  const [isApproving, setIsApproving] = useState(false)
  const [isUpdateDialogOpen, setIsUpdateDialogOpen] = useState(false)
  const [localProgress, setLocalProgress] = useState<{ completed: number; total: number } | null>(null)
  const switchToGoodCase = useMaterialCaseStore((state) => state.switchToGoodCase)

  // Workflow step tracking
  const [activeTab, setActiveTab] = useState('validation-result') // Default to validation tab (校验结论优先)
  const [workflowSteps, setWorkflowSteps] = useState({
    parsingConfirmed: false,  // Step 1: 解析结果确认
    validationReviewed: false // Step 2: 校验结论审核
  })

  const handleConfirmParsing = () => {
    // Update step 1 as complete
    setWorkflowSteps(prev => ({ ...prev, parsingConfirmed: true }))

    // Switch to validation tab
    setActiveTab('validation-result')

    // Show success toast
    toast({
      title: '解析结果已确认',
      description: '已切换到完整性校验结论审核',
    })
  }

  const handleOpenUpdateDialog = () => {
    setIsUpdateDialogOpen(true)
  }

  const handleUpdateSuccess = () => {
    // Switch to good case
    switchToGoodCase()

    // Update current material status to passed
    if (currentMaterial) {
      const updatedMaterials = localMaterials.map(m =>
        m.id === currentMaterial.id ? { ...m, status: 'passed' as const } : m
      )
      setLocalMaterials(updatedMaterials)

      // Update current material
      setCurrentMaterial({ ...currentMaterial, status: 'passed' })
    }

    // Update progress to 11/11 (all materials passed)
    setLocalProgress({ completed: 11, total: 11 })

    // Show success toast
    toast({
      title: '材料更新成功',
      description: '材料已更新，校验结果已刷新',
    })
  }

  const handleMaterialSelect = (material: Material) => {
    setCurrentMaterial(material)
  }

  const handleApprove = async () => {
    if (!currentMaterial || !currentUser) return

    try {
      setIsApproving(true)

      // 1. Update current material status to passed
      await approveMaterial(currentMaterial.id)

      // Update local state
      currentMaterial.status = 'passed'

      // 2. Calculate new progress
      const updatedMaterials = materials.map(m =>
        m.id === currentMaterial.id ? { ...m, status: 'passed' as const } : m
      )
      const allPassed = updatedMaterials.every(m => m.status === 'passed')

      // 3. Record operation log
      await createOperationLog({
        applicationId: application.applicationNumber,
        operatorId: currentUser.id,
        operationType: '审核通过',
        operationContent: `审核通过材料：${currentMaterial.materialName}`,
        metadata: {
          material_type: currentMaterial.materialType,
          material_name: currentMaterial.materialName,
        },
      })

      // 4. If all materials passed, update application status
      if (allPassed) {
        await updateApplicationStatus(
          application.applicationNumber,
          '材料已通过',
          'YHN' // Next stage handler: approver
        )

        // Record stage transition log
        await createOperationLog({
          applicationId: application.applicationNumber,
          operatorId: currentUser.id,
          operationType: '阶段流转',
          operationContent: '材料录入审核完成，流转至信贷业务审批阶段',
          metadata: {
            from_stage: '材料录入审核',
            to_stage: '信贷业务审批',
            total_materials: materials.length,
          },
        })

        // Send notification to approver
        addNotification({
          title: '新申请待审批',
          message: `申请 ${application.applicationNumber} (${application.applicantName}) 材料审核完成，请进行业务审批`,
          type: 'info',
          targetRole: '审批专家',
          link: `/credit-approval/${application.applicationNumber}`,
        })

        // Show completion dialog
        setIsCompleteDialogOpen(true)
      } else {
        // Just show success toast
        toast({
          title: '审核成功',
          description: `${currentMaterial.materialName}已审核通过`,
        })

        // Navigate to next pending material or home
        const nextPending = materials.find(m => m.status === 'pending' && m.id !== currentMaterial.id)
        if (nextPending) {
          setCurrentMaterial(nextPending)
        } else {
          router.push('/')
        }
      }
    } catch (error) {
      console.error('Failed to approve material:', error)
      toast({
        title: '操作失败',
        description: '审核确认失败，请重试',
        variant: 'destructive',
      })
    } finally {
      setIsApproving(false)
    }
  }

  return (
    <>
      {/* Fixed container covering viewport below global header (64px) */}
      <div className="fixed top-16 left-0 right-0 bottom-0 z-[45] flex flex-col">
        {/* Breadcrumb Navigation Area - 56px */}
        <ApplicationHeader
          application={application}
          onApprove={handleApprove}
          isLoading={isApproving}
          disabled={!currentMaterial}
        />

        {/* Three-column layout */}
        <div className="flex flex-1 overflow-hidden">
          {/* Left Column - Material Navigation (240px) */}
          <MaterialSidebar
            materials={localMaterials}
            currentMaterialId={currentMaterial?.id}
            onMaterialSelect={handleMaterialSelect}
            progress={localProgress || progress}
          />

          {/* Middle Column - Document Preview (flex-1, equal width with right) */}
          <DocumentPreviewContainer
            material={currentMaterial}
            activeTab={activeTab === 'parse-result' ? 'parse' : 'validation'}
            onUpdateMaterial={handleOpenUpdateDialog}
            data-testid="document-preview"
          />

          {/* Right Column - Tab Area (flex-1, equal width with middle) */}
          <div className="flex-1 bg-white border-l border-gray-200 flex flex-col overflow-y-auto">
            <MaterialTabs
              materialId={currentMaterial?.id}
              materialName={currentMaterial?.materialName}
              activeTab={activeTab}
              onTabChange={setActiveTab}
              onConfirmParsing={handleConfirmParsing}
              onUpdateMaterial={handleOpenUpdateDialog}
            />
          </div>
        </div>
      </div>

      {/* Complete Dialog */}
      <Dialog open={isCompleteDialogOpen} onOpenChange={setIsCompleteDialogOpen}>
        <DialogContent className="max-w-md">
          <DialogHeader>
            <DialogTitle className="text-center text-2xl">
              🎉 材料录入审核完成
            </DialogTitle>
          </DialogHeader>

          <div className="space-y-4 py-4">
            <div className="space-y-2">
              <div className="flex justify-between">
                <span className="text-sm text-gray-600">申请人:</span>
                <span className="font-medium">
                  {application.applicantName} ({application.applicationNumber})
                </span>
              </div>
              <div className="flex justify-between">
                <span className="text-sm text-gray-600">审核材料:</span>
                <span className="font-medium">{materials.length}项</span>
              </div>
              <div className="flex justify-between">
                <span className="text-sm text-gray-600">审核结果:</span>
                <span className="font-medium text-green-600">全部通过</span>
              </div>
            </div>

            <div className="text-center text-sm text-gray-600 bg-blue-50 p-3 rounded-md">
              该申请将流转至"信贷业务审批"阶段
            </div>
          </div>

          <DialogFooter>
            <Button
              className="w-full"
              onClick={() => {
                setIsCompleteDialogOpen(false)
                router.push('/')
              }}
            >
              返回工作台
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Update Material Dialog */}
      <UpdateMaterialDialog
        open={isUpdateDialogOpen}
        onClose={() => setIsUpdateDialogOpen(false)}
        materialName={currentMaterial?.materialName || '银行流水'}
        problemDescription="流水第1页、第2页被透明塑料袋覆盖，导致大面积反光，影响文字清晰度。请重新拍摄或扫描。"
        applicationNumber={application.applicationNumber}
        onUploadSuccess={handleUpdateSuccess}
      />
    </>
  )
}
