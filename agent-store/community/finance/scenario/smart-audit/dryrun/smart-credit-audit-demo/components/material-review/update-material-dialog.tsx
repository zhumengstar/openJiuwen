'use client'

import { useState, useRef, useEffect } from 'react'
import { useRouter } from 'next/navigation'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'
import { Alert, AlertDescription } from '@/components/ui/alert'
import { Upload, FileText, X, CheckCircle2, Loader2 } from 'lucide-react'
import { useToast } from '@/hooks/use-toast'
import Image from 'next/image'
import { preloadGoodCaseImages } from '@/lib/utils/file-utils'

interface UpdateMaterialDialogProps {
  open: boolean
  onClose: () => void
  materialName: string
  problemDescription: string
  applicationNumber: string
  onUploadSuccess?: () => void
}

export function UpdateMaterialDialog({
  open,
  onClose,
  materialName,
  problemDescription,
  applicationNumber,
  onUploadSuccess,
}: UpdateMaterialDialogProps) {
  const router = useRouter()
  const { toast } = useToast()
  const fileInputRef = useRef<HTMLInputElement>(null)
  const [selectedFiles, setSelectedFiles] = useState<File[]>([])
  const [isUploading, setIsUploading] = useState(false)
  const [isDragging, setIsDragging] = useState(false)
  const [isPreloading, setIsPreloading] = useState(false)

  // 弹框打开时自动预加载 Good case 照片
  useEffect(() => {
    if (open) {
      const preloadImages = async () => {
        setIsPreloading(true)
        const goodCaseFiles = await preloadGoodCaseImages()
        if (goodCaseFiles.length > 0) {
          setSelectedFiles(goodCaseFiles)
        }
        setIsPreloading(false)
      }
      preloadImages()
    } else {
      setSelectedFiles([])
    }
  }, [open])

  const handleDragOver = (e: React.DragEvent) => {
    e.preventDefault()
    setIsDragging(true)
  }

  const handleDragLeave = () => {
    setIsDragging(false)
  }

  const handleDrop = (e: React.DragEvent) => {
    e.preventDefault()
    setIsDragging(false)

    const files = Array.from(e.dataTransfer.files)
    const imageFiles = files.filter((file) =>
      ['image/jpeg', 'image/png', 'image/jpg', 'application/pdf'].includes(file.type)
    )

    if (imageFiles.length > 0) {
      setSelectedFiles((prev) => [...prev, ...imageFiles])
    }
  }

  const handleRemoveFile = (index: number) => {
    setSelectedFiles((prev) => prev.filter((_, i) => i !== index))
  }

  const handleConfirmUpload = async () => {
    // Allow uploading without selecting files for demo purposes
    setIsUploading(true)

    try {
      // Simulate upload process
      await new Promise((resolve) => setTimeout(resolve, 1500))

      // Show success message
      toast({
        title: '上传成功',
        description: '材料已更新，正在重新校验...',
      })

      // Call success callback (this will switch to good case)
      onUploadSuccess?.()

      // Close dialog
      onClose()

      // Reset state
      setSelectedFiles([])

      // Navigate to material review page
      setTimeout(() => {
        router.push(`/material-review/${applicationNumber}`)
      }, 500)
    } catch (error) {
      toast({
        title: '上传失败',
        description: '请稍后重试',
        variant: 'destructive',
      })
    } finally {
      setIsUploading(false)
    }
  }

  const handleCancel = () => {
    setSelectedFiles([])
    onClose()
  }

  const formatFileSize = (bytes: number): string => {
    if (bytes < 1024) return `${bytes} B`
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  }

  return (
    <Dialog open={open} onOpenChange={onClose}>
      <DialogContent className="max-w-2xl max-h-[90vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle>更新材料</DialogTitle>
          <DialogDescription>
            请重新上传符合要求的 {materialName}
          </DialogDescription>
        </DialogHeader>

        <div className="space-y-6 py-4">
          {/* Problem Description */}
          <Alert variant="destructive">
            <AlertDescription>
              <div className="font-medium mb-2">当前问题：</div>
              <div className="text-sm whitespace-pre-wrap">{problemDescription}</div>
            </AlertDescription>
          </Alert>

          {/* Selected Files List */}
          {selectedFiles.length > 0 && (
            <div className="space-y-3">
              <h3 className="font-medium text-gray-900">
                已选择的文件 ({selectedFiles.length})
              </h3>
              <div className="grid grid-cols-3 gap-4">
                {selectedFiles.map((file, index) => {
                  const previewUrl = URL.createObjectURL(file)
                  return (
                    <div
                      key={index}
                      className="relative group bg-gray-50 rounded-lg overflow-hidden border-2 border-gray-200 hover:border-blue-400 transition-colors"
                    >
                      {/* 图片预览 */}
                      <div className="relative aspect-[3/4] bg-white">
                        <Image
                          src={previewUrl}
                          alt={file.name}
                          fill
                          className="object-cover"
                          sizes="(max-width: 768px) 100vw, (max-width: 1200px) 50vw, 33vw"
                        />
                        {/* 页码覆盖层 */}
                        <div className="absolute top-2 left-2 bg-black/70 text-white px-2 py-1 rounded text-sm">
                          第 {index + 1} 页
                        </div>
                      </div>
                      {/* 文件信息 */}
                      <div className="p-3">
                        <div className="font-medium text-sm truncate">{file.name}</div>
                        <div className="text-xs text-gray-600 mt-1">
                          {formatFileSize(file.size)}
                        </div>
                      </div>
                      {/* 移除按钮 */}
                      <Button
                        variant="ghost"
                        size="sm"
                        onClick={() => handleRemoveFile(index)}
                        disabled={isUploading}
                        className="absolute top-2 right-2 opacity-0 group-hover:opacity-100 transition-opacity bg-white/90 hover:bg-white shadow-sm"
                      >
                        <X className="h-4 w-4" />
                      </Button>
                    </div>
                  )
                })}
              </div>
            </div>
          )}

          {/* 加载状态 */}
          {isPreloading && (
            <div className="flex items-center justify-center py-8">
              <Loader2 className="h-8 w-8 text-blue-500 animate-spin mr-3" />
              <span className="text-gray-600">正在加载照片...</span>
            </div>
          )}
        </div>

        <DialogFooter>
          <Button
            variant="outline"
            onClick={handleCancel}
            disabled={isUploading}
          >
            取消
          </Button>
          <Button
            onClick={handleConfirmUpload}
            disabled={isUploading}
          >
            {isUploading ? (
              <>
                <Loader2 className="h-4 w-4 mr-2 animate-spin" />
                上传中...
              </>
            ) : (
              '确认上传'
            )}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
