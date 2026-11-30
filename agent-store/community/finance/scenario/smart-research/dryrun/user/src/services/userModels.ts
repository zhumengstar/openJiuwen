import { request } from './request';
import type { ApiFormat } from './userModelParams';

/**
 * 用户面「我的模型」API（M3 BYOK）——对接 /api/user/models。
 * 自建模型可编辑/删除/测试；平台共享模型（userSelectable）只读可选用。
 */

export interface UserModel {
  id: string;
  name: string;
  provider: string;
  model: string;
  apiBase: string;
  apiKeyMasked?: string | null;
  isDefault?: boolean;
  status?: string;
  own?: boolean;      // 自建
  shared?: boolean;   // 平台开放选用（只读）
  params?: string | null;   // 批2：采样/思考参数 JSON（LlmParams.toMap 结构）
}

/** 接口格式能力目录（批2 BYOK 表单：滑杆范围/思考区显隐/effort 档数据源）。 */
export async function fetchUserModelFormats(): Promise<ApiFormat[]> {
  try {
    const { data } = await request.get<ApiFormat[]>('/api/user/model-formats');
    return data || [];
  } catch {
    return [];
  }
}

export async function listUserModels(): Promise<UserModel[]> {
  const { data } = await request.get<UserModel[]>('/api/user/models');
  return data || [];
}

/** 写作链当前默认模型（路由表 writer 行；无绑定走平台默认行）——模型卡 placeholder 用。 */
export async function getDefaultWriterModel(): Promise<{ model: string; provider: string }> {
  const { data } = await request.get<{ model: string; provider: string }>('/api/user/models/default-writer');
  return data || { model: '', provider: '' };
}

export async function createUserModel(body: {
  name: string; provider: string; model: string; apiBase: string; apiKey: string; params?: string;
}): Promise<UserModel> {
  // 后端实体字段为 apiKeyEncrypted（AES 加密落库）；apiKey 字段名对用户更友好，此处转换
  const { data } = await request.post<UserModel>('/api/user/models',
    { ...body, apiKeyEncrypted: body.apiKey }, { timeout: 30000 });
  return data;
}

export async function updateUserModel(id: string, body: {
  name?: string; provider?: string; model?: string; apiBase?: string; apiKey?: string; params?: string;
}): Promise<UserModel> {
  const payload: Record<string, unknown> = { ...body };
  if (body.apiKey) payload.apiKeyEncrypted = body.apiKey;
  const { data } = await request.put<UserModel>(`/api/user/models/${encodeURIComponent(id)}`,
    payload, { timeout: 30000 });
  return data;
}

export async function deleteUserModel(id: string): Promise<boolean> {
  const r = await request.delete(`/api/user/models/${encodeURIComponent(id)}`);
  return !!r;
}

export async function testUserModel(id: string, prompt: string): Promise<{ ok: boolean; reply: string; message: string; payload?: any; warnings?: string[] }> {
  const { data } = await request.post<{ ok: boolean; reply: string; message: string; payload?: any; warnings?: string[] }>(
    `/api/user/models/${encodeURIComponent(id)}/test`, { prompt }, { timeout: 60000 });
  return data;
}
