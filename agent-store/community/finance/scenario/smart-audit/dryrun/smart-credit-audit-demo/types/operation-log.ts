/**
 * Operation Log Types
 */

export interface OperationLog {
  id: string
  applicationId: string
  operatorId: string
  operatorName: string
  operatorRole: string
  operationType: string
  operationContent: string
  metadata?: Record<string, unknown>
  createdAt: string
}

export interface OperationLogSidebarProps {
  applicationId: string
  open: boolean
  onClose: () => void
  logs?: OperationLog[]
}
