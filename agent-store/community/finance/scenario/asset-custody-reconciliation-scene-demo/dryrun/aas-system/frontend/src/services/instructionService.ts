import axios from './api';

export interface Instruction {
  id: string;
  instruction_no: string;
  portfolio_id: string;
  type: string;
  direction: string;
  business_type: string; // 业务类型
  business_stage?: string; // 业务阶段
  status: string;
  submitter: string;
  
  // 证券/投资信息
  security_name?: string;
  security_code?: string;
  commission_fee?: number;
  confirm_shares?: number;
  confirm_amount?: number;
  security_date?: string;
  
  // 账户信息
  account_no?: string;
  account_name?: string;
  bank_name?: string;
  security_account?: string;
  
  // 其他信息
  amount?: number;
  reviewer?: string;
  execute_time?: string;
  remarks?: string;
  attachment?: string;
  
  created_at: string;
  updated_at: string;
}

export interface InstructionCreateRequest {
  portfolio_id: string;
  type: string;
  direction: string;
  business_type: string;
  business_stage?: string;
  security_name?: string;
  security_code?: string;
  commission_fee?: number;
  confirm_shares?: number;
  confirm_amount?: number;
  security_date?: string;
  account_no?: string;
  account_name?: string;
  bank_name?: string;
  security_account?: string;
  amount?: number;
  remarks?: string;
}

export interface InstructionStats {
  total: number;
  pending: number;
  pending_review: number;
  approved: number;
  executed: number;
  rejected: number;
  cancelled: number;
  total_amount: number;
  by_business_type: Record<string, number>;
}

// 业务类型映射
export const BUSINESS_TYPES = {
  'fund_subscribe': '基金与资管计划投资申购',
  'fund_redeem': '基金与资管计划投资赎回',
  'insurance_subscribe': '保险产品申购',
  'insurance_redeem': '保险产品赎回',
};

// 业务阶段映射
export const BUSINESS_STAGES = {
  'subscribe_confirm': '申购确认',
  'redeem_confirm': '赎回确认',
};

// 资金方向映射
export const DIRECTION_TYPES = {
  'in': '非出款',
  'out': '出款',
};

// 状态映射
export const STATUS_NAMES: Record<string, string> = {
  'pending': '待认领',
  'pending_submit': '待提交',
  'pending_review': '待审核',
  'approved': '已审核',
  'executed': '已执行',
  'rejected': '已拒绝',
  'cancelled': '已撤销',
};

// 状态颜色
export const STATUS_COLORS: Record<string, string> = {
  'pending': 'bg-yellow-100 text-yellow-800',
  'pending_submit': 'bg-orange-100 text-orange-800',
  'pending_review': 'bg-blue-100 text-blue-800',
  'approved': 'bg-green-100 text-green-800',
  'executed': 'bg-emerald-100 text-emerald-800',
  'rejected': 'bg-red-100 text-red-800',
  'cancelled': 'bg-gray-100 text-gray-800',
};

const instructionService = {
  // 获取指令列表
  getInstructions: async (params?: {
    portfolio_id?: string;
    type?: string;
    status?: string;
    business_type?: string;
    direction?: string;
    keyword?: string;
    start_date?: string;
    end_date?: string;
  }): Promise<Instruction[]> => {
    const response = await axios.get('/api/instructions', { params });
    return response.data;
  },

  // 获取我的指令
  getMyInstructions: async (params?: {
    status?: string;
    business_type?: string;
    direction?: string;
  }): Promise<Instruction[]> => {
    const response = await axios.get('/api/instructions/my', { params });
    return response.data;
  },

  // 获取待认领指令
  getPendingInstructions: async (params?: {
    business_type?: string;
    direction?: string;
  }): Promise<Instruction[]> => {
    const response = await axios.get('/api/instructions/pending', { params });
    return response.data;
  },

  // 获取指令详情
  getInstruction: async (id: string): Promise<Instruction> => {
    const response = await axios.get(`/api/instructions/${id}`);
    return response.data;
  },

  // 创建指令
  createInstruction: async (data: InstructionCreateRequest): Promise<Instruction> => {
    const response = await axios.post('/api/instructions', data);
    return response.data;
  },

  // 更新指令
  updateInstruction: async (id: string, data: Partial<InstructionCreateRequest>): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}`, data);
    return response.data;
  },

  // 修改指令状态
  updateStatus: async (id: string, status: string): Promise<Instruction> => {
    const response = await axios.patch(`/api/instructions/${id}/status`, { status });
    return response.data;
  },

  // 认领指令
  claimInstruction: async (id: string, handler: string): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/claim`, { handler });
    return response.data;
  },

  // 提交指令（待提交 -> 待审核）
  submitInstruction: async (id: string): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/submit`);
    return response.data;
  },

  // 审核指令
  approveInstruction: async (id: string, reviewer: string): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/approve`, { reviewer });
    return response.data;
  },

  // 拒绝指令
  rejectInstruction: async (id: string, reviewer: string, reason?: string): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/reject`, { reviewer, reason });
    return response.data;
  },

  // 执行指令
  executeInstruction: async (id: string): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/execute`);
    return response.data;
  },

  // 撤销指令
  cancelInstruction: async (id: string): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/cancel`);
    return response.data;
  },

  // 填写指令数据（份额、金额、手续费等）
  fillInstruction: async (id: string, data: Record<string, any>): Promise<Instruction> => {
    const response = await axios.put(`/api/instructions/${id}/fill`, data);
    return response.data;
  },

  // 一键完成（认领 + 填写数据 + 提交审核）
  autoCompleteInstruction: async (id: string): Promise<Instruction> => {
    const response = await axios.post(`/api/instructions/${id}/auto-complete`, {
      confirm_shares: null,
      confirm_amount: null,
      commission_fee: null,
    });
    return response.data;
  },

  // 获取指令统计
  getStats: async (): Promise<InstructionStats> => {
    const response = await axios.get('/api/instructions/stats/summary');
    return response.data;
  },

  // 上传附件
  uploadAttachment: async (id: string, file: File): Promise<Instruction> => {
    const formData = new FormData();
    formData.append('file', file);
    const response = await axios.post(`/api/instructions/${id}/attachment`, formData, {
      headers: { 'Content-Type': 'multipart/form-data' },
    });
    return response.data;
  },

  // 获取附件下载URL
  getAttachmentUrl: (id: string): string => {
    return `${axios.defaults.baseURL}/api/instructions/${id}/attachment`;
  },

  // 工具方法
  getBusinessTypeName: (type: string): string => {
    return BUSINESS_TYPES[type as keyof typeof BUSINESS_TYPES] || type;
  },

  getBusinessStageName: (stage: string): string => {
    return BUSINESS_STAGES[stage as keyof typeof BUSINESS_STAGES] || stage;
  },

  getDirectionName: (direction: string): string => {
    return DIRECTION_TYPES[direction as keyof typeof DIRECTION_TYPES] || direction;
  },

  getStatusName: (status: string): string => {
    return STATUS_NAMES[status] || status;
  },

  getStatusColor: (status: string): string => {
    return STATUS_COLORS[status] || 'bg-gray-100 text-gray-800';
  },
};

export default instructionService;
