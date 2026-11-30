import api from './api';

export interface PensionPayment {
  id: string;
  plan_id: string;
  participant_id: string;
  participant_name: string;
  type: 'retirement' | 'disability' | 'death' | 'other';
  amount: number;
  payment_date: string;
  status: 'pending' | 'approved' | 'paid' | 'rejected';
  created_at: string;
}

export const pensionPaymentService = {
  getAll: async (params?: { status?: string }): Promise<PensionPayment[]> => {
    const response = await api.get('/api/pension-payments', { params });
    return response.data;
  },

  getById: async (id: string): Promise<PensionPayment> => {
    const response = await api.get(`/api/pension-payments/${id}`);
    return response.data;
  },

  create: async (data: Omit<PensionPayment, 'id' | 'created_at'>): Promise<PensionPayment> => {
    const response = await api.post('/api/pension-payments', data);
    return response.data;
  },

  update: async (id: string, data: Partial<PensionPayment>): Promise<PensionPayment> => {
    const response = await api.put(`/api/pension-payments/${id}`, data);
    return response.data;
  },

  approve: async (id: string): Promise<PensionPayment> => {
    const response = await api.post(`/api/pension-payments/${id}/approve`);
    return response.data;
  },

  reject: async (id: string): Promise<PensionPayment> => {
    const response = await api.post(`/api/pension-payments/${id}/reject`);
    return response.data;
  },
};
