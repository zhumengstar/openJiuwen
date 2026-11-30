/**
 * 银行流水HTML解析工具
 *
 * 用于解析包含OCR结果的HTML文档，提取结构化数据
 * 支持多页文档，识别表头、表格行和页面头部信息
 */

/**
 * 解析后的字段数据
 */
export interface ParsedField {
  /** 字段ID，从 id="[21, 22]" 格式中提取第一个数字 "21" */
  id: string
  /** 显示文本，<br> 标签转换为 \n */
  value: string
  /** 边界框坐标 [x1, y1, x2, y2] */
  bbox: number[]
  /** 所属页码 */
  page: number
}

/**
 * 解析后的页面数据
 */
export interface ParsedPage {
  /** 页码 */
  pageNumber: number
  /** 页面头部字段（标题、说明等） */
  header: ParsedField[]
  /** 表格列标题 */
  tableHeaders: ParsedField[]
  /** 表格数据行，每行包含多个字段 */
  tableRows: ParsedField[][]
}

/**
 * 从元素中提取字段ID
 * 处理 id="[21, 22]" 格式，提取第一个数字
 */
function extractFieldId(element: Element): string {
  const id = element.getAttribute('id') || ''
  const match = id.match(/\d+/)
  return match ? match[0] : id
}

/**
 * 从元素中提取边界框坐标
 * 处理 data-bbox="[[x1,y1],[x2,y2]]" 格式
 */
function extractBbox(element: Element): number[] {
  const bboxAttr = element.getAttribute('data-bbox')
  if (!bboxAttr) return [0, 0, 0, 0]

  try {
    const parsed = JSON.parse(bboxAttr)
    // 如果是 [[x1,y1],[x2,y2]] 格式，展平为 [x1,y1,x2,y2]
    if (Array.isArray(parsed) && Array.isArray(parsed[0])) {
      return [...parsed[0], ...parsed[1]]
    }
    // 如果已经是 [x1,y1,x2,y2] 格式
    return parsed
  } catch {
    return [0, 0, 0, 0]
  }
}

/**
 * 从元素中提取文本值
 * 将 <br> 标签转换为换行符 \n
 */
function extractValue(element: Element): string {
  // 使用 innerHTML 以保留 <br> 标签
  let html = element.innerHTML

  // 替换 <br> 标签为换行符（支持自闭合和非自闭合格式）
  html = html.replace(/<br\s*\/?>/gi, '\n')

  // 移除其他HTML标签
  const tempDiv = document.createElement('div')
  tempDiv.innerHTML = html

  return tempDiv.textContent || ''
}

/**
 * 从元素创建 ParsedField 对象
 */
function createParsedField(element: Element, pageNumber: number): ParsedField {
  return {
    id: extractFieldId(element),
    value: extractValue(element),
    bbox: extractBbox(element),
    page: pageNumber
  }
}

/**
 * 解析银行流水HTML文档
 *
 * @param htmlString - HTML文档字符串
 * @returns 解析后的页面数组
 *
 * @example
 * ```typescript
 * const html = `
 *   <div data-page="1">
 *     <div class="header">
 *       <h2 id="1" data-bbox="[[10,20],[100,40]]">银行流水</h2>
 *     </div>
 *     <table>
 *       <thead>
 *         <tr>
 *           <th id="10" data-bbox="[[10,50],[50,70]]">日期</th>
 *           <th id="11" data-bbox="[[60,50],[100,70]]">金额</th>
 *         </tr>
 *       </thead>
 *       <tbody>
 *         <tr>
 *           <td id="20" data-bbox="[[10,80],[50,100]]">2024-01-01</td>
 *           <td id="21" data-bbox="[[60,80],[100,100]]">1000</td>
 *         </tr>
 *       </tbody>
 *     </table>
 *   </div>
 * `
 *
 * const pages = parseBankFlowHtml(html)
 * console.log(pages[0].pageNumber) // 1
 * console.log(pages[0].header[0].value) // "银行流水"
 * console.log(pages[0].tableHeaders[0].value) // "日期"
 * console.log(pages[0].tableRows[0][0].value) // "2024-01-01"
 * ```
 */
export function parseBankFlowHtml(htmlString: string): ParsedPage[] {
  // 使用 DOMParser 解析HTML
  const parser = new DOMParser()
  const doc = parser.parseFromString(htmlString, 'text/html')

  // 查找所有带 data-page 属性的页面容器
  const pageElements = doc.querySelectorAll('div[data-page]')

  const pages: ParsedPage[] = []

  pageElements.forEach((pageElement) => {
    // 提取页码
    const pageNumber = parseInt(pageElement.getAttribute('data-page') || '0', 10)

    // 提取页面头部信息
    const header: ParsedField[] = []
    const headerContainer = pageElement.querySelector('.header, div.header')
    if (headerContainer) {
      // 提取 p, h1, h2, h3 等标题元素
      const headerElements = headerContainer.querySelectorAll('p, h1, h2, h3, h4, h5, h6')
      headerElements.forEach((element) => {
        header.push(createParsedField(element, pageNumber))
      })
    }

    // 提取表格列标题
    // HTML结构：<table><tr><th>...</th></tr><tr><td>...</td></tr></table>
    // 前两行是表头，之后是数据行
    const tableHeaders: ParsedField[] = []
    const tableElement = pageElement.querySelector('table')

    if (tableElement) {
      const allRows = tableElement.querySelectorAll('tr')

      // 第二行（索引1）包含实际的列标题
      if (allRows.length > 1) {
        const headerRow = allRows[1]
        const thElements = headerRow.querySelectorAll('th')
        thElements.forEach((th) => {
          tableHeaders.push(createParsedField(th, pageNumber))
        })
      }
    }

    // 提取表格数据行（从第3行开始，跳过前两行表头）
    const tableRows: ParsedField[][] = []

    if (tableElement) {
      const allRows = tableElement.querySelectorAll('tr')

      // 从第3行（索引2）开始提取数据行
      for (let i = 2; i < allRows.length; i++) {
        const tr = allRows[i]

        // 跳过包含 th 的行（子表头）
        if (tr.querySelector('th')) continue

        const row: ParsedField[] = []
        const tdElements = tr.querySelectorAll('td')

        tdElements.forEach((td) => {
          row.push(createParsedField(td, pageNumber))
        })

        // 只添加非空行
        if (row.length > 0) {
          tableRows.push(row)
        }
      }
    }

    // 添加解析后的页面
    pages.push({
      pageNumber,
      header,
      tableHeaders,
      tableRows
    })
  })

  return pages
}
