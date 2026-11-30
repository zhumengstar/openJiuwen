// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { Fragment, useEffect, useState } from 'react';
import {
  AlertCircle,
  BrainCircuit,
  Check,
  Circle,
  Clock3,
  Database,
  FileText,
  GitBranch,
  Globe2,
  Loader2,
  Play,
  Search,
  ShieldCheck,
  ShieldX,
  Workflow,
  Wrench,
} from 'lucide-react';

import Markdown from '../../../shared/ui/Markdown';
import { CandidateResultsPanel } from '../../solver/index.js';
import {
  businessDataLabel,
  formatDurationMs,
  formatTime,
  solverProofKindLabel,
  solverSemanticLabel,
  statusLabel,
} from '../lib/chatPresentation';
import { resolveRunProgressView } from '../lib/streamLifecycle';
import { findVisibleWorkflowRecoveryIndex } from '../lib/workflowErrorPresentation';
import { TurnEvidencePanel } from './EvidencePanel';
import { CopyButton, ExportMarkdownButton, RunFeedback } from './RunActions';
import ToolOutput from './ToolOutput';
import { scriptReferenceToolLabel } from '../lib/toolOutput';

const safeJson = (value) => {
  if (value == null || value === '') {
    return '';
  }
  if (typeof value === 'string') {
    return value;
  }
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
};

// The question a turn answers is the nearest user message before it; system
// notices may sit in between, another turn may not.
const findTurnQuestion = (messages, turnIndex) => {
  for (let index = turnIndex - 1; index >= 0; index -= 1) {
    const message = messages[index];
    if (message.role === 'user') {
      return message;
    }
    if (message.role !== 'system') {
      return null;
    }
  }
  return null;
};

function BlockMeta({ status, durationMs }) {
  const duration = formatDurationMs(durationMs);
  let icon;
  if (status === 'running') {
    icon = <Loader2 className="spin" size={11} />;
  } else if (status === 'error') {
    icon = <AlertCircle size={11} />;
  } else if (status === 'cancelled') {
    icon = <Circle size={11} />;
  } else {
    icon = <Check size={11} />;
  }
  return (
    <span className={`conversation-block-meta status-${status || 'idle'}`}>
      {icon}
      {statusLabel(status)}
      {duration ? ` · ${duration}` : ''}
    </span>
  );
}

export default function ConversationView({
  model,
  sessionId = '',
  runState = null,
  evidenceByTurnKey = {},
  onEvidenceSelect,
  onRecoveryAction = null,
  recoveryActionDisabled = false,
}) {
  const messages = model?.messages || [];
  const visibleRecoveryIndex = findVisibleWorkflowRecoveryIndex(messages);
  return (
    <div
      className="conversation-view"
      role="log"
      aria-live="off"
      aria-relevant="additions"
    >
      {messages.map((message, index) => {
        if (message.role === 'user') {
          return <UserMessage key={message.key} message={message} />;
        }
        if (message.role === 'system') {
          return <SystemMessage key={message.key} message={message} />;
        }
        return (
          <AssistantTurn
            key={message.key}
            turn={message}
            question={findTurnQuestion(messages, index)}
            sessionId={sessionId}
            runState={message.isLoading ? runState : null}
            evidence={evidenceByTurnKey[message.key] || null}
            onEvidenceSelect={(hit) => onEvidenceSelect?.(hit, message.key)}
            onRecoveryAction={onRecoveryAction}
            recoveryActionDisabled={recoveryActionDisabled}
            showRecoveryAction={index === visibleRecoveryIndex}
          />
        );
      })}
    </div>
  );
}

export function UserMessage({ message }) {
  return (
    <article className="msg u" data-message-key={message.key}>
      <div className="bubwrap">
        <div className="bub">{message.content}</div>
        <div className="user-message-actions">
          {message.startedAt != null && (
            <div className="time">{formatTime(message.startedAt)}</div>
          )}
          <CopyButton text={message.content} label="复制问题" />
        </div>
      </div>
    </article>
  );
}

export function SystemMessage({ message }) {
  return (
    <div
      className="conversation-system-message"
      role="status"
      data-message-key={message.key}
    >
      <span>{message.content}</span>
    </div>
  );
}

