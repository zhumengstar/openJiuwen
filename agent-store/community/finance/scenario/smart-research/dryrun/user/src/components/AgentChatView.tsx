import type { ReactNode } from 'react';
import type { AgentViewProps } from '../fragment-contract';
import ChatContainer from './ChatContainer';
import MessageRenderer from './MessageRenderer';
import IdleSuggestionRow from './IdleSuggestionRow';
import { useIdleSuggestions } from '@/hooks/useIdleSuggestions';

/**
 * 默认 Agent 对话视图 — 无碎片的 agent 走此视图。
 *
 * 行为与当前单栏聊天一致：
 *   - MessageRenderer 按 agentId+phase 自动选碎片渲染器(无碎片走 DefaultBubble)
 *   - ChatContainer 提供消息列表 + 输入框 + 上传
 *   - 闲时联想行（2026-10-13 spec ⑤拍板并入 V1）：流结束后输入框上方出「猜你想问：」
 *     ≤3 条；本视图无写作链，不传 checkWritingInProgress（恒无在途写作）。
 *
 * @param modelBar 写作模型选择器（MainView 注入；会话覆盖写入 conversation.model_config_id，
 *   只影响写作链，对话模型仍走管理面统一配置）。
 *   知识库选库不放本视图（统一知识库多选 2026-10-09：选库在写作视图，按 outline.kbEnabled 门控）。
 */
export default function AgentChatView({ messages, send, isStreaming, uploadFile, thread, modelBar }: AgentViewProps & { modelBar?: ReactNode }) {
  const {
    suggestions: idleSuggestions,
    loading: idleLoading,
    dismissed: idleDismissed,
    onDismiss: onIdleDismiss,
    sendSuggestion,
    sendWithClear,
  } = useIdleSuggestions({ threadId: thread.id, messages, isStreaming, send });

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
      <div style={{ flex: 1, overflow: 'hidden', maxWidth: 900, margin: '0 auto', width: '100%' }}>
        <ChatContainer
          messages={messages}
          onSend={sendWithClear}
          isStreaming={isStreaming}
          onUpload={uploadFile ? (file, onProgress) => uploadFile(file, onProgress).then(() => {}) : undefined}
          renderMessage={(msg) => <MessageRenderer msg={msg} agentId={thread.agent_type} />}
          renderInputExtra={modelBar ? () => <>{modelBar}</> : undefined}
          renderAboveInput={(ctx) => (
            <IdleSuggestionRow
              suggestions={idleSuggestions}
              loading={idleLoading}
              dismissed={idleDismissed}
              isStreaming={isStreaming}
              onDismiss={onIdleDismiss}
              onPick={(text) => {
                if (ctx.hasDraft) {
                  ctx.appendDraft(text); // 有草稿：追加预填不覆盖，发送权留给用户
                } else {
                  sendSuggestion(text); // 空输入：直发
                }
              }}
            />
          )}
        />
      </div>
    </div>
  );
}
