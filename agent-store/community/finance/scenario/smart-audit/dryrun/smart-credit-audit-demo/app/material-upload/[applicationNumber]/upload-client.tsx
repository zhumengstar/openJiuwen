'use client'

import { useState } from 'react'
import { useRouter } from 'next/navigation'
import { Application } from '@/types/application'
import { RejectionReason } from '@/types/material'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Alert, AlertDescription } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'
import { Upload, CheckCircle2, AlertCircle, FileText } from 'lucide-react'
import { useToast } from '@/hooks/use-toast'
import { UpdateMaterialDialog } from '@/components/material-review/update-material-dialog'

interface UploadClientProps {
  application: Application
  rejectionReasons: RejectionReason[]
  pendingMaterials: string[]
  applicationNumber: string
}

export function UploadClient({
  application,
  rejectionReasons,
  pendingMaterials,
  applicationNumber
}: UploadClientProps) {
  const router = useRouter()
  const { toast } = useToast()
  const [uploadedFiles, setUploadedFiles] = useState<File[]>([])
  const [isUploading, setIsUploading] = useState(false)
  const [updateDialogOpen, setUpdateDialogOpen] = useState(false)

  const handleFileSelect = (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(e.target.files || [])
    setUploadedFiles(prev => [...prev, ...files])
  }

  const handleUpload = async () => {
    setIsUploading(true)
    // Simulate upload delay
    await new Promise(resolve => setTimeout(resolve, 1500))
    setIsUploading(false)

    toast({
      title: '上传成功',
      description: '材料已上传，等待录审专员审核',
    })

    // Redirect to home after showing success
    setTimeout(() => {
      router.push('/')
    }, 2000)
  }

  return (
    <div className="min-h-[calc(100vh-56px)] bg-gray-50">
      {/* Sub Header - Application Info */}
      <div className="bg-white border-b border-gray-200">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8 py-3">
          <p className="text-sm text-muted-foreground">
            申请编号: {applicationNumber}
          </p>
        </div>
      </div>

      <main className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8 py-8">
        <div className="grid grid-cols-1 lg:grid-cols-3 gap-6">
          {/* Left Column - Application Info & Rejection Reasons */}
          <div className="lg:col-span-1 space-y-6">
            {/* Application Info */}
            <Card>
              <CardHeader>
                <CardTitle className="text-lg">申请信息</CardTitle>
              </CardHeader>
              <CardContent className="space-y-3">
                <div>
                  <div className="text-sm text-gray-600">申请人</div>
                  <div className="font-medium">{application.applicantName}</div>
                </div>
                <div>
                  <div className="text-sm text-gray-600">申请金额</div>
                  <div className="font-medium">¥{(application.applicationAmount || 0).toLocaleString()}</div>
                </div>
                <div>
                  <div className="text-sm text-gray-600">贷款类型</div>
                  <div className="font-medium">{application.loanType}</div>
                </div>
              </CardContent>
            </Card>

            {/* Rejection Reasons */}
            <Card>
              <CardHeader>
                <CardTitle className="text-lg flex items-center gap-2">
                  <AlertCircle className="h-5 w-5 text-orange-600" />
                  补件原因
                </CardTitle>
              </CardHeader>
              <CardContent>
                {rejectionReasons.length > 0 ? (
                  <div className="space-y-4">
                    {rejectionReasons.map((reason, index) => (
                      <Alert key={index} variant="destructive">
                        <AlertCircle className="h-4 w-4" />
                        <AlertDescription>
                          <div className="font-medium mb-1">{reason.materialName}</div>
                          <div className="text-sm whitespace-pre-wrap">{reason.reason}</div>
                        </AlertDescription>
                      </Alert>
                    ))}
                  </div>
                ) : (
                  <p className="text-sm text-gray-600">无补件原因</p>
                )}
              </CardContent>
            </Card>

            {/* Pending Materials List */}
            <Card>
              <CardHeader>
                <CardTitle className="text-lg flex items-center gap-2">
                  <FileText className="h-5 w-5" />
                  待补件材料
                </CardTitle>
              </CardHeader>
              <CardContent>
                {pendingMaterials.length > 0 ? (
                  <ul className="space-y-2">
                    {pendingMaterials.map((material, index) => (
                      <li key={index} className="flex items-center gap-2">
                        <Badge variant="outline">{material}</Badge>
                      </li>
                    ))}
                  </ul>
                ) : (
                  <p className="text-sm text-gray-600">无待补件材料</p>
                )}
              </CardContent>
            </Card>
          </div>

          {/* Right Column - Upload Area */}
          <div className="lg:col-span-2">
            <Card className="h-full">
              <CardHeader>
                <CardTitle className="text-xl">上传补件材料</CardTitle>
              </CardHeader>
              <CardContent className="space-y-6">
                {/* Upload Zone */}
                <div className="border-2 border-dashed border-gray-300 rounded-lg p-12 text-center hover:border-gray-400 transition-colors">
                  <Upload className="h-16 w-16 text-gray-400 mx-auto mb-4" />
                  <h3 className="text-lg font-medium text-gray-900 mb-2">
                    拖拽文件到此处或点击上传
                  </h3>
                  <p className="text-sm text-gray-600 mb-4">
                    支持 JPG、PNG、PDF 格式，单个文件不超过 10MB
                  </p>
                  <input
                    type="file"
                    id="file-upload"
                    multiple
                    accept=".jpg,.jpeg,.png,.pdf"
                    onChange={handleFileSelect}
                    className="hidden"
                  />
                  <label htmlFor="file-upload" className="cursor-pointer">
                    <Button type="button">选择文件</Button>
                  </label>
                </div>

                {/* Uploaded Files List */}
                {uploadedFiles.length > 0 && (
                  <div className="space-y-3">
                    <h3 className="font-medium text-gray-900">已选择的文件</h3>
                    {uploadedFiles.map((file, index) => (
                      <div
                        key={index}
                        className="flex items-center justify-between p-3 bg-gray-50 rounded-lg"
                      >
                        <div className="flex items-center gap-3">
                          <FileText className="h-5 w-5 text-gray-400" />
                          <div>
                            <div className="font-medium">{file.name}</div>
                            <div className="text-sm text-gray-600">
                              {(file.size / 1024).toFixed(1)} KB
                            </div>
                          </div>
                        </div>
                        <Button
                          variant="ghost"
                          size="sm"
                          onClick={() => {
                            setUploadedFiles(prev => prev.filter((_, i) => i !== index))
                          }}
                        >
                          移除
                        </Button>
                      </div>
                    ))}
                  </div>
                )}

                {/* Upload Requirements */}
                <Alert>
                  <CheckCircle2 className="h-4 w-4" />
                  <AlertDescription>
                    <strong>上传要求：</strong>
                    <ul className="list-disc list-inside mt-2 text-sm space-y-1">
                      <li>图像清晰，无遮挡物</li>
                      <li>无反光、无模糊</li>
                      <li>内容完整，四角齐全</li>
                      <li>文件大小不超过 10MB</li>
                    </ul>
                  </AlertDescription>
                </Alert>

                {/* Action Buttons */}
                <div className="flex gap-3 pt-4">
                  <Button
                    variant="outline"
                    className="flex-1"
                    onClick={() => router.push('/')}
                  >
                    取消
                  </Button>
                  <Button
                    className="flex-1"
                    onClick={() => setUpdateDialogOpen(true)}
                  >
                    <Upload className="h-4 w-4 mr-2" />
                    更新材料
                  </Button>
                </div>
              </CardContent>
            </Card>
          </div>
        </div>
      </main>

      {/* Update Material Dialog */}
      <UpdateMaterialDialog
        open={updateDialogOpen}
        onClose={() => setUpdateDialogOpen(false)}
        materialName={rejectionReasons[0]?.materialName || '银行流水'}
        problemDescription={rejectionReasons[0]?.reason || '请重新上传材料'}
        applicationNumber={applicationNumber}
        onUploadSuccess={() => {
          toast({
            title: '材料更新成功',
            description: '正在跳转到材料审核页面...',
          })
        }}
      />
    </div>
  )
}