// eslint-disable-next-line complexity -- Preserve this established UI, hook, or event-contract boundary.
export function AssistantTurn({
  turn,
  question = null,
  sessionId = '',
  runState = null,
  evidence = null,
  onEvidenceSelect,
  onRecoveryAction = null,
  recoveryActionDisabled = false,
  showRecoveryAction = false,
}) {
  const answerText =
    (turn.blocks || [])
      .filter((block) => block.kind === 'content')
      .map((block) => block.text)
      // Each block renders as its own Markdown document; a blank line keeps a
      // table or list in one block from absorbing the next block's text.
      .join('\n\n')
      .trim() || turn.content;
  const hasVisibleBlock = (turn.blocks || []).some(
    (block) => block.kind !== 'status',
  );
  const hasLiveProgress = Boolean(turn.isLoading && runState?.isLoading);
  const hasSolverResult = (turn.blocks || []).some(
    (block) => block.kind === 'solver' && Boolean(block.solverResult),
  );
  const firstContentIndex = (turn.blocks || []).findIndex(
    (block) => block.kind === 'content',
  );
  // When the runtime stopped the turn, the deliberation the user just watched
  // is what got cut. Marking the last reasoning block is what ties it to the
  // notice on the status line, which otherwise reads as an unrelated verdict.
  const stoppedReasoningKey = turn.incomplete ?
    (turn.blocks || [])
      .filter((block) => block.kind === 'reasoning')
      .map((block) => block.key)
      .pop() || '' :
    '';

  return (
    <article
      className={`msg a assistant-turn${hasSolverResult ? ' has-solver-result' : ''}`}
      data-run-id={turn.runId || undefined}
      data-message-key={turn.key}
    >
      <div className="av">知</div>
      <div className="bubwrap">
        <div className={`bub assistant-turn-body status-${turn.status}`}>
          {(turn.blocks || []).map((block, index) => (
            <Fragment key={block.key}>
              {evidence && index === firstContentIndex && (
                <TurnEvidencePanel
                  evidence={evidence}
                  onSelect={onEvidenceSelect}
                />
              )}
              <ConversationBlock
                block={block}
                turn={turn}
                stoppedReasoning={
                  Boolean(stoppedReasoningKey) &&
                  block.key === stoppedReasoningKey
                }
                answerText={answerText}
                question={question}
                sessionId={sessionId}
                runState={runState}
                onRecoveryAction={onRecoveryAction}
                recoveryActionDisabled={recoveryActionDisabled}
                showRecoveryAction={showRecoveryAction}
              />
            </Fragment>
          ))}
          {evidence && firstContentIndex === -1 && (
            <TurnEvidencePanel
              evidence={evidence}
              onSelect={onEvidenceSelect}
            />
          )}
          {turn.isLoading && !hasVisibleBlock && !hasLiveProgress && (
            <span className="assistant-thinking">
              <span className="tdots">
                <span />
                <span />
                <span />
              </span>
              分析问题中…
            </span>
          )}
        </div>
        {turn.startedAt != null && (
          <div className="time">{formatTime(turn.startedAt)}</div>
        )}
      </div>
    </article>
  );
}

function ConversationBlock({
  block,
  turn,
  stoppedReasoning = false,
  answerText,
  question,
  sessionId,
  runState,
  onRecoveryAction,
  recoveryActionDisabled,
  showRecoveryAction,
}) {
  if (block.kind === 'content') {
    return <AgentContent block={block} />;
  }
  if (block.kind === 'reasoning') {
    return <ReasoningBlock block={block} stopped={stoppedReasoning} />;
  }
  if (block.kind === 'business_data') {
    return (
      <BusinessDataResult
        block={block}
        sessionId={sessionId}
        runId={turn.runId}
      />
    );
  }
  if (block.kind === 'web_search') {
    return (
      <WebSearchSources
        block={block}
        sessionId={sessionId}
        runId={turn.runId}
      />
    );
  }
  if (block.kind === 'solver') {
    return (
      <SolverCallBlock block={block} sessionId={sessionId} runId={turn.runId} />
    );
  }
  if (block.kind === 'tool') {
    return (
      <ToolCallBlock block={block} sessionId={sessionId} runId={turn.runId} />
    );
  }
  if (block.kind === 'artifacts') {
    return (
      <ArtifactBlock block={block} sessionId={sessionId} runId={turn.runId} />
    );
  }
  if (block.kind === 'subagent') {
    return (
      <SubagentGroup block={block} sessionId={sessionId} runId={turn.runId} />
    );
  }
  if (block.kind === 'status' || block.kind === 'awaiting') {
    return (
      <RunStatusBlock
        block={block}
        turn={turn}
        answerText={answerText}
        question={question}
        sessionId={sessionId}
        runState={runState}
        onRecoveryAction={onRecoveryAction}
        recoveryActionDisabled={recoveryActionDisabled}
        showRecoveryAction={showRecoveryAction}
      />
    );
  }
  return block.text ? (
    <div className="conversation-state-block">
      <Circle size={11} />
      {block.text}
    </div>
  ) : null;
}

