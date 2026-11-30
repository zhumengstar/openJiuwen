import { create } from 'zustand';
import { Portfolio } from '../services/portfolioService';
import { Transaction } from '../services/transactionService';
import { Valuation } from '../services/valuationService';
import { Reconciliation } from '../services/reconciliationService';
import { PensionPayment } from '../services/pensionPaymentService';

interface AppState {
  portfolios: Portfolio[];
  transactions: Transaction[];
  valuations: Valuation[];
  reconciliations: Reconciliation[];
  pensionPayments: PensionPayment[];
  
  setPortfolios: (portfolios: Portfolio[]) => void;
  setTransactions: (transactions: Transaction[]) => void;
  setValuations: (valuations: Valuation[]) => void;
  setReconciliations: (reconciliations: Reconciliation[]) => void;
  setPensionPayments: (payments: PensionPayment[]) => void;
  
  loading: boolean;
  setLoading: (loading: boolean) => void;
  
  error: string | null;
  setError: (error: string | null) => void;
}

export const useAppStore = create<AppState>((set) => ({
  portfolios: [],
  transactions: [],
  valuations: [],
  reconciliations: [],
  pensionPayments: [],
  
  setPortfolios: (portfolios) => set({ portfolios }),
  setTransactions: (transactions) => set({ transactions }),
  setValuations: (valuations) => set({ valuations }),
  setReconciliations: (reconciliations) => set({ reconciliations }),
  setPensionPayments: (pensionPayments) => set({ pensionPayments }),
  
  loading: false,
  setLoading: (loading) => set({ loading }),
  
  error: null,
  setError: (error) => set({ error }),
}));
