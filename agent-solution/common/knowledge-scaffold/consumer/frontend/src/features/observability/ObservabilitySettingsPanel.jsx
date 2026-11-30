// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useEffect, useId, useRef, useState } from 'react';

import { authFetch } from '../../shared/api/auth.js';
import { ConfirmDialog } from '../../shared/ui/feedback.jsx';
import { FieldRow, SectionCard } from '../../shared/ui/primitives.jsx';
import { loadObservabilityConfig, saveObservabilityConfig } from './api.js';
import { notifyObservabilityStatusChanged } from './entry.js';
import {
  DEFAULT_OBSERVABILITY_CONFIG,
  capBytesLabel,
  capTriggersEviction,
  configDraftFromPayload,
  configPatch,
  formatBytes,
  formatPercent,
  validateConfigDraft,
} from './model.js';
import './observability.css';

function SwitchControl({ on, onChange, ...accessibilityProps }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={on}
      className={`obs-switch ${on ? 'is-on' : ''}`}
      onClick={() => onChange(!on)}
      {...accessibilityProps}
    >
      <span>{on ? '开' : '关'}</span>
    </button>
  );
}

function StorageUsage({ storage }) {
  if (!storage) {
    return null;
  }
  return (
    <span className="obs-muted">
      已用 {formatBytes(storage.used_bytes)}（{formatPercent(storage.usage_ratio)}）
    </span>
  );
}

const CAP_HINT = '全部工作空间 + 系统指标合计；≥ 90% 时按日期先淘汰最旧的明细、再淘汰汇总，至 < 80%';

function ConfigFields({ current, errors, retentionShortened, capLowered, storage, busy, onUpdate: update }) {
  // The input sits in a wrapper, so the row cannot describe it by itself.
  const capHintId = useId();
  return (
    <>
      <FieldRow
        label="本地观测"
        hint="关闭后：左侧「运行观测」入口对所有用户隐藏；新开始的运行停止采集（在途运行照常写完）；历史数据按保留期保留，重新开启后可查"
      >
        <SwitchControl on={current.enabled} disabled={busy} onChange={(value) => update('enabled', value)} />
      </FieldRow>
      <FieldRow label="保留天数" hint="事实与指标快照统一保留期；运行观测可查询的时间范围 = 保留期">
        <input
          type="number"
          min="1"
          disabled={busy}
          value={current.retention_days}
          onChange={(event) => update('retention_days', event.target.value)}
        />
      </FieldRow>
      {retentionShortened && !errors.retention_days && (
        <div className="obs-banner tone-warning">超出新保留期的数据将在下次清理时删除。</div>
      )}
      {errors.retention_days && <div className="obs-banner tone-error">{errors.retention_days}</div>}
      <FieldRow label="容量上限（GB）" hint={CAP_HINT}>
        <span className="obs-inline-field">
          <input
            type="number"
            min="0"
            step="any"
            aria-label="容量上限（GB）"
            aria-describedby={capHintId}
            disabled={busy}
            value={current.max_storage_gib}
            onChange={(event) => update('max_storage_gib', event.target.value)}
          />
          {!errors.max_storage_gib && capBytesLabel(current) && (
            <span className="obs-muted">即 {capBytesLabel(current)}</span>
          )}
          <StorageUsage storage={storage} />
          <span id={capHintId} hidden>{CAP_HINT}</span>
        </span>
      </FieldRow>
      {capLowered && !errors.max_storage_gib && capTriggersEviction(current, storage) && (
        <div className="obs-banner tone-warning">
          {'当前占用已达新上限的 90%，保存后下次清理时会按日期先删除最旧的明细，仍不足再删除汇总，直到低于 80%；' +
            '当天的数据不删除，超限时暂停写入明细。'}
        </div>
      )}
      {errors.max_storage_gib && <div className="obs-banner tone-error">{errors.max_storage_gib}</div>}
    </>
  );
}

function useConfig(request) {
  const [saved, setSaved] = useState(null);
  const [loadError, setLoadError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    loadObservabilityConfig(request, { signal: controller.signal })
      .then((payload) => {
        if (!controller.signal.aborted) {
          setSaved(payload);
        }
      })
      .catch((error) => {
        if (!controller.signal.aborted && error?.name !== 'AbortError') {
          setLoadError(error.message || '读取观测配置失败');
        }
      });
    return () => controller.abort();
  }, [request]);
  return { saved, setSaved, loadError };
}

// Configuration center → global → run observability (admin only). The only
// place where the global switch, retention and storage cap are edited.
export default function ObservabilitySettingsPanel({ request = authFetch }) {
  const { saved, setSaved, loadError } = useConfig(request);
  const [draft, setDraft] = useState(null);
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const outcome = useRef(null);

  if (!saved) {
    return (
      <SectionCard title="运行观测" className="obs-settings">
        <div className="empty" role={loadError ? 'alert' : 'status'}>{loadError || '加载中…'}</div>
      </SectionCard>
    );
  }
  const savedDraft = configDraftFromPayload(saved);
  const current = draft ?? savedDraft;
  const errors = validateConfigDraft(current);
  const patch = configPatch(savedDraft, current);
  const retentionShortened = Number(current.retention_days) < savedDraft.retention_days;
  const capLowered = Number(current.max_storage_gib) < savedDraft.max_storage_gib;

  // Editing again clears the outcome of the previous save.
  const edit = (next) => {
    setMessage('');
    setDraft(next);
  };
  const update = (field, value) => edit({ ...current, [field]: value });
  const submit = async () => {
    setConfirmOpen(false);
    setBusy(true);
    try {
      const payload = await saveObservabilityConfig(request, patch);
      setSaved(payload);
      setDraft(null);
      setMessage('已保存并生效');
      notifyObservabilityStatusChanged();
    } catch (error) {
      setMessage(`保存失败：${error.message}`);
    } finally {
      setBusy(false);
      // The disabled save button dropped keyboard focus: hand it to the outcome.
      if (document.activeElement === document.body) {
        outcome.current?.focus();
      }
    }
  };
  const save = () => (patch.enabled === false ? setConfirmOpen(true) : submit());

  return (
    <SectionCard
      className="obs-settings"
      title="运行观测"
      description="全局配置 · 仅管理员 · 保存后热刷新；运行观测页本身不提供配置控件"
    >
      <ConfigFields
        current={current}
        errors={errors}
        retentionShortened={retentionShortened}
        capLowered={capLowered}
        storage={saved.storage}
        busy={busy}
        onUpdate={update}
      />
      <div className="foot">
        <span className="who" ref={outcome} tabIndex={-1} role="status">{message}</span>
        <button
          className="btn"
          type="button"
          disabled={busy}
          onClick={() => edit({ ...DEFAULT_OBSERVABILITY_CONFIG })}
        >
          恢复默认
        </button>
        <button
          className="btn btn-p"
          type="button"
          disabled={busy || Object.keys(errors).length > 0 || Object.keys(patch).length === 0}
          onClick={save}
        >
          {busy ? '保存中…' : '保存'}
        </button>
      </div>
      <ConfirmDialog
        open={confirmOpen}
        title="关闭本地观测？"
        description="关闭后左侧「运行观测」入口将对所有用户隐藏，新开始的运行停止采集，在途运行照常写完；历史数据按保留期保留，重新开启后可查。"
        confirmLabel="关闭观测"
        danger
        busy={busy}
        onConfirm={submit}
        onCancel={() => setConfirmOpen(false)}
      />
    </SectionCard>
  );
}
