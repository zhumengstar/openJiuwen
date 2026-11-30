import { getApplicationByNumber, getRejectionReasons, getPendingSupplementMaterials } from '@/lib/api/materials'
import { UploadClient } from './upload-client'

export default async function MaterialUploadPage({
  params,
}: {
  params: Promise<{ applicationNumber: string }>
}) {
  // Next.js 16: params is a Promise, must await first
  const { applicationNumber } = await params

  // Fetch data on server side
  const application = await getApplicationByNumber(applicationNumber)
  const rejectionReasons = await getRejectionReasons(applicationNumber)
  const pendingMaterialsData = await getPendingSupplementMaterials(applicationNumber)

  // Convert Material[] to string[] (material type names)
  const pendingMaterials = pendingMaterialsData.map(m => m.material_type?.type_name || '未知材料')

  // Handle not found
  if (!application) {
    return (
      <div className="min-h-screen bg-gray-50 flex items-center justify-center">
        <div className="text-center">
          <p className="text-red-600 mb-4">申请不存在</p>
          <a
            href="/"
            className="inline-flex items-center justify-center rounded-md text-sm font-medium ring-offset-white transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-slate-950 focus-visible:ring-offset-2 disabled:pointer-events-none disabled:opacity-50 bg-slate-900 text-slate-50 hover:bg-slate-900/90 h-10 px-4 py-2"
          >
            返回首页
          </a>
        </div>
      </div>
    )
  }

  return (
    <UploadClient
      application={application}
      rejectionReasons={rejectionReasons}
      pendingMaterials={pendingMaterials}
      applicationNumber={applicationNumber}
    />
  )
}
