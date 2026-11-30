import * as cheerio from 'cheerio'
import * as fs from 'fs'
import * as path from 'path'

interface FieldData {
  value: string
  bbox: [number, number, number, number]
  page: number
}

interface BankFlowData {
  imageDimensions: {
    width: number
    height: number
  }
  fieldsById: Record<string, FieldData[]>  // 改为数组，因为同一个ID可能在多个页面出现
  documentInfo: Record<string, string>
  transactionPeriod: Record<string, string>
  transactions: Array<Record<string, string>>
}

/**
 * 从元素的父级div中获取页码
 * HTML结构：<div class="document" data-page="1">
 */
function getPageNumber($: cheerio.CheerioAPI, element: cheerio.Element): number {
  // 向上遍历找到最近的 data-page 属性
  let current = $(element).parent()
  while (current.length > 0) {
    const pageAttr = current.attr('data-page')
    if (pageAttr) {
      return parseInt(pageAttr)
    }
    current = current.parent()
  }
  return 1 // 默认第1页
}

/**
 * 解析bbox字符串
 * 处理可能的嵌套数组情况
 */
function parseBbox(bboxStr: string): [number, number, number, number] {
  const bboxArray = JSON.parse(bboxStr)
  // 如果bbox是数组的数组，取第一个
  if (Array.isArray(bboxArray[0])) {
    return bboxArray[0] as [number, number, number, number]
  }
  return bboxArray as [number, number, number, number]
}

/**
 * 解析id属性
 * 处理可能的数组情况（如 "[21, 22]"）
 */
function parseIds(idAttr: string): string[] {
  if (idAttr.startsWith('[')) {
    return JSON.parse(idAttr)
  }
  return [idAttr]
}

async function extractBankFlowData(): Promise<BankFlowData> {
  const htmlPath = path.join(
    process.cwd(),
    'docs/展示材料/材料审核/流水/反光流水badcase/反光流水解析内容（包括源文件图片坐标）.html'
  )

  console.log(`📖 读取HTML文件: ${htmlPath}`)
  const html = fs.readFileSync(htmlPath, 'utf-8')
  const $ = cheerio.load(html)

  const fieldsById: Record<string, FieldData[]> = {}
  const documentInfo: Record<string, string> = {}
  const transactionPeriod: Record<string, string> = {}
  const transactions: Array<Record<string, string>> = []

  // 提取所有带id和bbox的元素
  let totalElements = 0
  let pageCountsDebug: Record<number, number> = {}

  $('[id][data-bbox]').each((_, element) => {
    const idAttr = $(element).attr('id')
    if (!idAttr) return

    totalElements++

    // 解析可能的多个id
    const ids = parseIds(idAttr)

    const bboxStr = $(element).attr('data-bbox')!
    const bbox = parseBbox(bboxStr)

    // 获取文本内容（移除换行符）
    const value = $(element).text().replace(/<br>/g, ' ').trim()

    // 从父级div获取页码
    const page = getPageNumber($, element)
    pageCountsDebug[page] = (pageCountsDebug[page] || 0) + 1

    // 为每个id创建或追加记录（支持同一ID在多个页面出现）
    ids.forEach((id: string) => {
      if (!fieldsById[id]) {
        fieldsById[id] = []
      }
      fieldsById[id].push({ value, bbox, page })
    })
  })

  console.log(`   - HTML元素总数: ${totalElements}`)
  console.log(`   - 按页面分布: ${JSON.stringify(pageCountsDebug)}`)

  // 提取文档信息（前4个元素，取第一个页面的数据）
  if (fieldsById['1'] && fieldsById['1'][0]) documentInfo['编号'] = fieldsById['1'][0].value.replace('编号: ', '')
  if (fieldsById['2'] && fieldsById['2'][0]) documentInfo['标题'] = fieldsById['2'][0].value
  if (fieldsById['3'] && fieldsById['3'][0]) {
    const certInfo = fieldsById['3'][0].value
    const nameMatch = certInfo.match(/客户甲/)
    const idMatch = certInfo.match(/000000********0000/)
    const accountMatch = certInfo.match(/00000000****0000000/)
    if (nameMatch) documentInfo['姓名'] = '客户甲'
    if (idMatch) documentInfo['证件号码'] = '000000********0000'
    if (accountMatch) documentInfo['银行账号'] = '00000000****0000000'
  }
  if (fieldsById['4'] && fieldsById['4'][0]) documentInfo['币种'] = fieldsById['4'][0].value

  // 提取交易时间段
  if (fieldsById['5'] && fieldsById['5'][0]) {
    const periodText = fieldsById['5'][0].value
    const match = periodText.match(/(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}) 至 (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})/)
    if (match) {
      transactionPeriod['开始时间'] = match[1]
      transactionPeriod['结束时间'] = match[2]
    }
  }

  // 提取交易记录
  // 从id=15开始，每个交易记录包含8个字段（或更多因为有合并单元格）
  // 收/支(15), 交易对方(16), 商品说明(17), 收/付款方式(18), 金额(19),
  // 交易订单号(20), 商家订单号(21,22), 交易时间(21,23)

  const transactionIds = Object.keys(fieldsById)
    .map(id => parseInt(id))
    .filter(id => !isNaN(id) && id >= 15)
    .sort((a, b) => a - b)

  // 简化处理：直接提取所有交易相关字段
  // 从表格行结构推断交易记录
  let currentTransaction: Record<string, string> = {}
  let transactionFieldCount = 0

  for (const id of transactionIds) {
    const field = fieldsById[id.toString()]
    if (!field) continue

    // 根据字段位置判断是哪一列
    // 这是简化处理，实际应该根据HTML结构判断
    if (transactionFieldCount === 0) {
      currentTransaction['收支类型'] = field.value
    } else if (transactionFieldCount === 1) {
      currentTransaction['交易对方'] = field.value
    } else if (transactionFieldCount === 2) {
      currentTransaction['商品说明'] = field.value
    } else if (transactionFieldCount === 3) {
      currentTransaction['收付款方式'] = field.value
    } else if (transactionFieldCount === 4) {
      currentTransaction['金额'] = field.value
    } else if (transactionFieldCount === 5) {
      currentTransaction['交易订单号'] = field.value
    } else if (transactionFieldCount === 6) {
      currentTransaction['商家订单号'] = field.value
    } else if (transactionFieldCount === 7) {
      currentTransaction['交易时间'] = field.value
      // 一条记录完成
      transactions.push(currentTransaction)
      currentTransaction = {}
      transactionFieldCount = -1
    }

    transactionFieldCount++
  }

  console.log(`✅ 提取完成！`)
  console.log(`   - 字段总数: ${Object.keys(fieldsById).length}`)
  console.log(`   - 文档信息: ${Object.keys(documentInfo).length} 项`)
  console.log(`   - 交易记录: ${transactions.length} 条`)

  return {
    imageDimensions: {
      width: 1280,
      height: 1720  // 单页高度
    },
    fieldsById,
    documentInfo,
    transactionPeriod,
    transactions
  }
}

