import { useState } from 'react';
import { Collapse, Badge } from 'antd';
import { LoadingOutlined, CheckCircleFilled, ClockCircleOutlined, InfoCircleOutlined, StopOutlined } from '@ant-design/icons';
import type { WritingBubbleProps } from '../../fragment-contract';
import Markdown from '../Markdown';

/**
 * writingKit 通用进度气泡（phase='progress' / progress_chN）。
 * 供自动生成的 writing 碎片引用：标题/完成态由框架按 phase 算好传入（WritingBubbleProps），
 * 组件本身章节无关。latest=true（最新一条）默认展开，历史气泡收起；用户手动展开后保持手动态。
 */

function TypingIndicator() {
  return (
    <>
      <style>{`
        @keyframes wk-typing-bounce {
          0%, 80%, 100% { transform: translateY(0); opacity: 0.4; }
          40% { transform: translateY(-3px); opacity: 1; }
        }
      `}</style>
      <span style={{ display: 'inline-flex', alignItems: 'center', gap: 2, marginLeft: 4 }}>
        {[0, 1, 2].map((i) => (
          <span
            key={i}
            style={{
              width: 4,
              height: 4,
              borderRadius: '50%',
              background: 'var(--sem-primary)',
              display: 'inline-block',
              animation: `wk-typing-bounce 1s ease-in-out ${i * 0.15}s infinite`,
            }}
          />
        ))}
      </span>
    </>
  );
}

/** 连续重复行去重（流式 token 追加重发行压缩）。 */
function dedupeConsecutiveLines(text: string) {
  if (!text) return '';
  const out: string[] = [];
  for (const line of text.split('\n')) {
    if (out.length === 0 || out[out.length - 1] !== line) out.push(line);
  }
  return out.join('\n');
}

