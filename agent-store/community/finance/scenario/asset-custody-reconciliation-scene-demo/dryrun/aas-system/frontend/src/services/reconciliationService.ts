import api from './api';

export interface Reconciliation {
  id: string;
  portfolio_id: string;
  reconcile_date: string;
  type: 'daily' | 'monthly';
  status: 'matched' | 'difference';
  differences: Array<{
    field: string;
    manager_value: any;
    custodian_value: any;
  }>;
  manager_data: Record<string, any>;
  custodian_data: Record<string, any>;
  created_at: string;
}

export const reconciliationService = {
  getAll: async (params?: { portfolio_id?: string; status?: string }): Promise<Reconciliation[]> => {
    const response = await api.get('/api/reconciliations', { params });
    return response.data;
  },

  getById: async (id: string): Promise<Reconciliation> => {
    const response = await api.get(`/api/reconciliations/${id}`);
    return response.data;
  },

  create: async (data: Omit<Reconciliation, 'id' | 'created_at'>): Promise<Reconciliation> => {
    const response = await api.post('/api/reconciliations', data);
    return response.data;
  },

  runReconciliation: async (portfolioId?: string): Promise<{ message: string }> => {
    const response = await api.post('/api/run-reconciliation', { portfolio_id: portfolioId });
    return response.data;
  },
};