async function main() {
  try {
    console.log('🚀 开始提取银行流水数据...\n')

    const data = await extractBankFlowData()

    // 确保data目录存在
    const outputDir = path.join(process.cwd(), 'data')
    if (!fs.existsSync(outputDir)) {
      fs.mkdirSync(outputDir, { recursive: true })
      console.log(`📁 创建目录: ${outputDir}`)
    }

    // 写入JSON文件
    const outputPath = path.join(outputDir, 'bank-flow-parsed.json')
    fs.writeFileSync(outputPath, JSON.stringify(data, null, 2), 'utf-8')

    console.log(`\n✅ 数据提取完成！`)
    console.log(`📄 文件已保存至: ${outputPath}`)
    console.log(`\n📊 数据统计:`)
    console.log(`   - 字段总数: ${Object.keys(data.fieldsById).length}`)
    console.log(`   - 文档信息: ${JSON.stringify(data.documentInfo, null, 2)}`)
    console.log(`   - 交易时间段: ${JSON.stringify(data.transactionPeriod, null, 2)}`)
    console.log(`   - 交易记录: ${data.transactions.length} 条`)

    // 显示前3条交易记录作为示例
    if (data.transactions.length > 0) {
      console.log(`\n📝 示例交易记录（前3条）:`)
      data.transactions.slice(0, 3).forEach((tx, idx) => {
        console.log(`   ${idx + 1}. ${JSON.stringify(tx)}`)
      })
    }

    // 显示页码分布统计
    const pageStats: Record<number, number> = {}
    const totalInstances = Object.values(data.fieldsById).reduce((sum, instances) => sum + instances.length, 0)

    Object.values(data.fieldsById).forEach(instances => {
      instances.forEach(field => {
        pageStats[field.page] = (pageStats[field.page] || 0) + 1
      })
    })

    console.log(`\n📑 字段实例分布:`)
    console.log(`   - 唯一字段ID: ${Object.keys(data.fieldsById).length}`)
    console.log(`   - 总字段实例: ${totalInstances}`)
    Object.entries(pageStats).forEach(([page, count]) => {
      console.log(`   - 第 ${page} 页: ${count} 个字段`)
    })

  } catch (error) {
    console.error('❌ 提取失败:', error)
    process.exit(1)
  }
}

main()
