/**
 * 用户知识库 API 服务 — 对接 /api/user/knowledge-bases。
 */

import { request } from './request';
import { getSession } from './auth';

/** 用户知识库 */
export interface UserKb {
  id: string;
  name: string;
  docCount: number;
  externalKbId: string;
  status: string;
  description: string;
  createdAt: string;
}

/** 知识库中的文档 */
export interface KbDoc {
  docId: string;
  name: string;
  type: string;
  chunkCount: number;
  createdAt: string;
}

/** 上传结果 */
export interface UploadResult {
  ok: boolean;
  docId?: string;
  message?: string;
  error?: string;
}

/** 公司库候选项（对话栏选择器数据源，2026-10 公司库·会话级隔离） */
export interface KbCandidate {
  name: string;
  /** KB 路由名——发送时原样回传 selectedKbNames 数组元素：私有库 "user:库名"、平台库 "库名"（后端契约） */
  routingName: string;
  docCount: number;
  provider: string | null;
}

/** 候选集合：私有库为主 + 平台库少量（spec D3） */
export interface KbCandidates {
  private: KbCandidate[];
  platform: KbCandidate[];
}

/** 公司库候选（GET /api/user/knowledge-bases/candidates）。
 *  平台组只含 active+挂连接的库（后端过滤），私有组=当前用户 active 库。 */
export async function fetchKbCandidates(): Promise<KbCandidates> {
  try {
    const { data } = await request.get<KbCandidates>('/api/user/knowledge-bases/candidates');
    return {
      private: Array.isArray(data?.private) ? data.private : [],
      platform: Array.isArray(data?.platform) ? data.platform : [],
    };
  } catch {
    return { private: [], platform: [] };
  }
}

/** 获取当前用户的所有知识库 */
export async function fetchUserKbs(): Promise<UserKb[]> {
  try {
    const { data } = await request.get<UserKb[]>('/api/user/knowledge-bases');
    return Array.isArray(data) ? data : [];
  } catch {
    return [];
  }
}

/** 创建用户知识库 */
export async function createUserKb(name: string, description: string): Promise<UserKb | null> {
  try {
    const { data } = await request.post<UserKb>('/api/user/knowledge-bases', { name, description });
    return data;
  } catch {
    return null;
  }
}

/** 删除用户知识库 */
export async function deleteUserKb(id: string): Promise<boolean> {
  try {
    const { data } = await request.delete<{ ok: boolean }>(`/api/user/knowledge-bases/${id}`);
    return data?.ok === true;
  } catch {
    return false;
  }
}

/** 查询知识库中的文档列表 */
export async function fetchKbDocs(kbId: string): Promise<KbDoc[]> {
  try {
    const { data } = await request.get<KbDoc[]>(`/api/user/knowledge-bases/${kbId}/docs`);
    return Array.isArray(data) ? data : [];
  } catch {
    return [];
  }
}

/** 上传文档到知识库 */
export async function uploadToKb(
  kbId: string,
  file: File,
  onProgress?: (p: number) => void,
): Promise<UploadResult> {
  const fd = new FormData();
  fd.append('file', file);
  try {
    const { default: axios } = await import('axios');
    const token = getSession()?.token;
    const resp = await axios.post(`/api/user/knowledge-bases/${kbId}/upload`, fd, {
      timeout: 0,
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      onUploadProgress: (e: any) => {
        if (onProgress && e.total) onProgress(Math.round((e.loaded / e.total) * 100));
      },
    });
    return resp.data as UploadResult;
  } catch (e: any) {
    return { ok: false, error: e?.response?.data?.message || e.message || '上传失败' };
  }
}

/** 删除知识库中的文档 */
export async function deleteKbDoc(kbId: string, docId: string): Promise<boolean> {
  try {
    const { data } = await request.delete<{ ok: boolean }>(`/api/user/knowledge-bases/${kbId}/docs/${docId}`);
    return data?.ok === true;
  } catch {
    return false;
  }
}