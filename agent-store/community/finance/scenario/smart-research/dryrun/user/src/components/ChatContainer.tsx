import { useState, useRef, useEffect, useMemo } from 'react';
import { Input, Button, Upload, Tag, Progress } from 'antd';
import { SendOutlined, PaperClipOutlined, CloseOutlined, LoadingOutlined } from '@ant-design/icons';
import type { Message } from '../types';
import QuickActionsRow from './QuickActions';
import { stableMessageKeys } from './chatMessageKeys';

/** 已上传文件 */
interface UploadedFile { name: string; ref: string; }
/** 上传中文件 */
interface UploadingFile { name: string; percent: number; }

/**
 * 聊天容器 — 框架提供，碎片可直接用。
 *
 * 内部处理：消息列表 + 自动滚底 + 输入框（TextArea + 发送按钮 + 上传按钮 + Enter 发送）
 *         + 上传进度显示 + 流式指示。
 *
 * 碎片通过 renderMessage 控制气泡渲染，通过 renderInputExtra 注入输入框旁的额外控件。
 */
export interface ChatContainerProps {
  /** 要展示的消息列表（碎片过滤后传入） */
  messages: Message[];
  /** 发送消息回调 */
  onSend: (text: string) => void;
  /** 是否正在流式接收 */
  isStreaming: boolean;
  /** 停止当前流式响应 */
  onStop?: () => void;
  /** 上传文件（框架提供，碎片透传）。onProgress=真实上传百分比（2026-10 公司库📎入库：
   *  MinerU/FastGPT 解析耗时长，无进度的 0% 假条体验差；可选参数，旧签名调用方不受影响） */
  onUpload?: (file: File, onProgress?: (p: number) => void) => Promise<void>;

  /** 自定义消息气泡渲染（碎片提供） */
  renderMessage: (msg: Message) => React.ReactNode;
  /** 输入框旁的额外按钮/控件（碎片可选注入） */
  renderInputExtra?: () => React.ReactNode;
  /** 输入框上方的行（可选注入；参考平台「快捷操作：」chips 同位——常驻入口长在
   *  对话框里而非视图角落。2026-10-13 P0a 质检入口从右栏标题条挪入走此插槽；同日闲时联想
   *  spec §2.4 扩展 ctx：hasDraft=输入框有无草稿、appendDraft=追加预填（已有草稿换行追加不覆盖），
   *  空输入直发/有草稿追加的分流由挂载方决定——旧调用方不读 ctx 零破坏）。 */
  renderAboveInput?: (ctx: { hasDraft: boolean; appendDraft: (t: string) => void }) => React.ReactNode;
  /** 外部预填请求（W1.5-FixD 扩搜按钮：点击只填输入框不执行，DeepAgent 对话为唯一处理入口。
   *  2026-09-27 扩展正文选段引用同通道。ts 变化即触发填入；null=无请求。
   *  已有草稿不覆盖——换行追加（连续选段可叠加多条引用）；空输入框直接填入。 */
  prefillRequest?: { text: string; ts: number } | null;
  /** 强制滚底信号（递增触发）——dialogue 回复完后过几秒把进度气泡拉回视野 */
  scrollTick?: number;

  /** 标题栏文本（可选，如"对话"） */
  title?: string;
  /** 标题栏右侧额外内容 */
  headerExtra?: React.ReactNode;

  /** 输入框占位文本 */
  placeholder?: string;
  /** 无消息时占位文本 */
  emptyText?: string;
  /** 正文动线按钮过滤谓词（逐 action id；spec《接下来行合并》v3 §2.7 收敛）——写作视图传
   *  STATEFUL_QUICK_ACTION_IDS 白名单取反，把状态级按钮收敛进「接下来」行；组内 actions
   *  全部被滤 → 整组不渲染。不传=现行为（AgentChatView 通用页零波及，删过滤表即回滚）。 */
  quickActionFilter?: (id: string) => boolean;
}

