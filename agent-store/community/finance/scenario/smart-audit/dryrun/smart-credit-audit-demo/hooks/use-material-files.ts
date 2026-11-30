/**
 * useMaterialFiles Hook
 *
 * Fetches material files from Supabase for a given material ID
 */

'use client'

import { useState, useEffect } from 'react'
import { supabase } from '@/lib/supabase/client'
import { MaterialFile } from '@/components/material-review/types'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'

interface UseMaterialFilesResult {
  files: MaterialFile[]
  isLoading: boolean
  error: Error | null
  currentPage: number
  setCurrentPage: (page: number) => void
  refetch: () => Promise<void>
}

export function useMaterialFiles(materialId: string): UseMaterialFilesResult {
  const [files, setFiles] = useState<MaterialFile[]>([])
  const [isLoading, setIsLoading] = useState(true)
  const [error, setError] = useState<Error | null>(null)
  const [currentPage, setCurrentPage] = useState(1)

  // Subscribe to case type from store
  const caseType = useMaterialCaseStore((state) => state.caseType)

  const fetchFiles = async () => {
    setIsLoading(true)
    setError(null)

    try {
      // For demo: Use local files for bank flow material
      // Check if this is the bank flow material by ID or type
      // In demo mode, we hardcode the three bank flow pages
      const isLocalMode = process.env.NEXT_PUBLIC_USE_LOCAL_DB === 'true'

      if (isLocalMode) {
        // Determine file prefix based on case type
        //
        // ⚠️ 凭证图片说明（重要）：
        // 出于安全合规考虑，仓库不携带任何银行流水图片。以下 URL 指向的
        // 6 张 JPG 需要用户自行放置到 public/materials/bank-flow/ 目录：
        //   - 好案例（caseType='good'）：正常流水第一页.jpg / 第二页.jpg / 第三页.jpg
        //     （拍摄清晰、无反光的银行流水，用于演示「审核通过」流程）
        //   - 坏案例（caseType='bad'）：反光流水第一页.jpg / 第二页.jpg / 第三页.jpg
        //     （隔塑料袋/玻璃拍摄产生大面积反光的同一张流水，用于演示「驳回重拍」流程）
        // 文件名必须与上述完全一致（含中文），格式为 JPG，建议竖版 A4 比例。
        // 详细规格见 public/materials/bank-flow/README.md 与项目 README「演示材料准备」章节。
        // 图片缺失时，材料审核页的凭证预览将无法显示（不阻塞其他功能）。
        const prefix = caseType === 'good' ? '正常流水' : '反光流水'

        // Hardcoded bank flow images for demo - files change based on caseType
        // 注意：这些图片需用户自行放置（见上方 ⚠️ 凭证图片说明），仓库中不含图片文件
        const localFiles: MaterialFile[] = [
          {
            id: `bank-flow-page-1-${caseType}`,
            url: `/materials/bank-flow/${prefix}第一页.jpg`,
            pageNumber: 1,
            fileName: `${prefix}第一页`,
          },
          {
            id: `bank-flow-page-2-${caseType}`,
            url: `/materials/bank-flow/${prefix}第二页.jpg`,
            pageNumber: 2,
            fileName: `${prefix}第二页`,
          },
          {
            id: `bank-flow-page-3-${caseType}`,
            url: `/materials/bank-flow/${prefix}第三页.jpg`,
            pageNumber: 3,
            fileName: `${prefix}第三页`,
          },
        ]

        setFiles(localFiles)

        // Reset to first page if current page exceeds total pages
        if (currentPage > localFiles.length && localFiles.length > 0) {
          setCurrentPage(1)
        }

        setIsLoading(false)
        return
      }

      // Fetch material files from database (production mode)
      const { data, error: fetchError } = await supabase
        .from('material_files')
        .select('*')
        .eq('material_id', materialId)
        .order('page_number', { ascending: true })

      if (fetchError) {
        throw new Error(`Failed to fetch material files: ${fetchError.message}`)
      }

      // Transform data to MaterialFile format
      const transformedFiles: MaterialFile[] = (data || []).map((file: any) => ({
        id: file.id,
        url: file.file_url,
        pageNumber: file.page_number,
        fileName: file.file_name || `第${file.page_number}页`,
      }))

      setFiles(transformedFiles)

      // Reset to first page if current page exceeds total pages
      if (currentPage > transformedFiles.length && transformedFiles.length > 0) {
        setCurrentPage(1)
      }
    } catch (err) {
      setError(err instanceof Error ? err : new Error('Unknown error'))
      setFiles([])
    } finally {
      setIsLoading(false)
    }
  }

  useEffect(() => {
    if (materialId) {
      fetchFiles()
    }
  }, [materialId, caseType])

  return {
    files,
    isLoading,
    error,
    currentPage,
    setCurrentPage,
    refetch: fetchFiles,
  }
}