/** 含任一 markdown 语法（粗体/代码/标题/列表/表格/引用/链接）即按人话 markdown 整体渲染，不拆步骤。 */
function looksLikeMarkdown(text: string): boolean {
  if (!text) return false;
  return /(\*\*|`|^\s{0,3}#{1,6}\s|^\s*[-*+]\s|^\s*\d+\.\s|^\s*\|.*\||^\s*>|\[[^\]]+\]\()/m.test(text);
}

export default function WritingProgressBubble({ msg, streaming, title, allDone, latest, extra }: WritingBubbleProps) {
  const [manual, setManual] = useState<boolean | null>(null);
  // content 含"已完成"判 done（刷新后 phase_event 不落库的恢复兜底）：
  // 收紧为末行判定（2026-09-16）——多章并行时 "1/8 章已完成" 是章级里程碑行，出现在中间行
  // 会把整条进度气泡误判完成（后续章节仍在写）。末行才是当前进度。
  const progressLines = (msg.content || '').split('\n').map((l) => l.trim()).filter(Boolean);
  const lastProgressLine = progressLines.length > 0 ? progressLines[progressLines.length - 1] : '';
  // 章级进展气泡（progress_chN）与通用气泡（progress，承载 narration 人话/"回复"）判据不同：
  //   章级有自己的正向完成信号（后端章完成发 progress_chN done + 末行"已完成 N 字"，或全章完成），
  //   **不能由 streaming===false 推断**——该字段会被与写作全程交错的旁路相位（thinking 思考流 /
  //   result 回执）在写作中途置假，出现"标题还写撰写中、图标已打勾"（2026-10-12 123 报障
  //   demo_tenant_007 截图实证；根因与修法见 streamPhaseRules.ts 头注）。
  //   通用气泡没有自己的 done 信号，仍以「轮次结束(streaming=false)」为完成判据（保留原语义）。
  const isChapterProgress = /^progress_ch\d+$/.test(msg.phase || '');
  const roundEnded = (streaming ?? msg.streaming) === false;
  const isStopped = msg.stopped;
  // 待重写（重写轮里"上一轮内容、本轮还没轮到"）：后端 status=stale 时发 phase_event=stale，
  // 与中栏 rail 的灰「待重写」同口径——既不显示绿✓，也不显示"正在写"的转圈。
  // ⚠ stale 必须压过一切完成信号：stale 卡里的正文是上一轮的，末行往往就带"已完成 N 字"，
  // 若让内容判据先命中，重写轮发起瞬间整卡仍是绿✓（正是报障的"全章打勾"）。
  const isStale = msg.stale === true && !isStopped;
  const isDone = !isStale && (allDone || msg.phase_event === 'done' || (!isChapterProgress && roundEnded)
    || lastProgressLine.includes('已完成') || (msg.content || '').includes('报告生成完成'));
  const raw = dedupeConsecutiveLines(msg.content || '');

  // 空 content：紧凑状态条（不写卡片）；extra（如检索卡片组）仍挂载其下——
  // 取材/大纲阶段气泡常只有一行状态字，卡片流是当时的主要信息载体
  if (!raw.trim()) {
    return (
      <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'flex-start' }}>
        <div style={{ maxWidth: '100%' }}>
          <div style={{
            display: 'inline-flex', alignItems: 'center', gap: 6,
            padding: '8px 14px', borderRadius: 8,
            background: isStopped ? 'var(--sem-error-bg)' : isDone ? 'var(--sem-success-bg)' : isStale ? 'var(--sem-band-bg)' : 'var(--sem-primary-tint)',
            border: `1px solid ${isStopped ? 'rgba(180,35,24,0.3)' : isDone ? 'rgba(47,125,79,0.35)' : isStale ? 'var(--sem-divider)' : 'rgba(23,107,117,0.35)'}`,
            fontSize: 13,
            color: isStopped ? 'var(--sem-error)' : isDone ? 'var(--sem-success)' : isStale ? 'var(--sem-text-tertiary)' : 'var(--sem-primary)',
          }}>
            {isStopped ? <StopOutlined /> : isDone ? <CheckCircleFilled /> : isStale ? <ClockCircleOutlined /> : <LoadingOutlined />}
            <span>{isStopped ? '写作已终止' : (title ?? '状态更新')}</span>
          </div>
          {extra}
        </div>
      </div>
    );
  }

  const isMarkdownContent = looksLikeMarkdown(raw);
  const uniqueSteps = raw.split('\n').map((l) => l.trim()).filter(Boolean);
  const activeIndex = isDone ? -1 : uniqueSteps.length - 1;
  // 停止态默认收起，但**用户手动展开优先**（2026-10-13 报障修复）：此前 `!isStopped &&` 短路了
  // manual——只要这条消息被标过 stopped（用户点过"停止"），点标题行永远展不开，表现为"点了没反应"。
  const expanded = manual != null ? manual : (!isStopped && !!latest);

  return (
    <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'flex-start' }}>
      <div style={{ maxWidth: '100%', width: '100%' }}>
        <Collapse
          size="small"
          activeKey={expanded ? ['progress'] : []}
          onChange={(keys) => setManual(Array.isArray(keys) && keys.length > 0)}
          style={{ background: 'var(--sem-band-bg)', borderRadius: 8, border: '1px solid var(--sem-divider)' }}
          items={[
            {
              key: 'progress',
              label: (
                <span style={{ fontSize: 13, color: isStopped ? 'var(--sem-error)' : 'var(--sem-text-secondary)', display: 'inline-flex', alignItems: 'center', gap: 6, width: '100%' }}>
                  <InfoCircleOutlined />
                  <span style={{ flex: 1 }}>{title ?? '状态更新'}</span>
                  {isStopped ? (
                    <StopOutlined style={{ color: 'var(--sem-error)', flexShrink: 0 }} />
                  ) : isDone ? (
                    <CheckCircleFilled style={{ color: 'var(--sem-success)', flexShrink: 0 }} />
                  ) : isStale ? (
                    <ClockCircleOutlined style={{ color: 'var(--sem-text-tertiary)', flexShrink: 0 }} />
                  ) : (
                    <LoadingOutlined style={{ color: 'var(--sem-primary)', flexShrink: 0 }} />
                  )}
                </span>
              ),
              children: (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 10, paddingTop: 4 }}>
                  {isMarkdownContent ? (
                    <div style={{ fontSize: 13, lineHeight: 1.6, color: 'var(--sem-text-strong)' }}>
                      <Markdown content={raw} />
                      {!isDone && !isStopped && !isStale && <TypingIndicator />}
                    </div>
                  ) : (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                      {uniqueSteps.map((step, index) => {
                        // 待重写：旧内容原样列出但全部降为灰（不显示 ✓ 也不显示"正在写"）——与标题「待重写」一致
                        const done = !isStale && (isDone || index < activeIndex);
                        const active = !isDone && !isStale && index === activeIndex;
                        const stepColor = done ? 'var(--sem-success)' : isStopped ? 'var(--sem-error)' : active ? 'var(--sem-primary)' : 'var(--sem-text-tertiary)';
                        return (
                          <div
                            key={index}
                            style={{
                              display: 'flex', alignItems: 'flex-start', gap: 8,
                              fontSize: 13, color: stepColor, lineHeight: 1.5,
                              fontWeight: active ? 600 : 400,
                              background: isStopped && active ? 'var(--sem-error-bg)' : active ? 'var(--sem-primary-soft)' : 'transparent',
                              padding: active ? '6px 8px' : '2px 0',
                              borderRadius: 4,
                            }}
                          >
                            {done ? (
                              <CheckCircleFilled style={{ fontSize: 14, color: 'var(--sem-success)', marginTop: 2 }} />
                            ) : isStopped ? (
                              <StopOutlined style={{ fontSize: 14, color: 'var(--sem-error)', marginTop: 2 }} />
                            ) : active ? (
                              <Badge status="processing" style={{ marginTop: 4 }} />
                            ) : (
                              <ClockCircleOutlined style={{ fontSize: 14, color: 'var(--sem-border)', marginTop: 2 }} />
                            )}
                            <span style={{ flex: 1, whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>
                              {step}
                              {active && !isStopped && <TypingIndicator />}
                            </span>
                          </div>
                        );
                      })}
                    </div>
                  )}
                  {/* 附加内容区（物理整合）：该章检索卡片组等随 phase 联动的框架节点 */}
                  {extra}
                </div>
              ),
            },
          ]}
        />
      </div>
    </div>
  );
}
