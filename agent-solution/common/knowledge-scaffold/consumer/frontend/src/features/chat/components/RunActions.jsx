// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  Check,
  Clipboard,
  FileDown,
  Loader2,
  RefreshCw,
  ThumbsDown,
  ThumbsUp,
  TriangleAlert,
} from 'lucide-react';

import { authFetch } from '../../../shared/api/auth';
import { Modal } from '../../../shared/ui/primitives';
import { writeClipboardText } from '../lib/clipboard';
import {
  downloadMarkdownFile,
  markdownBaseNameLength,
  normalizeMarkdownFileName,
  saveMarkdownWithPicker,
  suggestMarkdownFileName,
  supportsSaveFilePicker,
} from '../lib/markdownExport';
import { parseOutputResponse } from '../lib/toolOutput';
import {
  buildTurnMarkdown,
  loadFullToolOutputs,
  turnHasExportableContent,
} from '../lib/turnMarkdown';

export function CopyButton({ text, label = '复制', className = '' }) {
  const [state, setState] = useState('idle');
  const [error, setError] = useState('');
  const resetTimerRef = useRef(null);

  useEffect(() => () => clearTimeout(resetTimerRef.current), []);

  const copy = useCallback(async () => {
    clearTimeout(resetTimerRef.current);
    const result = await writeClipboardText(text);
    if (!result.ok) {
      setState('error');
      setError(result.error);
      return;
    }
    setState('copied');
    setError('');
    resetTimerRef.current = setTimeout(() => setState('idle'), 1800);
  }, [text]);
  let icon = <Clipboard size={13} />;
  let stateLabel = label;
  if (state === 'copied') {
    icon = <Check size={13} />;
    stateLabel = '已复制';
  } else if (state === 'error') {
    icon = <TriangleAlert size={13} />;
    stateLabel = '复制失败';
  }

  return (
    <span className={`chat-copy-action ${className}`.trim()}>
      <button
        type="button"
        onClick={copy}
        disabled={!String(text ?? '')}
        aria-label={state === 'copied' ? '已复制' : label}
        title={error || label}
      >
        {icon}
        <span>{stateLabel}</span>
      </button>
      {state === 'error' && (
        <span className="chat-action-error" role="status">
          {error}
        </span>
      )}
    </span>
  );
}

function ExportFileNameDialog({ initialName, onCancel, onDownload }) {
  const [fileName, setFileName] = useState(initialName);
  const selectedOnceRef = useRef(false);
  const formId = useId();
  const finalName = normalizeMarkdownFileName(fileName);

  return (
    <Modal
      title="导出为 Markdown"
      onClose={onCancel}
      showCloseButton={false}
      actions={
        <>
          <button className="btn" type="button" onClick={onCancel}>
            取消
          </button>
          <button className="btn btn-p" type="submit" form={formId}>
            保存
          </button>
        </>
      }
    >
      <form
        id={formId}
        className="chat-export-form"
        onSubmit={(event) => {
          event.preventDefault();
          onDownload(finalName);
        }}
      >
        <label>
          文件名
          <input
            type="text"
            value={fileName}
            maxLength={200}
            autoComplete="off"
            spellCheck={false}
            onChange={(event) => setFileName(event.target.value)}
            onFocus={(event) => {
              // Like a native save dialog: preselect the name, keep the extension.
              if (selectedOnceRef.current) {
                return;
              }
              selectedOnceRef.current = true;
              event.target.setSelectionRange(
                0,
                markdownBaseNameLength(event.target.value),
              );
            }}
          />
        </label>
      </form>
    </Modal>
  );
}

const fetchToolOutputText = async (url) => {
  const response = await authFetch(url);
  if (!response.ok) {
    throw new Error(`完整输出读取失败（${response.status}）`);
  }
  return parseOutputResponse(response);
};

