import api from './api';

export interface Valuation {
  id: string;
  portfolio_id: string;
  valuation_date: string;
  nav: number;
  total_assets: number;
  total_liabilities: number;
  unit_value: number;
  share_count: number;
  created_at: string;
}

export const valuationService = {
  getAll: async (params?: { portfolio_id?: string }): Promise<Valuation[]> => {
    const response = await api.get('/api/valuations', { params });
    return response.data;
  },

  getById: async (id: string): Promise<Valuation> => {
    const response = await api.get(`/api/valuations/${id}`);
    return response.data;
  },

  create: async (data: Omit<Valuation, 'id' | 'created_at'>): Promise<Valuation> => {
    const response = await api.post('/api/valuations', data);
    return response.data;
  },

  runDailyValuation: async (portfolioId?: string): Promise<{ message: string }> => {
    const response = await api.post('/api/run-daily-valuation', { portfolio_id: portfolioId });
    return response.data;
  },
};
