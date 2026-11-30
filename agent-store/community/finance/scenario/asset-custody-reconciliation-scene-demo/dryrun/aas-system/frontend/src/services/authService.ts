import axios from './api';

export interface User {
  id: string;
  username: string;
  real_name: string;
  role: string;
  email: string;
  phone: string;
  status: string;
  created_at: string;
  last_login?: string;
}

export interface LoginRequest {
  username: string;
  password: string;
}

export interface LoginResponse {
  access_token: string;
  token_type: string;
  user: User;
}

export interface UserCreateRequest {
  username: string;
  password: string;
  real_name: string;
  role: string;
  email: string;
  phone: string;
}

const authService = {
  // 用户登录
  login: async (data: LoginRequest): Promise<LoginResponse> => {
    const response = await axios.post('/api/auth/login', data);
    // 保存token到localStorage
    if (response.data.access_token) {
      localStorage.setItem('token', response.data.access_token);
      localStorage.setItem('user', JSON.stringify(response.data.user));
    }
    return response.data;
  },

  // 用户登出
  logout: async () => {
    await axios.post('/api/auth/logout');
    localStorage.removeItem('token');
    localStorage.removeItem('user');
  },

  // 获取当前用户
  getCurrentUser: async (): Promise<User> => {
    const response = await axios.get('/api/auth/me');
    return response.data;
  },

  // 获取用户列表
  getUsers: async (): Promise<User[]> => {
    const response = await axios.get('/api/users');
    return response.data;
  },

  // 创建用户
  createUser: async (data: UserCreateRequest): Promise<User> => {
    const response = await axios.post('/api/users', data);
    return response.data;
  },

  // 更新用户
  updateUser: async (id: string, data: Partial<UserCreateRequest>): Promise<User> => {
    const response = await axios.put(`/api/users/${id}`, data);
    return response.data;
  },

  // 删除用户
  deleteUser: async (id: string): Promise<void> => {
    await axios.delete(`/api/users/${id}`);
  },

  // 获取缓存的用户信息
  getCachedUser: (): User | null => {
    const userStr = localStorage.getItem('user');
    if (userStr) {
      return JSON.parse(userStr);
    }
    return null;
  },

  // 检查是否已登录
  isLoggedIn: (): boolean => {
    return !!localStorage.getItem('token');
  },

  // 获取token
  getToken: (): string | null => {
    return localStorage.getItem('token');
  }
};

export default authService;
