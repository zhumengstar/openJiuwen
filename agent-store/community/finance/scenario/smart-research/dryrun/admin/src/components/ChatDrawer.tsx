import { useState, useRef, useEffect } from 'react';
import { Drawer, Input, Button, Upload, message, Tag } from 'antd';
import { SendOutlined, LoadingOutlined, PaperClipOutlined } from '@ant-design/icons';
import { request } from '../services/request';
import { getSession, clearSession } from '../services/auth';
import type { AgentEntry } from '../types';

type Msg = { role: 'user' | 'assistant'; content: string; streaming?: boolean };

/**
 * 预置标准问题（按 agentId 映射）——测试场景从源头消除意图识别问题：
 * 预置问题本身含业务关键词 + 必要参数（如企业名），点选后只需点发送。
 * 未命中映射的 Agent 不显示预置区，用户自行输入。
 */
const PRESET_QUESTIONS: Record<string, string[]> = {
  // 本分支无预置问题映射的智能体（信贷报告等子智能体未随本分支发布）；
  // 新增时在此按 agentId 加映射即可，未命中的 Agent 不显示预置区。
};

/**
 * 对话测试抽屉 — 在 Agent 管理操作列点击打开。
 * 支持流式/同步对话 + 文件上传（上传后文件 ref 写入会话，对话时随消息发送）。
 *
 * 切换智能体时重置全部 state（msgs/sessionId/input/uploadedFile）：
 * 测试不同 Agent 应各自独立，不串历史对话。sessionId 清空后首条消息由后端建新会话。
 */
