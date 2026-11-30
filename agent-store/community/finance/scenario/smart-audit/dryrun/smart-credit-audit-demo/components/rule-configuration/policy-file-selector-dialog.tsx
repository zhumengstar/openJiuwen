'use client'

import { useState, useEffect } from 'react'
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter
} from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'
import { RadioGroup, RadioGroupItem } from '@/components/ui/radio-group'
import { Label } from '@/components/ui/label'
import { getAvailablePolicyFiles } from '@/lib/api/rule-configuration'
import type { PolicyFile } from '@/lib/types/rule-configuration'

interface PolicyFileSelectorDialogProps {
  open: boolean
  onClose: () => void
  onSelect: (policyId: string, file: PolicyFile) => void
}

export function PolicyFileSelectorDialog({
  open,
  onClose,
  onSelect
}: PolicyFileSelectorDialogProps) {
  const [files, setFiles] = useState<PolicyFile[]>([])
  const [selectedId, setSelectedId] = useState<string>('')
  const [loading, setLoading] = useState(false)

  useEffect(() => {
    if (open) {
      setLoading(true)
      getAvailablePolicyFiles()
        .then(files => {
          setFiles(files)
          setSelectedId('policy-sme-subsidy-2026') // 默认选中演示文件
        })
        .finally(() => setLoading(false))
    }
  }, [open])

  const handleConfirm = () => {
    if (selectedId) {
      const selectedFile = files.find(f => f.id === selectedId)
      if (selectedFile) {
        onSelect(selectedId, selectedFile)
      }
    }
  }

  return (
    <Dialog open={open} onOpenChange={onClose}>
      <DialogContent className="max-w-xl">
        <DialogHeader>
          <DialogTitle>选择政策文件</DialogTitle>
        </DialogHeader>

        <div className="py-4">
          <h4 className="text-sm font-medium mb-3">📁 可用政策文件</h4>

          {loading ? (
            <div className="text-center py-8 text-gray-500">加载中...</div>
          ) : (
            <div className="max-h-80 overflow-y-auto pr-4 space-y-2">
              <RadioGroup value={selectedId} onValueChange={setSelectedId}>
                {files.map(file => (
                  <div
                    key={file.id}
                    className={`p-4 rounded-md cursor-pointer hover:bg-gray-50 transition-colors border-l-4 ${
                      selectedId === file.id ? 'bg-blue-50 border-blue-500' : 'border-transparent'
                    }`}
                    onClick={() => setSelectedId(file.id)}
                  >
                    <div className="flex items-start gap-3">
                      <RadioGroupItem value={file.id} id={file.id} className="mt-1 pointer-events-auto" />
                      <Label htmlFor={file.id} className="flex-1 cursor-pointer pointer-events-auto">
                        <div className="mb-2">
                          <div className="font-medium text-gray-800 break-words leading-relaxed">
                            {file.name}
                          </div>
                          <div className="mt-1 flex justify-end">
                            <span className="text-xs px-2 py-1 rounded bg-gray-100 text-gray-600 shrink-0">
                              {file.category}
                            </span>
                          </div>
                        </div>
                        <div className="text-xs text-gray-400">
                          来源：{file.source}
                        </div>
                      </Label>
                    </div>
                  </div>
                ))}
              </RadioGroup>
            </div>
          )}

          <div className="mt-4 p-3 bg-blue-50 rounded-md text-sm text-blue-700 flex items-start gap-2">
            <span>💡</span>
            <span>提示：选择政策文件后，AI将自动解析并生成审批规则</span>
          </div>
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose}>取消</Button>
          <Button onClick={handleConfirm} disabled={!selectedId || loading}>
            确认上传
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
