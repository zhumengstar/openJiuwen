/**
 * 文件上传 — POST /api/upload(multipart,file 字段 + sessionId)。
 * 后端存本地 uploads 目录,返回 {sessionId, ref, error},并写 session context(doc:ref)。
 * 后续 chatStream 用同 sessionId,lead-agent buildSendMessage 自动收集 uploadedDocuments 传子 Agent。
 *
 * sessionId 为空时后端建内存 session;前端应传当前 thread.id(= conversation sessionId)。
 */
import { getSession, clearSession } from './auth';

export interface UploadResult {
  sessionId?: string;
  ref?: string | null;
  error?: string | null;
}

export async function uploadFile(
  file: File,
  sessionId: string | null,
  onProgress?: (percent: number) => void,
): Promise<UploadResult> {
  const fd = new FormData();
  fd.append('file', file);
  if (sessionId) fd.append('sessionId', sessionId);
  try {
    // 不手动设 Content-Type(axios 自动加 boundary);timeout 0 无超时(大文件靠进度)
    // 带 JWT token（动态 import 裸 axios 不走共享 request 实例，手动注入 Authorization）
    const { default: axios } = await import('axios');
    const token = getSession()?.token;
    const resp = await axios.post('/api/upload', fd, {
      timeout: 0,
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      onUploadProgress: (e: any) => {
        if (onProgress && e.total) onProgress(Math.round((e.loaded / e.total) * 100));
      },
    });
    return resp.data as UploadResult;
  } catch (e: any) {
    if (e?.response?.status === 401) {
      clearSession();
      if (!location.hash.includes('/login')) location.hash = '#/login';
      return { error: '未登录或会话已过期' };
    }
    return { error: e?.response?.data?.message || e.message || '上传失败' };
  }
}
