import api from './api';

export interface Transaction {
  id: string;
  portfolio_id: string;
  type: 'buy' | 'sell' | 'deposit' | 'withdraw';
  asset_type: string;
  asset_code: string;
  asset_name: string;
  quantity: number;
  price: number;
  amount: number;
  transaction_date: string;
  settle_date: string;
  counterparty: string;
  status: 'pending' | 'completed' | 'cancelled';
  created_at: string;
}

export const transactionService = {
  getAll: async (params?: { portfolio_id?: string; status?: string }): Promise<Transaction[]> => {
    const response = await api.get('/api/transactions', { params });
    return response.data;
  },

  create: async (data: Omit<Transaction, 'id' | 'created_at'>): Promise<Transaction> => {
    const response = await api.post('/api/transactions', data);
    return response.data;
  },
};
