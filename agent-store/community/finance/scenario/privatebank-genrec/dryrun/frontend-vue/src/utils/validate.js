import { OCCUPATIONS } from '../constants/options'

// 文本必填：去除首尾空白后仍需非空
function requiredText(message) {
  return {
    required: true,
    validator: (rule, value, callback) => {
      if (typeof value === 'string' && value.trim()) return callback()
      callback(new Error(message))
    },
  }
}

// 数值必填且大于 0（0 / '' / null / NaN 均判为不合法）
function positiveNumber(message) {
  return {
    required: true,
    type: 'number',
    validator: (rule, value, callback) => {
      if (typeof value === 'number' && Number.isFinite(value) && value > 0) return callback()
      callback(new Error(message))
    },
  }
}

// 客户表单校验：name / occupation / annual_income 必填
export const customerRules = {
  name: [{ ...requiredText('请输入客户姓名'), trigger: 'blur' }],
  occupation: [{
    required: true,
    trigger: 'change',
    validator: (rule, value, callback) => {
      if (typeof value === 'string' && OCCUPATIONS.includes(value)) return callback()
      callback(new Error('请选择职业'))
    },
  }],
  annual_income: [{ ...positiveNumber('年收入需大于 0'), trigger: 'change' }],
}

// 产品表单校验：name / expected_return / min_amount / issuer_name 必填
// features 与 life_stage_tags 为非必填，不加规则
export const productRules = {
  name: [{ ...requiredText('请输入产品名称'), trigger: 'blur' }],
  expected_return: [{ ...requiredText('请输入预期收益'), trigger: 'blur' }],
  min_amount: [{ ...positiveNumber('起购金额需大于 0'), trigger: 'change' }],
  issuer_name: [{ ...requiredText('请输入发行机构'), trigger: 'blur' }],
}
