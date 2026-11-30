/**
 * 将图片 URL 转换为 File 对象
 */
export async function urlToFile(url: string, filename: string): Promise<File> {
  const response = await fetch(url)
  const blob = await response.blob()
  const mimeType = url.endsWith('.png') ? 'image/png' : 'image/jpeg'
  return new File([blob], filename, { type: mimeType })
}

/**
 * 预加载 Good case 银行流水图片
 *
 * ⚠️ 凭证图片说明（重要）：
 * 出于安全合规考虑，仓库不携带任何银行流水图片。下列 URL 指向的
 * 3 张 JPG 需要用户自行放置到 public/materials/bank-flow/ 目录：
 *   - 正常流水第一页.jpg / 正常流水第二页.jpg / 正常流水第三页.jpg
 *   （拍摄清晰、无反光的银行流水，用于演示「审核通过」流程）
 * 坏案例则对应 反光流水第一/二/三页.jpg（隔塑料袋拍摄产生反光，演示「驳回重拍」）。
 * 文件名必须完全一致（含中文），格式为 JPG，建议竖版 A4 比例。
 * 详细规格见 public/materials/bank-flow/README.md 与项目 README「演示材料准备」章节。
 */
export async function preloadGoodCaseImages(): Promise<File[]> {
  const goodCasePaths = [
    { url: '/materials/bank-flow/正常流水第一页.jpg', name: '正常流水第一页.jpg' },
    { url: '/materials/bank-flow/正常流水第二页.jpg', name: '正常流水第二页.jpg' },
    { url: '/materials/bank-flow/正常流水第三页.jpg', name: '正常流水第三页.jpg' },
  ]

  try {
    const files = await Promise.all(
      goodCasePaths.map(path => urlToFile(path.url, path.name))
    )
    return files
  } catch (error) {
    console.error('Failed to preload Good case images:', error)
    return []
  }
}