export function ArtifactBlock({ block, sessionId = '', runId = '' }) {
  const artifacts = Array.isArray(block.artifacts) ? block.artifacts : [];
  if (artifacts.length === 0) {
    return null;
  }
  return (
    <details
      className="conversation-process tool-process status-finished"
      open
      data-block-key={block.key}
    >
      <summary>
        <FileText size={14} />
        <span>执行制品（{artifacts.length}）</span>
        <BlockMeta status="finished" />
      </summary>
      <div className="conversation-process-body">
        {artifacts.map((artifact) => (
          <section className="tool-input" key={artifact.key}>
            <strong>{artifact.name}</strong>
            {(artifact.mediaType || artifact.size != null) && (
              <div>
                {[
                  artifact.mediaType,
                  artifact.size != null ? `${artifact.size} bytes` : '',
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </div>
            )}
            <ToolOutput
              meta={{
                output_ref: artifact.outputRef,
                output_size: artifact.size,
                sha256: artifact.sha256,
              }}
              sessionId={sessionId}
              runId={runId}
              rawOutput
            />
          </section>
        ))}
      </div>
    </details>
  );
}

export function AgentContent({ block }) {
  if (!block.text?.trim()) {
    return null;
  }
  return (
    <div className="agent-content" data-block-key={block.key}>
      <Markdown>{block.text}</Markdown>
    </div>
  );
}

export function ReasoningBlock({ block, stopped = false }) {
  const summary = block.summary || '模型思考';
  return (
    <details
      className={`conversation-process reasoning-process${stopped ? ' reasoning-stopped' : ''}`}
      open={block.status === 'running'}
      data-block-key={block.key}
    >
      <summary>
        <BrainCircuit size={14} />
        <span>{summary}</span>
        <BlockMeta status={block.status} durationMs={block.durationMs} />
        {/* Readable while collapsed on purpose: the point is to tell the user
            this is the thinking that got cut, not to reopen it. */}
        {stopped && <span className="reasoning-stopped-tag">已被自动停止</span>}
      </summary>
      {block.text && (
        <div className="conversation-process-body">
          <Markdown>{block.text}</Markdown>
        </div>
      )}
    </details>
  );
}

export function ToolCallBlock({ block, sessionId = '', runId = '' }) {
  const input = safeJson(block.input);
  return (
    <details
      className={`conversation-process tool-process status-${block.status}`}
      open={block.status === 'running' || block.status === 'error'}
      data-block-key={block.key}
    >
      <summary>
        <Wrench size={14} />
        <span>{scriptReferenceToolLabel(block.toolName)}</span>
        <BlockMeta status={block.status} durationMs={block.durationMs} />
      </summary>
      <div className="conversation-process-body">
        {input && (
          <section className="tool-input">
            <strong>输入</strong>
            <pre>{input}</pre>
          </section>
        )}
        <ToolOutput
          toolName={block.toolName}
          meta={{
            output_preview: block.output,
            output_truncated: block.outputTruncated,
            output_ref: block.outputRef,
            output_size: block.outputSize,
          }}
          fallbackText={block.text}
          sessionId={sessionId}
          runId={runId}
        />
        {block.error && (
          <div className="conversation-error" role="alert">
            <AlertCircle size={13} />
            {block.error}
          </div>
        )}
      </div>
    </details>
  );
}

function SolverAuthoritativeResult({ result }) {
  return (
    <section
      className="solver-authoritative-result"
      aria-label="已验证求解结果"
    >
      <header>
        <span className="solver-verified-mark">
          <ShieldCheck size={15} />
          独立校验通过
        </span>
        <span className="solver-authority-label">权威结果</span>
      </header>
      <dl className="solver-result-semantics">
        <div>
          <dt>可行性</dt>
          <dd>{solverSemanticLabel(result.feasibility)}</dd>
        </div>
        <div>
          <dt>最优性</dt>
          <dd>{solverSemanticLabel(result.optimality)}</dd>
        </div>
        <div>
          <dt>证明方式</dt>
          <dd>{solverProofKindLabel(result.proof_kind)}</dd>
        </div>
      </dl>
      <CandidateResultsPanel result={result} />
      <details className="solver-result-evidence">
        <summary>版本与证据</summary>
        <dl>
          {result.knowledge_revision_id && (
            <div>
              <dt>知识版本</dt>
              <dd>
                <code>{result.knowledge_revision_id}</code>
              </dd>
            </div>
          )}
          {result.fact_snapshot_digest && (
            <div>
              <dt>事实快照</dt>
              <dd>
                <code>{result.fact_snapshot_digest}</code>
              </dd>
            </div>
          )}
          {result.result_artifact_ref && (
            <div>
              <dt>结果制品</dt>
              <dd>
                <code>{result.result_artifact_ref}</code>
              </dd>
            </div>
          )}
          {result.verification_evidence_ref && (
            <div>
              <dt>验证证据</dt>
              <dd>
                <code>{result.verification_evidence_ref}</code>
              </dd>
            </div>
          )}
          {result.candidate_results_artifact_ref && (
            <div>
              <dt>候选明细</dt>
              <dd>
                <code>{result.candidate_results_artifact_ref}</code>
              </dd>
            </div>
          )}
          {result.candidate_results_artifact_digest && (
            <div>
              <dt>候选摘要</dt>
              <dd>
                <code>{result.candidate_results_artifact_digest}</code>
              </dd>
            </div>
          )}
        </dl>
      </details>
    </section>
  );
}

const solverPhaseLabel = (value) =>
  ({
    submit_job: '正在提交求解任务',
    freeze_inputs: '正在冻结求解输入',
    bind: '正在绑定知识版本',
    solve: '正在求解',
    verify: '正在独立校验',
  })[value] || '正在求解';

export function SolverCallBlock({ block, sessionId = '', runId = '' }) {
  const input = safeJson(block.input);
  const rejection = block.solverRejection;
  // Protocol phases are machine names with no business meaning, so only the current
  // one is surfaced while the job runs and none of them survive into the result.
  const phase =
    block.status === 'running' && block.progress?.length > 0 ?
      solverPhaseLabel(block.progress[block.progress.length - 1].phase) :
      '';
  return (
    <details
      className={`conversation-process solver-process status-${block.status}`}
      open={
        block.status === 'running' ||
        block.status === 'error' ||
        Boolean(block.solverResult)
      }
      data-block-key={block.key}
    >
      <summary>
        <Workflow size={14} />
        <span>求解任务</span>
        <BlockMeta status={block.status} durationMs={block.durationMs} />
      </summary>
      <div className="conversation-process-body">
        {phase && (
          <p className="solver-progress-phase" role="status">
            {phase}
          </p>
        )}
        {block.solverResult && (
          <SolverAuthoritativeResult result={block.solverResult} />
        )}
        {rejection && (
          <div className="solver-verification-rejected" role="alert">
            <ShieldX size={14} />
            <span>
              {rejection.message ||
                '求解结果未通过独立校验，未发布为业务结论。'}
            </span>
          </div>
        )}
        {!block.solverResult && !rejection && block.status !== 'running' && (
          <ToolOutput
            meta={{
              output_preview: block.output,
              output_truncated: block.outputTruncated,
              output_ref: block.outputRef,
              output_size: block.outputSize,
            }}
            fallbackText={block.text}
            sessionId={sessionId}
            runId={runId}
          />
        )}
        {input && block.status === 'error' && (
          <section className="tool-input">
            <strong>输入</strong>
            <pre>{input}</pre>
          </section>
        )}
        {block.error && (
          <div className="conversation-error" role="alert">
            <AlertCircle size={13} />
            {block.error}
          </div>
        )}
      </div>
    </details>
  );
}

export function BusinessDataResult({ block, sessionId = '', runId = '' }) {
  const label = businessDataLabel(block.input);
  return (
    <details
      className={`conversation-process business-data-process status-${block.status}`}
      open={block.status !== 'finished'}
      data-block-key={block.key}
    >
      <summary>
        <Database size={14} />
        <span>{label}</span>
        <BlockMeta status={block.status} durationMs={block.durationMs} />
      </summary>
      <div className="conversation-process-body">
        {block.progress?.length > 0 && (
          <ol className="tool-progress-list">
            {block.progress.map((item) => (
              <li key={item.key}>
                <span>{item.text}</span>
              </li>
            ))}
          </ol>
        )}
        <ToolOutput
          meta={{
            output_preview: block.output,
            output_truncated: block.outputTruncated,
            output_ref: block.outputRef,
            output_size: block.outputSize,
          }}
          sessionId={sessionId}
          runId={runId}
        />
        {block.error && (
          <div className="conversation-error" role="alert">
            <AlertCircle size={13} />
            {block.error}
          </div>
        )}
      </div>
    </details>
  );
}

export function WebSearchSources({ block, sessionId = '', runId = '' }) {
  const query = block.query || block.input?.query || '';
  const sources = Array.isArray(block.sources) ? block.sources : [];
  return (
    <details
      className={`conversation-process web-search-process status-${block.status}`}
      open={block.status === 'running' || block.status === 'error'}
      data-block-key={block.key}
    >
      <summary>
        <Globe2 size={14} />
        <span>{query ? `联网搜索：${query}` : '联网搜索'}</span>
        <BlockMeta status={block.status} durationMs={block.durationMs} />
      </summary>
      <div className="conversation-process-body">
        {block.progress?.length > 0 && (
          <ol className="tool-progress-list">
            {block.progress.map((item) => (
              <li key={item.key}>
                <Search size={11} />
                <span>{item.text}</span>
              </li>
            ))}
          </ol>
        )}
        {sources.length > 0 && (
          <div className="web-source-list">
            {sources.map((source) =>
              source.url ? (
                <a
                  className="web-source-card"
                  key={source.key || source.url}
                  href={source.url}
                  target="_blank"
                  rel="noreferrer"
                >
                  <WebSourceContent source={source} />
                </a>
              ) : (
                <div className="web-source-card" key={source.key}>
                  <WebSourceContent source={source} />
                </div>
              ),
            )}
          </div>
        )}
        <ToolOutput
          meta={{
            output_preview: block.output,
            output_truncated: block.outputTruncated,
            output_ref: block.outputRef,
            output_size: block.outputSize,
          }}
          sessionId={sessionId}
          runId={runId}
        />
        {block.error && (
          <div className="conversation-error" role="alert">
            <AlertCircle size={13} />
            {block.error}
          </div>
        )}
      </div>
    </details>
  );
}

function WebSourceContent({ source }) {
  return (
    <>
      <strong>{source.title || source.domain || source.url}</strong>
      {source.domain && <span>{source.domain}</span>}
      {source.snippet && <p>{source.snippet}</p>}
    </>
  );
}

export function SubagentGroup({ block, sessionId = '', runId = '' }) {
  const { group } = block;
  if (!group) {
    return (
      <div className="conversation-state-block">
        <GitBranch size={12} />
        {block.text || '子任务运行'}
      </div>
    );
  }
  return (
    <details
      className={`conversation-process subagent-process status-${group.status}`}
      open={!group.terminal}
      data-block-key={block.key}
    >
      <summary>
        <GitBranch size={14} />
        <span>多智能体协作 · {group.children.length} 个子任务</span>
        <BlockMeta status={group.status} durationMs={group.durationMs} />
      </summary>
      <div className="conversation-process-body subagent-task-list">
        {group.children.map((child) => (
          <SubagentTask
            key={child.key}
            task={child}
            sessionId={sessionId}
            runId={runId}
          />
        ))}
      </div>
    </details>
  );
}

function SubagentTask({ task, sessionId, runId }) {
  const items = task.items?.length ?
    task.items :
    [...task.events, ...task.groups];
  return (
    <details
      className={`subagent-task status-${task.status}`}
      open={!task.terminal}
    >
      <summary>
        <span>{task.task || task.subagentId || '子任务'}</span>
        <BlockMeta status={task.status} durationMs={task.durationMs} />
      </summary>
      <div className="subagent-events">
        {items.map((item) => {
          if (item.subtype === 'group') {
            return (
              <SubagentGroup
                key={item.key}
                block={{ key: item.key, group: item }}
                sessionId={sessionId}
                runId={runId}
              />
            );
          }
          let itemLabel = '步骤';
          if (item.kind === 'reasoning') {
            itemLabel = '思考';
          } else if (item.kind === 'content') {
            itemLabel = '输出';
          }
          return (
            <div className={`subagent-event kind-${item.kind}`} key={item.key}>
              <strong>
                {item.toolName || itemLabel}
              </strong>
              {item.progress?.length > 0 && (
                <ol className="tool-progress-list">
                  {item.progress.map((progress) => (
                    <li key={progress.key}>
                      <span>{progress.text}</span>
                    </li>
                  ))}
                </ol>
              )}
              {item.text && <pre>{item.text}</pre>}
              {['tool', 'business_data', 'web_search'].includes(item.kind) && (
                <ToolOutput
                  meta={{
                    output_preview: item.output,
                    output_truncated: item.outputTruncated,
                    output_ref: item.outputRef,
                    output_size: item.outputSize,
                  }}
                  sessionId={sessionId}
                  runId={runId}
                />
              )}
              {item.error && (
                <span className="conversation-error">{item.error}</span>
              )}
            </div>
          );
        })}
      </div>
    </details>
  );
}

// eslint-disable-next-line complexity, max-lines-per-function -- Preserve established boundary.
export function RunStatusBlock({
  block,
  turn,
  answerText,
  question = null,
  sessionId = '',
  runState = null,
  onRecoveryAction = null,
  recoveryActionDisabled = false,
  showRecoveryAction = false,
}) {
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [recoveryRequested, setRecoveryRequested] = useState(false);
  const tracksActiveRun = Boolean(
    (turn.status === 'running' || turn.status === 'queued') &&
      runState?.isLoading,
  );
  useEffect(() => {
    if (!tracksActiveRun) {
      return undefined;
    }
    const timer = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [runState?.startedAt, tracksActiveRun]);

  const duration = formatDurationMs(turn.durationMs);
  const isFailure = turn.status === 'error';
  const isCancelled = turn.status === 'cancelled';
  const isAwaiting = turn.status === 'awaiting';
  const isIncomplete =
    turn.incomplete || turn.errorCode === 'MODEL_OUTPUT_TRUNCATED';
  const activeProgress = tracksActiveRun ?
    resolveRunProgressView(runState, nowMs) :
    null;
  const shouldShowRecoveryAction = Boolean(
    showRecoveryAction &&
      isFailure &&
      turn.recovery &&
      typeof onRecoveryAction === 'function',
  );
  const requestRecovery = async () => {
    if (
      !shouldShowRecoveryAction ||
      recoveryActionDisabled ||
      recoveryRequested
    ) {
      return;
    }
    setRecoveryRequested(true);
    try {
      const accepted = await onRecoveryAction(
        turn.recovery.message,
        { ...turn.recovery, source_run_id: turn.recovery.source_run_id || turn.runId },
      );
      if (accepted === false) {
        setRecoveryRequested(false);
      }
    } catch {
      setRecoveryRequested(false);
    }
  };
  let statusIcon;
  if (activeProgress) {
    statusIcon = (
      <span className="tdots" aria-hidden="true">
        <span />
        <span />
        <span />
      </span>
    );
  } else if (turn.status === 'running') {
    statusIcon = <Loader2 className="spin" size={12} />;
  } else if (isFailure) {
    statusIcon = <AlertCircle size={12} />;
  } else if (isCancelled) {
    statusIcon = <Circle size={12} />;
  } else if (isAwaiting) {
    statusIcon = <Clock3 size={12} />;
  } else if (isIncomplete) {
    // Nothing failed, but a check mark would claim the answer is whole.
    statusIcon = <AlertCircle size={12} />;
  } else {
    statusIcon = <Check size={12} />;
  }
  return (
    <div
      className={`statusline run-status status-${turn.status}`}
      data-block-key={block.key}
    >
      <span className="run-status-summary">
        {statusIcon}
        {activeProgress?.summary ||
          `${isIncomplete ? '回答未完成' : statusLabel(turn.status)}${duration ? ` · 总耗时 ${duration}` : ''}`}
      </span>
      {(turn.errorPresentation?.message || block.text || turn.error) &&
        (isFailure || isCancelled || isAwaiting) && (
        <span className="run-status-detail">
          {turn.errorPresentation?.message || block.text || turn.error}
        </span>
      )}
      {isIncomplete && turn.incompleteMessage && !isFailure && !isCancelled && (
        <span className="run-status-detail">{turn.incompleteMessage}</span>
      )}
      {shouldShowRecoveryAction && (
        <span className="run-status-recovery">
          <span>已保留可恢复的任务上下文，可从中断处继续。</span>
          <button
            type="button"
            onClick={requestRecovery}
            disabled={recoveryActionDisabled || recoveryRequested}
          >
            {recoveryRequested ? (
              <Loader2 className="spin" size={13} />
            ) : (
              <Play size={13} />
            )}
            {recoveryRequested ? '正在继续…' : turn.recovery.label}
          </button>
        </span>
      )}
      {turn.terminal && (
        <span className="run-status-actions">
          <RunFeedback runId={turn.runId} status={turn.status} />
          <CopyButton text={answerText} label="复制回答" />
          <ExportMarkdownButton
            question={question?.content || ''}
            turn={turn}
            sessionId={sessionId}
          />
        </span>
      )}
    </div>
  );
}
