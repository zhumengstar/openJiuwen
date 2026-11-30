/**
 * 演示凭证图片存在性守卫
 *
 * ⚠️ 出于安全合规考虑，仓库不携带任何银行流水图片（即使是虚构的演示图片也不允许入库）。
 * E2E 测试需要用 public/materials/bank-flow/ 下的 6 张 JPG 模拟文件上传：
 *   - 好案例：正常流水第一/二/三页.jpg（清晰、无反光的银行流水）
 *   - 坏案例：反光流水第一/二/三页.jpg（隔塑料袋拍摄产生大面积反光）
 * 用户必须按 public/materials/bank-flow/README.md 与项目 README「演示材料准备」章节
 * 自行放置同名图片后，相关 E2E 用例才会执行；图片缺失时自动跳过（skip）而非报错。
 */

import * as fs from 'fs'
import * as path from 'path'

const BANK_FLOW_DIR = path.join(process.cwd(), 'public', 'materials', 'bank-flow')

/** 好案例（goodCase）3 张图片的仓库相对路径 */
export const GOOD_CASE_FILES = [
  'public/materials/bank-flow/正常流水第一页.jpg',
  'public/materials/bank-flow/正常流水第二页.jpg',
  'public/materials/bank-flow/正常流水第三页.jpg',
]

/** 坏案例（badCase）3 张图片的仓库相对路径 */
export const BAD_CASE_FILES = [
  'public/materials/bank-flow/反光流水第一页.jpg',
  'public/materials/bank-flow/反光流水第二页.jpg',
  'public/materials/bank-flow/反光流水第三页.jpg',
]

/** 检查指定相对路径列表是否全部存在 */
export function filesExist(relPaths: string[]): boolean {
  return relPaths.every((p) => fs.existsSync(path.join(process.cwd(), p)))
}

/** 好案例图片是否全部就位 */
export function goodCaseImagesReady(): boolean {
  return filesExist(GOOD_CASE_FILES)
}

/** 坏案例图片是否全部就位 */
export function badCaseImagesReady(): boolean {
  return filesExist(BAD_CASE_FILES)
}

/** 图片缺失时的 skip 提示语 */
export const SKIP_REASON =
  '演示凭证图片未放置：出于安全合规考虑仓库不携带银行流水图片，' +
  '请按 public/materials/bank-flow/README.md 的说明自行放置 6 张同名 JPG 后重跑。' +
  '（好案例：正常流水第一/二/三页.jpg；坏案例：反光流水第一/二/三页.jpg）'
