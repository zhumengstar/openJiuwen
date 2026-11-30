import api from './api';

export interface Portfolio {
  id: string;
  name: string;
  type: string;
  plan_id: string;
  trustee: string;
  manager: string;
  total_assets: number;
  currency: string;
  status: 'active' | 'inactive';
  created_at: string;
  updated_at: string;
}

export const portfolioService = {
  getAll: async (): Promise<Portfolio[]> => {
    const response = await api.get('/api/portfolios');
    return response.data;
  },

  getById: async (id: string): Promise<Portfolio> => {
    const response = await api.get(`/api/portfolios/${id}`);
    return response.data;
  },

  create: async (data: Omit<Portfolio, 'id' | 'created_at' | 'updated_at'>): Promise<Portfolio> => {
    const response = await api.post('/api/portfolios', data);
    return response.data;
  },

  update: async (id: string, data: Partial<Portfolio>): Promise<Portfolio> => {
    const response = await api.put(`/api/portfolios/${id}`, data);
    return response.data;
  },

  delete: async (id: string): Promise<void> => {
    await api.delete(`/api/portfolios/${id}`);
  },
};