export default function ChatDrawer({ agent, open, onClose }: { agent: AgentEntry | null; open: boolean; onClose: () => void }) {
  const [input, setInput] = useState('');
  const [msgs, setMsgs] = useState<Msg[]>([]);
  const [sending, setSending] = useState(false);
  const [sessionId, setSessionId] = useState<string | undefined>();
  const [uploadedFile, setUploadedFile] = useState<string | undefined>();
  const abortRef = useRef<AbortController | null>(null);

  // 切换目标智能体（agentId 变化）或重新打开时，重置对话 state——避免上一个 Agent 的历史对话残留
  useEffect(() => {
    if (open) {
      setMsgs([]);
      setSessionId(undefined);
      setInput('');
      setUploadedFile(undefined);
      setSending(false);
      // 切换时若有进行中的请求，取消
      if (abortRef.current) { abortRef.current.abort(); abortRef.current = null; }
    }
  }, [open, agent?.agentId]);

  if (!agent) return null;

  const role = agent.role;
  const presetQuestions = PRESET_QUESTIONS[agent.agentId] || [];

  const onUpload = async (file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    message.loading({ content: '上传中…', key: 'upload', duration: 0 });
    try {
      const { data } = await request.post('/api/upload', fd, { params: { sessionId } });
      setSessionId(data.sessionId);
      setUploadedFile(file.name);
      message.success({ content: `已上传 ${file.name}`, key: 'upload' });
    } catch {
      message.error({ content: '上传失败', key: 'upload' });
    }
    return false; // 阻止 antd 自动上传
  };

  const onSend = async () => {
    const text = input.trim();
    if (!text) return;
    const userMsg: Msg = { role: 'user', content: text };
    const assistantMsg: Msg = { role: 'assistant', content: '', streaming: true };
    setMsgs((m) => [...m, userMsg, assistantMsg]);
    setInput('');
    setSending(true);

    const ctrl = new AbortController();
    abortRef.current = ctrl;
    try {
      const resp = await fetch('/api/chat/stream', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream',
          Authorization: 'Bearer ' + (getSession()?.token || ''),
        },
        // agentType 强制绑定被测 Agent：测试场景直接测指定智能体，不依赖意图识别命中
        // userId/role 由后端从 JWT 取（防伪造），前端不传
        body: JSON.stringify({ role, agentType: agent.agentId, sessionId, message: text }),
        signal: ctrl.signal,
      });
      if (resp.status === 401) {
        clearSession();
        if (!location.pathname.startsWith('/login')) window.location.href = '/login';
        throw new Error('未登录或会话已过期');
      }
      if (!resp.ok || !resp.body) throw new Error('SSE 不可用');
      const reader = resp.body.getReader();
      const decoder = new TextDecoder();
      let buf = '';
      let curEvent = 'message';  // 当前事件块类型（event: 行设置，data: 行消费）
      let done = false;
      while (!done) {
        const { done: readerDone, value } = await reader.read();
        if (readerDone) break;
        buf += decoder.decode(value, { stream: true });
        // SSE 以空行(\n\n)分块，块内 event:/data: 行
        let sep: number;
        while ((sep = buf.indexOf('\n\n')) !== -1) {
          const block = buf.slice(0, sep);
          buf = buf.slice(sep + 2);
          let eventType = 'message';
          const dataLines: string[] = [];
          for (const line of block.split('\n')) {
            if (line.startsWith('event:')) eventType = line.slice(6).trim();
            else if (line.startsWith('data:')) dataLines.push(line.slice(5));
          }
          if (!dataLines.length) continue;
          const dataStr = dataLines.join('\n').trim();
          let evt: any = {};
          try { evt = JSON.parse(dataStr); } catch { evt = { raw: dataStr }; }

          if (eventType === 'token') {
            // 文本 token（含可选 phase，测试抽屉不拆气泡，直接拼接）
            if (evt.text) {
              setMsgs((m) => { const n = [...m]; n[n.length - 1].content += evt.text; return [...n]; });
            }
            if (evt.sessionId) setSessionId(evt.sessionId);
          } else if (eventType === 'done') {
            // 流结束：停止 loading（done 的 data 是 {sessionId,endpoint}）
            if (evt.sessionId) setSessionId(evt.sessionId);
            setMsgs((m) => { const n = [...m]; n[n.length - 1].streaming = false; return [...n]; });
            done = true;
          } else if (eventType === 'error') {
            // 错误：显示后端返回的 message
            setMsgs((m) => { const n = [...m]; n[n.length - 1] = { role: 'assistant', content: evt.message || '流式错误', streaming: false }; return [...n]; });
            done = true;
          } else if (eventType === 'interaction_pending') {
            // HITL 中断：提示需确认
            setMsgs((m) => { const n = [...m]; n[n.length - 1] = { role: 'assistant', content: (m[m.length-1].content || '') + '\n[需确认]', streaming: false }; return [...n]; });
          } else if (eventType === 'message' && evt.text) {
            // 兜底：无 event 行的 data 直接当 token
            setMsgs((m) => { const n = [...m]; n[n.length - 1].content += evt.text; return [...n]; });
          }
        }
      }
      // 流读完兜底停 loading（若后端未发 done）
      setMsgs((m) => { const n = [...m]; if (n.length) n[n.length - 1].streaming = false; return [...n]; });
    } catch (e: any) {
      if (e.name !== 'AbortError') {
        // fallback 同步
        try {
          const { data } = await request.post('/api/chat', { role, agentType: agent.agentId, sessionId, message: text });
          setSessionId(data.sessionId);
          setMsgs((m) => { const n = [...m]; n[n.length - 1] = { role: 'assistant', content: data.message || '(空)', streaming: false }; return [...n]; });
        } catch {
          setMsgs((m) => { const n = [...m]; n[n.length - 1] = { role: 'assistant', content: '请求失败', streaming: false }; return [...n]; });
        }
      }
    } finally { setSending(false); abortRef.current = null; }
  };

  return (
    <Drawer
      title={<span>对话测试 — {agent.displayName || agent.agentId}</span>}
      open={open} onClose={onClose} width={560}
      extra={<Tag color="blue">{agent.role}</Tag>}
      styles={{ body: { display: 'flex', flexDirection: 'column', padding: 16, height: '100%', overflow: 'hidden' } }}
    >
      <div style={{ marginBottom: 8, fontSize: 12, color: 'var(--sem-text-secondary)' }}>
        端点 {agent.endpoint} {sessionId && <>· 会话 <code>{sessionId.slice(0, 16)}</code></>}
        {uploadedFile && <>· 文件 <Tag color="green" style={{ marginLeft: 4 }}>{uploadedFile}</Tag></>}
      </div>

      {/* 预置标准问题：点选填入输入框（不自动发），用户点发送即可——从源头避免意图识别/参数缺失问题 */}
      {presetQuestions.length > 0 && (
        <div style={{ marginBottom: 12 }}>
          <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 6 }}>预置测试问题</div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
            {presetQuestions.map((q) => (
              <Tag
                key={q}
                style={{ cursor: 'pointer', borderRadius: 12, margin: 0, background: 'var(--sem-primary-soft)', borderColor: 'rgba(23,107,117,0.4)', color: 'var(--sem-primary)' }}
                onClick={() => setInput(q)}
              >
                {q}
              </Tag>
            ))}
          </div>
        </div>
      )}

      <div style={{ flex: 1, minHeight: 0, overflow: 'auto', border: '1px solid var(--sem-divider)', borderRadius: 8, padding: 16, marginBottom: 12, background: 'var(--sem-band-bg)' }}>
        {msgs.length === 0 && <div style={{ color: 'var(--sem-text-tertiary)', textAlign: 'center', marginTop: 80 }}>输入消息测试，或先上传文件再对话</div>}
        {msgs.map((m, i) => (
          <div key={i} style={{ marginBottom: 12, textAlign: m.role === 'user' ? 'right' : 'left' }}>
            <div style={{
              display: 'inline-block', maxWidth: '85%', padding: '10px 14px', borderRadius: 10,
              background: m.role === 'user' ? 'var(--sem-primary-tint)' : '#fff', color: 'var(--sem-text-strong)',
              border: m.role === 'user' ? 'none' : '1px solid var(--sem-border)',
              whiteSpace: 'pre-wrap', textAlign: 'left', fontSize: 13,
            }}>
              {m.content}{m.streaming && <LoadingOutlined style={{ marginLeft: 4 }} />}
            </div>
          </div>
        ))}
      </div>

      <div style={{ display: 'flex', gap: 8, alignItems: 'flex-end' }}>
        <Upload beforeUpload={onUpload} showUploadList={false} accept=".pdf,.docx,.txt,.xlsx">
          <Button icon={<PaperClipOutlined />} title="上传文件（财报/招股书等）" />
        </Upload>
        <Input.TextArea
          value={input} onChange={(e) => setInput(e.target.value)}
          placeholder="输入测试消息… Enter 发送"
          autoSize={{ minRows: 1, maxRows: 4 }}
          style={{ flex: 1 }}
          onKeyDown={(e) => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); onSend(); } }}
        />
        <Button type="primary" icon={<SendOutlined />} onClick={onSend} loading={sending} />
      </div>
    </Drawer>
  );
}
