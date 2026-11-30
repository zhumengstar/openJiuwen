import { PERSONAL_CREDIT_MATERIALS, type MaterialCategory } from '@/types/material'

/**
 * 申请材料列表
 *
 * 分组表格式展示4类11种材料
 */
export function MaterialGrid() {
  // 按类别分组材料
  const materialsByCategory = PERSONAL_CREDIT_MATERIALS.reduce(
    (acc, material) => {
      if (!acc[material.category]) {
        acc[material.category] = []
      }
      acc[material.category].push(material)
      return acc
    },
    {} as Record<MaterialCategory, typeof PERSONAL_CREDIT_MATERIALS>
  )

  // 材料数据
  const materialData: Record<string, {
    fileName?: string
    fileSize?: string
    uploaded: boolean
  }> = {
    id_card: { fileName: '身份证正反面.jpg', fileSize: '2.3MB', uploaded: true },
    face_verification: { fileName: '人脸识别通过', uploaded: true },
    household_register: { uploaded: false },
    bank_statement: { fileName: '银行流水_3页.pdf', fileSize: '1.8MB', uploaded: true },
    income_certificate: { fileName: '收入证明.pdf', fileSize: '856KB', uploaded: true },
    tax_certificate: { fileName: '个税完税证明.pdf', fileSize: '1.2MB', uploaded: true },
    social_security: { fileName: '社保参保证明.pdf', fileSize: '920KB', uploaded: true },
    property_certificate: { uploaded: false },
    loan_clearance: { uploaded: false },
    loan_application: { fileName: '贷款申请表_已签.pdf', fileSize: '1.1MB', uploaded: true },
    authorization_agreement: { fileName: '授权协议_已签.pdf', fileSize: '980KB', uploaded: true },
  }

  const categories = Object.entries(materialsByCategory)

  return (
    <div>
      {/* 表头 */}
      <div className="grid grid-cols-[120px_1fr_100px] gap-4 pb-2 text-xs font-bold text-muted-foreground border-b">
        <span>材料名称</span>
        <span>文件信息</span>
        <span className="text-right">状态</span>
      </div>

      {/* 材料列表 */}
      {categories.map(([category, materials]) => (
        <div key={category} className="mt-3">
          {/* 类别标题 */}
          <div className="text-sm font-bold text-foreground mb-2">{category}</div>

          {/* 材料行 */}
          {materials.map((material) => {
            const data = materialData[material.type]
            return (
              <div
                key={material.type}
                className="grid grid-cols-[120px_1fr_100px] gap-4 py-1.5 text-sm hover:bg-muted/50 rounded transition-colors"
              >
                <span className="text-foreground">{material.name}</span>
                <span className="text-muted-foreground truncate">
                  {data.fileName ? (
                    <>
                      {data.fileName}
                      {data.fileSize && ` (${data.fileSize})`}
                    </>
                  ) : (
                    '—'
                  )}
                </span>
                <span className={`text-right ${data.uploaded ? 'text-emerald-600' : 'text-muted-foreground'}`}>
                  {data.uploaded ? '已上传' : '未上传'}
                </span>
              </div>
            )
          })}
        </div>
      ))}
    </div>
  )
}
