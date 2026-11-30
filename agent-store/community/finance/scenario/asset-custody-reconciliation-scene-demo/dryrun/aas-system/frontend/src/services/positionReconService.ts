import api from './api';

export interface PositionRow {
  recon_date: string;
  portfolio_name: string;
  account_no: string;
  account_display: string;
  currency: string;
  accounting_position: number;
  settlement_position: number;
  recon_result: string;
  diff: number;
  operator: string;
  biz_type: string;
  asset_type: string;
  domestic_flag: string;
  merge_annuity: string;
  portfolio_status: string;
  owner: string;
  username: string;
  timing: string;
}

export interface FilterOptions {
  asset_type: string[];
  portfolio_status: string[];
  biz_type: string[];
}

export interface PositionReconService {
  getPositions: (params?: {
    recon_date?: string;
    account_no?: string;
    portfolio_name?: string;
    recon_result?: string;
    asset_type?: string;
    biz_type?: string;
    domestic_flag?: string;
    merge_annuity?: string;
  }) => Promise<PositionRow[]>;
  getFilterOptions: () => Promise<FilterOptions>;
  exportPositions: (params?: {
    recon_date?: string;
    account_no?: string;
    portfolio_name?: string;
    recon_result?: string;
    asset_type?: string;
    biz_type?: string;
    domestic_flag?: string;
    merge_annuity?: string;
  }) => Promise<PositionRow[]>;
  getModuleInfo: () => Promise<{
    module: string;
    role: string;
    default_recon_date: string;
    account_separator: string;
    field: string;
    field_key: string;
  }>;
}

const positionReconService: PositionReconService = {
  getPositions: async (params) => {
    const response = await api.get('/api/v1/recon/positions', { params });
    return response.data;
  },

  getFilterOptions: async () => {
    const response = await api.get('/api/v1/recon/filter-options');
    return response.data;
  },

  exportPositions: async (params) => {
    const response = await api.get('/api/v1/recon/positions/export', { params });
    return response.data;
  },

  getModuleInfo: async () => {
    const response = await api.get('/api/v1/recon/module-info');
    return response.data;
  },
};

export default positionReconService;