export default function ChatContainer({
  messages,
  onSend,
  isStreaming,
  onStop,
  onUpload,
  renderMessage,
  renderInputExtra,
  renderAboveInput,
  prefillRequest,
  scrollTick,
  title,
  headerExtra,
  placeholder = '输入消息… Enter 发送，Shift+Enter 换行',
  emptyText = '发送消息开始对话',
  quickActionFilter,
}: ChatContainerProps) {
  const [input, setInput] = useState('');
  const inputRef = useRef<any>(null);
  const [uploadedFiles, setUploadedFiles] = useState<UploadedFile[]>([]);
  const [uploadingFiles, setUploadingFiles] = useState<UploadingFile[]>([]);
  const scrollRef = useRef<HTMLDivElement>(null);
  const userScrolledUpRef = useRef(false);

  // 自动滚底：仅当用户在底部（或接近底部）时滚动，否则不抢滚动
  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    if (!userScrolledUpRef.current) {
      el.scrollTop = el.scrollHeight;
    }
  }, [messages]);

  // scrollTick 递增→强制滚底（dialogue 回复完后把进度气泡拉回视野）
  useEffect(() => {
    if (scrollTick === undefined || scrollTick === 0) return;
    const el = scrollRef.current;
    if (!el) return;
    userScrolledUpRef.current = false;  // 重置，让后续自动滚底也生效
    el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' });
  }, [scrollTick]);

  // 外部预填（扩搜按钮/正文选段引用）：把文本填入输入框，发送权留给用户（不自动发送）。
  // 已有草稿换行追加不覆盖；焦点落输入框末尾，用户接着补修改要求即可。
  useEffect(() => {
    if (prefillRequest && prefillRequest.text) {
      setInput((prev) => (prev.trim() ? `${prev.replace(/\s+$/, '')}\n${prefillRequest.text}` : prefillRequest.text));
      // any：antd TextAreaRef 结构型引用，仅用 focus({ cursor }) 一个成员
      const ta = inputRef.current as any;
      ta?.focus?.({ cursor: 'end' });
    }
  }, [prefillRequest?.ts]); // eslint-disable-line react-hooks/exhaustive-deps

  const handleScroll = () => {
    const el = scrollRef.current;
    if (!el) return;
    // 距底部 > 80px 视为用户主动上滚，停止自动追底
    userScrolledUpRef.current = (el.scrollHeight - el.scrollTop - el.clientHeight) > 80;
  };

  /** 发送（写作中也可发——发新消息会中断当前 hold 流、开新轮次，编排器继续后台跑） */
  const handleSend = () => {
    const text = input.trim();
    if (!text) return;
    setInput('');
    setUploadedFiles([]);
    onSend(text);
  };

  /** 上传 */
  const handleUpload = async (file: File) => {
    if (!onUpload) return;
    setUploadingFiles((u) => [...u, { name: file.name, percent: 0 }]);
    try {
      // onProgress：把上传方（会话附件/公司库📎入库）的真实百分比写回本组件进度条
      await onUpload(file, (p) => setUploadingFiles((u) => u.map((it) => it.name === file.name ? { ...it, percent: p } : it)));
      setUploadedFiles((f) => [...f, { name: file.name, ref: file.name }]);
    } catch {
      // upload failed — handled by caller
    } finally {
      setUploadingFiles((u) => u.filter((it) => it.name !== file.name));
    }
  };

  // 消息稳定 key（2026-10-13 报障修复：收起的对话/思考气泡点不开）。
  // 此前用数组下标当 key，而 refreshThread 会把 thread.messages 整表换成 DB 版
  // （loadThreadMessages），DB 版比本地少若干条非持久化消息（thinking 不落库）→ 下标 i 指向的
  // 消息变了 → 挂在组件实例上的本地展开态被重置/错位。键的取法与理由见 chatMessageKeys.ts。
  const msgKeys = useMemo(() => stableMessageKeys(messages), [messages]);

  // 插槽 ctx（闲时联想 spec §2.4）：hasDraft=输入框有无草稿；appendDraft=追加预填——
  // 已有草稿换行追加不覆盖、空输入直接填入（与 prefillRequest 追加同款惯用法，复用选段叠加语义）。
  const hasDraft = input.trim().length > 0;
  const appendDraft = (t: string) => {
    setInput((prev) => (prev.trim() ? `${prev.replace(/\s+$/, '')}\n${t}` : t));
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%', minWidth: 0 }}>
      {/* 标题栏（可选） */}
      {title && (
        <div style={{
          height: 64, boxSizing: 'border-box', padding: '0 16px',
          borderBottom: '1px solid var(--sem-divider)',
          display: 'flex', alignItems: 'center', justifyContent: 'space-between',
          flexShrink: 0,
        }}>
          <span style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)' }}>{title}</span>
          {headerExtra}
        </div>
      )}
      {/* 消息列表 */}
      <div ref={scrollRef} onScroll={handleScroll} style={{ flex: 1, overflow: 'auto', padding: '16px 16px' }}>
        {messages.length === 0 ? (
          <div style={{ color: 'var(--sem-text-tertiary)', textAlign: 'center', marginTop: 60 }}>{emptyText}</div>
        ) : (
          messages.map((m, i) => (
            <div key={msgKeys[i]}>
              {renderMessage(m)}
              {/* 动线按钮组（quick_actions 事件挂到 assistant 气泡下，本组件内发送/预填零转接）。
                  quickActionFilter（v3 §2.7）：逐 action id 过滤，滤后空组整组不渲染。 */}
              {m.role === 'assistant' && (m.quickActions || []).map((g) => {
                const acts = quickActionFilter ? g.actions.filter((a) => quickActionFilter(a.id)) : g.actions;
                if (acts.length === 0) return null;
                return (
                  <QuickActionsRow key={g.anchor} group={acts === g.actions ? g : { ...g, actions: acts }}
                    onSend={onSend} onDraft={setInput} />
                );
              })}
            </div>
          ))
        )}
      </div>

      {/* 输入区 */}
      <div style={{ flexShrink: 0, borderTop: '1px solid var(--sem-divider)', padding: '10px 12px 14px', background: '#fff' }}>
        {/* 输入框上方的行（快捷操作行常驻 + 闲时联想行轮次性，同插槽堆叠；ctx 供点击分流） */}
        {renderAboveInput?.({ hasDraft, appendDraft })}
        {/* 已上传文件标签 + 上传进度 */}
        {(uploadedFiles.length > 0 || uploadingFiles.length > 0) && (
          <div style={{ marginBottom: 6, display: 'flex', flexWrap: 'wrap', gap: 4 }}>
            {uploadedFiles.map((f) => (
              <Tag key={f.ref} color="green" closable closeIcon={<CloseOutlined />}
                onClose={() => setUploadedFiles((x) => x.filter((x) => x.ref !== f.ref))}>
                <PaperClipOutlined /> {f.name}
              </Tag>
            ))}
            {uploadingFiles.map((f) => (
              <div key={f.name} style={{ width: 160, padding: '2px 8px', background: 'var(--sem-primary-soft)', borderRadius: 4 }}>
                <div style={{ fontSize: 11, color: 'var(--sem-primary)', display: 'flex', justifyContent: 'space-between' }}>
                  <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{f.name}</span>
                  <span>{f.percent}%</span>
                </div>
                <Progress percent={f.percent} size="small" showInfo={false} />
              </div>
            ))}
          </div>
        )}

        {/* 输入框 */}
        <Input.TextArea
          ref={inputRef}
          value={input}
          onChange={(e) => setInput(e.target.value)}
          placeholder={placeholder}
          autoSize={{ minRows: 1, maxRows: 6 }}
          variant="borderless"
          onKeyDown={(e) => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); handleSend(); } }}
          style={{ padding: '4px 0' }}
        />

        {/* 按钮行 */}
        <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 4 }}>
          {onUpload && (
            <Upload beforeUpload={(file) => { handleUpload(file); return false; }} showUploadList={false} multiple>
              <Button type="text" icon={<PaperClipOutlined />} title="上传文件" disabled={isStreaming} />
            </Upload>
          )}
          {renderInputExtra?.()}
          <div style={{ flex: 1 }} />
          {/* 写作中：停止钮常驻（与发送钮并排）；发送钮也常驻，写作中发新消息=中断当前流开新轮次 */}
          {isStreaming && onStop ? (
            <Button type="default" danger onClick={onStop}>停止</Button>
          ) : isStreaming ? (
            <Button type="default" icon={<LoadingOutlined />} disabled>生成中</Button>
          ) : null}
          <Button type="primary" icon={<SendOutlined />} onClick={handleSend} disabled={!input.trim()}>发送</Button>
        </div>
      </div>
    </div>
  );
}