// eslint-disable-next-line max-lines-per-function -- Keeps the save and fallback flows of one action together.
export function ExportMarkdownButton({ question = '', turn = null, sessionId = '' }) {
  const [state, setState] = useState('idle');
  const [error, setError] = useState('');
  const [draft, setDraft] = useState(null);
  const rootRef = useRef(null);
  const resetTimerRef = useRef(null);
  const exportable = turnHasExportableContent(turn);

  useEffect(() => () => clearTimeout(resetTimerRef.current), []);

  const report = useCallback((nextState, message = '') => {
    clearTimeout(resetTimerRef.current);
    setState(nextState);
    setError(message);
    if (nextState !== 'error') {
      resetTimerRef.current = setTimeout(() => setState('idle'), 1800);
    }
  }, []);

  const produceMarkdown = useCallback(
    async (exportedAt) => {
      const fullOutputs = await loadFullToolOutputs(turn, {
        sessionId,
        fetchText: fetchToolOutputText,
      });
      try {
        return buildTurnMarkdown({ question, turn, fullOutputs, exportedAt });
      } catch {
        // A fetched output the export cannot handle must not cost the whole
        // file; the previews already in the turn are always exportable.
        return buildTurnMarkdown({ question, turn, exportedAt });
      }
    },
    [question, sessionId, turn],
  );

  const openFileNameDialog = useCallback((nextDraft) => {
    setState('idle');
    setDraft({
      ...nextDraft,
      // Mounted under the themed app root instead of inside the status line,
      // whose status colour and small font the dialog would otherwise inherit.
      container: rootRef.current?.closest('.mwr') || document.body,
    });
  }, []);

  const startExport = useCallback(async () => {
    if (!exportable || state === 'saving') {
      return;
    }
    clearTimeout(resetTimerRef.current);
    setError('');
    const exportedAt = new Date();
    const fileName = suggestMarkdownFileName({
      question,
      at: turn?.startedAt ?? exportedAt,
    });
    if (!supportsSaveFilePicker()) {
      openFileNameDialog({ fileName, exportedAt });
      return;
    }
    // The native dialog picks both directory and file name, so it is opened
    // straight from the click while the user gesture is still valid.
    setState('saving');
    const result = await saveMarkdownWithPicker(
      () => produceMarkdown(exportedAt),
      fileName,
    );
    if (result.status === 'cancelled') {
      setState('idle');
    } else if (result.status === 'unavailable') {
      openFileNameDialog({ fileName, exportedAt });
    } else if (result.status === 'saved') {
      report('exported');
    } else {
      report('error', result.error || '导出失败，请重试');
    }
  }, [exportable, openFileNameDialog, produceMarkdown, question, report, state, turn]);

  const download = useCallback(
    async (fileName) => {
      const exportedAt = draft?.exportedAt || new Date();
      setDraft(null);
      setState('saving');
      let text = '';
      try {
        text = await produceMarkdown(exportedAt);
      } catch {
        report('error', '导出失败，请重试');
        return;
      }
      const result = downloadMarkdownFile(text, fileName);
      // A plain download cannot tell whether the browser kept the file.
      if (result.ok) {
        report('downloaded');
      } else {
        report('error', result.error);
      }
    },
    [draft, produceMarkdown, report],
  );

  let icon = <FileDown size={13} />;
  let stateLabel = '导出';
  if (state === 'saving') {
    icon = <Loader2 className="spin" size={13} />;
    stateLabel = '导出中…';
  } else if (state === 'exported' || state === 'downloaded') {
    icon = <Check size={13} />;
    stateLabel = state === 'exported' ? '已导出' : '已开始下载';
  } else if (state === 'error') {
    icon = <TriangleAlert size={13} />;
    stateLabel = '导出失败';
  }

  return (
    <span
      ref={rootRef}
      className="chat-export-action"
      onKeyDown={(event) => {
        // Claim Escape before document listeners such as the pending
        // interaction composer, which would otherwise cancel the run.
        if (draft && event.key === 'Escape') {
          event.preventDefault();
        }
      }}
    >
      <button
        type="button"
        onClick={startExport}
        disabled={!exportable || state === 'saving'}
        aria-label={state === 'idle' ? '导出为 Markdown' : stateLabel}
        title={error || '导出为 Markdown 文件'}
      >
        {icon}
        <span>{stateLabel}</span>
      </button>
      {state === 'error' && (
        <span className="chat-action-error" role="status">
          {error}
        </span>
      )}
      {draft &&
        createPortal(
          <ExportFileNameDialog
            initialName={draft.fileName}
            onCancel={() => setDraft(null)}
            onDownload={download}
          />,
          draft.container,
        )}
    </span>
  );
}

export function RunFeedback({ runId, status = 'finished' }) {
  const [choice, setChoice] = useState(null);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState('');
  const [lastAttempt, setLastAttempt] = useState(null);
  const isCompleted = ['finished', 'completed', 'success'].includes(
    String(status || '').toLowerCase(),
  );

  const submit = useCallback(
    async (requestedChoice) => {
      if (!runId || submitting) {
        return;
      }
      const previousChoice = choice;
      const nextChoice = requestedChoice === choice ? null : requestedChoice;
      const vote = nextChoice || 'none';
      setChoice(nextChoice);
      setSubmitting(true);
      setError('');
      setLastAttempt(requestedChoice);
      try {
        const response = await authFetch(
          `/agentic/runs/${encodeURIComponent(runId)}/feedback`,
          {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ vote }),
          },
        );
        if (!response.ok) {
          const payload = await response.json().catch(() => ({}));
          throw new Error(
            payload.error ||
              payload.detail ||
              `反馈提交失败（${response.status}）`,
          );
        }
        setLastAttempt(null);
      } catch (submitError) {
        setChoice(previousChoice);
        setError(submitError.message || '反馈提交失败');
      } finally {
        setSubmitting(false);
      }
    },
    [choice, runId, submitting],
  );

  if (!runId || !isCompleted) {
    return null;
  }

  return (
    <span className="chat-run-feedback" aria-label="本轮反馈">
      <button
        type="button"
        aria-label="有帮助"
        aria-pressed={choice === 'up'}
        className={choice === 'up' ? 'active positive' : ''}
        disabled={submitting}
        onClick={() => submit('up')}
        title="本轮回答有帮助"
      >
        <ThumbsUp size={13} />
      </button>
      <button
        type="button"
        aria-label="待改进"
        aria-pressed={choice === 'down'}
        className={choice === 'down' ? 'active negative' : ''}
        disabled={submitting}
        onClick={() => submit('down')}
        title="本轮回答需要改进"
      >
        <ThumbsDown size={13} />
      </button>
      {submitting && (
        <Loader2 className="spin" size={12} aria-label="正在提交反馈" />
      )}
      {error && (
        <span className="chat-action-error" role="alert">
          {error}
          <button
            type="button"
            disabled={submitting}
            onClick={() => submit(lastAttempt || 'up')}
          >
            <RefreshCw size={11} />
            重试
          </button>
        </span>
      )}
    </span>
  );
}
