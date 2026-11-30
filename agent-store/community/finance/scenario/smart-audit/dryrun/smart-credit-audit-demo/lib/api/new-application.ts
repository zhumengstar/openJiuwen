/**
 * 新建申请相关 API
 */

interface NewApplicationData {
  applicantName: string
  idNumber: string
  phone: string
  loanType: string
  amount: number
  term: number
  monthlyIncome: number
  purpose: string
  employer: string
  creditAuthorizationChecked: boolean
}

interface SubmitApplicationResult {
  applicationNumber: string
  success: boolean
  message: string
}

/**
 * 提交新建申请
 */
export async function submitNewApplication(
  data: NewApplicationData
): Promise<SubmitApplicationResult> {
  // 演示环境：模拟提交流程
  // 生产环境：实际调用后端 API

  return new Promise((resolve) => {
    setTimeout(() => {
      // 生成申请编号（演示）
      const applicationNumber = `CR${Date.now().toString().slice(-10)}`

      resolve({
        applicationNumber,
        success: true,
        message: '申请提交成功',
      })
    }, 1000)
  })
}
