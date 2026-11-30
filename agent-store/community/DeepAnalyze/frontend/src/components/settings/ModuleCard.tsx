// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：空值判断统一使用严格等值；下架 Docling 模块卡片

import { useEffect, useState, useCallback } from 'react';
import {
  Cpu, HardDrive, Cloud, PauseCircle, PlayCircle, Download, Trash2,
  AlertCircle, Loader2, CheckCircle2, XCircle, FolderPlus, CheckCircle,
} from 'lucide-react';
import { api, type ModuleState, type GpuInfo } from '../../api/client';
import { useToast } from '../../hooks/useToast';
import { useConfirm } from '../../hooks/useConfirm';
import './ModuleCard.css';

export type ModuleId = 'embedding' | 'asr' | 'mineru';

interface ModuleMeta {
  label: string;
  downloadSize: string;
  defaultPort: number;
  weightsPath: string;
}

export const MODULE_META: Record<ModuleId, ModuleMeta> = {
  embedding: { label: '嵌入模型 (BGE-M3)', downloadSize: '~2.2 GB', defaultPort: 11435, weightsPath: 'data/models/bge-m3' },
  asr: { label: '语音识别 (Whisper)', downloadSize: '~150 MB', defaultPort: 9877, weightsPath: 'data/models/whisper' },
  mineru: { label: 'MinerU 解析', downloadSize: '~2.5 GB (Docker)', defaultPort: 8001, weightsPath: 'data/models/mineru' },
};

interface ModuleCardProps {
  moduleId: ModuleId;
  className?: string;
  onConfigChange?: (mode: 'local' | 'remote' | 'disabled') => void;
}

export function ModuleCard({ moduleId, className, onConfigChange }: ModuleCardProps) {
  const meta = MODULE_META[moduleId];
  const [state, setState] = useState<ModuleState | null>(null);
  const [gpu, setGpu] = useState<GpuInfo | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [showRemoteDraft, setShowRemoteDraft] = useState(false);
  const { info: toastInfo, error: toastError } = useToast();
  const confirm = useConfirm();

  const refresh = useCallback(async () => {
    try {
      const { module } = await api.getModule(moduleId);
      setState(module);
    } catch {
      // Module may not be configured yet — that's OK, render as not_installed
      setState(null);
    }
  }, [moduleId]);

  useEffect(() => {
    refresh();
    api.detectGpu().then(setGpu).catch(() => {});
  }, [refresh]);

  const persistedMode = state?.mode ?? 'disabled';
  const mode = showRemoteDraft ? 'remote' : persistedMode;
  const status = mode === 'disabled'
    ? 'disabled'
    : showRemoteDraft && persistedMode !== 'remote'
      ? 'not_installed'
      : state?.status ?? 'not_installed';

  useEffect(() => {
    if (status !== 'installing') { return; }
    const timer = window.setInterval(refresh, 3000);
    return () => window.clearInterval(timer);
  }, [status, refresh]);

  const handleInstall = async () => {
    setBusy(true);
    setError(null);
    try {
      const { module } = await api.installModule(moduleId, {
        gpuRequired: gpu?.tier === 'high',
      });
      setState(module);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleManualInstall = async () => {
    setBusy(true);
    setError(null);
    try {
      const { module } = await api.markModuleInstalled(moduleId, {
        gpuRequired: gpu?.tier === 'high',
      });
      setState(module);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleUninstall = async () => {
    const confirmed = await confirm({
      title: '卸载模块',
      message: `确定要卸载 ${meta.label} 并删除权重吗？`,
      confirmLabel: '卸载',
      cancelLabel: '取消',
      variant: 'danger',
    });
    if (!confirmed) { return; }
    setBusy(true);
    try {
      await api.uninstallModule(moduleId);
      await refresh();
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleStart = async () => {
    setBusy(true);
    try {
      const result = await api.startModule(moduleId);
      const startStatus = result.status as string | undefined;
      toastInfo(startStatus === 'installing' ? `${meta.label}部署任务已提交` : `${meta.label}已启动`);
      await refresh();
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
      toastError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleStop = async () => {
    setBusy(true);
    try {
      await api.stopModule(moduleId);
      await refresh();
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleModeChange = async (mode: 'local' | 'remote' | 'disabled') => {
    if (mode !== 'remote') {
      setShowRemoteDraft(false);
    }
    setError(null);
    if (mode === 'remote' && moduleId !== 'asr' && !state?.remoteEndpoint) {
      setShowRemoteDraft(true);
      return;
    }
    if (state?.status === 'running' && mode !== state.mode) {
      const confirmed = await confirm({
        title: '切换模块模式',
        message: `当前模块正在运行。切换到 ${mode} 模式后，新会话生效。是否继续？`,
        confirmLabel: '继续',
        cancelLabel: '取消',
        variant: 'warning',
      });
      if (!confirmed) { return; }
    }
    setBusy(true);
    try {
      const { module } = await api.updateModuleConfig(moduleId, { mode });
      setState(module);
      onConfigChange?.(module.mode);
    } catch (err: unknown) {
      if (
        mode === 'remote' &&
        err instanceof Error &&
        err.message.includes('remote endpoint is required')
      ) {
        setShowRemoteDraft(true);
        setError(null);
      } else {
        setError(err instanceof Error ? err.message : String(err));
      }
    } finally {
      setBusy(false);
    }
  };

  const handleToggleGpu = async () => {
    setBusy(true);
    try {
      const { module } = await api.updateModuleConfig(moduleId, {
        gpuRequired: !state?.gpuRequired,
      });
      setState(module);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleResetError = async () => {
    setBusy(true);
    setError(null);
    try {
      const resp = await fetch(`/api/modules/${moduleId}/reset-error`, { method: 'POST' });
      const data = await resp.json();
      if (data.module) { setState(data.module); }
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleRemoteConfigSave = async (patch: Partial<ModuleState>) => {
    setBusy(true);
    setError(null);
    try {
      const { module } = await api.updateModuleConfig(moduleId, {
        ...patch,
        mode: 'remote',
      });
      setState(module);
      await refresh();
      onConfigChange?.(module.mode);
      setShowRemoteDraft(false);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className={`module-card module-card--${status} ${className ?? ''}`}>
      <div className="module-card__header">
        <h3 className="module-card__title">{meta.label}</h3>
        <StatusBadge status={status} />
      </div>

      {error && (
        <div className="module-card__error">
          <AlertCircle size={14} /> {error}
        </div>
      )}

      <div className="module-card__mode-tabs">
        <ModeButton
          active={mode === 'local'}
          onClick={() => handleModeChange('local')}
          icon={<Cpu size={14} />}
          label={moduleId === 'mineru' ? '服务器内置 MinerU' : '本地部署'}
        />
        <ModeButton
          active={mode === 'remote'}
          onClick={() => handleModeChange('remote')}
          icon={<Cloud size={14} />}
          label={moduleId === 'mineru' ? '外部 MinerU API' : '远端 API'}
        />
        <ModeButton
          active={mode === 'disabled'}
          onClick={() => handleModeChange('disabled')}
          icon={<PauseCircle size={14} />}
          label="禁用"
        />
      </div>

      <div className="module-card__body">
        {mode === 'local' && (
          <LocalSection
            state={state}
            meta={meta}
            isMinerU={moduleId === 'mineru'}
            gpu={gpu}
            busy={busy}
            status={status}
            weightsPath={meta.weightsPath}
            onInstall={handleInstall}
            onManualInstall={handleManualInstall}
            onUninstall={handleUninstall}
            onStart={handleStart}
            onStop={handleStop}
            onToggleGpu={handleToggleGpu}
            onResetError={handleResetError}
          />
        )}

        {(mode === 'remote' || showRemoteDraft) && (
          <RemoteSection
            state={state}
            moduleId={moduleId}
            busy={busy}
            onSave={handleRemoteConfigSave}
          />
        )}

        {mode === 'disabled' && !showRemoteDraft && (
          <div className="module-card__disabled-note">
            此模块已禁用。{moduleId === 'mineru' ? '切换到&ldquo;服务器内置 MinerU&rdquo;或&ldquo;外部 MinerU API&rdquo;以启用。' : '切换到&ldquo;本地部署&rdquo;或&ldquo;远端 API&rdquo;以启用。'}
          </div>
        )}
      </div>

    </div>
  );
}
function StatusBadge({ status }: { status: string }) {
  const map = {
    not_installed: { color: 'gray', icon: <PauseCircle size={12} />, text: '未安装' },
    installing: { color: 'yellow', icon: <Loader2 size={12} className="spin" />, text: '安装中' },
    installed: { color: 'gray', icon: <CheckCircle2 size={12} />, text: '已就绪' },
    running: { color: 'green', icon: <PlayCircle size={12} />, text: '运行中' },
    error: { color: 'red', icon: <XCircle size={12} />, text: '错误' },
    disabled: { color: 'gray', icon: <PauseCircle size={12} />, text: '已禁用' },
  } as const;
  const cfg = map[status as ModuleState['status']] ?? {
    color: 'gray',
    icon: <AlertCircle size={12} />,
    text: status || 'unknown',
  };
  return (
    <span className={`module-card__badge module-card__badge--${cfg.color}`}>
      {cfg.icon} {cfg.text}
    </span>
  );
}

function ModeButton({ active, onClick, icon, label }: {
  active: boolean;
  onClick: () => void;
  icon: React.ReactNode;
  label: string;
}) {
  return (
    <button
      type="button"
      className={`module-card__mode-btn ${active ? 'active' : ''}`}
      onClick={onClick}
    >
      {icon} {label}
    </button>
  );
}

function LocalSection({
  state, meta, gpu, busy, status, isMinerU, onInstall, onManualInstall, onUninstall, onStart, onStop, onToggleGpu, onResetError,
}: {
  state: ModuleState | null;
  meta: ModuleMeta;
  gpu: GpuInfo | null;
  busy: boolean;
  status: ModuleState['status'];
  isMinerU: boolean;
  weightsPath: string;
  onInstall: () => void;
  onManualInstall: () => void;
  onUninstall: () => void;
  onStart: () => void;
  onStop: () => void;
  onToggleGpu: () => void;
  onResetError: () => void;
}) {
  const [showManual, setShowManual] = useState(false);
  const mineruImage = state?.gpuRequired ? 'da/mineru:0.7.6-gpu' : 'da/mineru:0.7.6-cpu';

  if (status === 'not_installed') {
    return (
      <div className="module-card__local">
        {!showManual ? (
          <>
            <div className="module-card__info-row">
              <HardDrive size={14} /> {isMinerU ? '镜像版本' : '下载大小'}: <strong>{isMinerU ? mineruImage : meta.downloadSize}</strong>
            </div>
            {gpu && (
              <div className="module-card__info-row">
                <Cpu size={14} /> 检测到 GPU: <strong>{gpu.deviceName ?? 'Unknown'}</strong> ({gpu.vramMB} MB)
              </div>
            )}
            <div className="module-card__actions">
              <button className="btn btn-primary" onClick={onInstall} disabled={busy}>
                <Download size={14} /> {isMinerU ? '部署镜像' : '下载部署'}
              </button>
            {!isMinerU && (
                <button className="btn btn-secondary" onClick={() => setShowManual(true)}>
                <FolderPlus size={14} /> 手动拷贝
                </button>
              )}
            </div>
          </>
        ) : (
          <>
            <div className="module-card__info-row">
              <FolderPlus size={14} /> 手动部署说明：
            </div>
            <div className="module-card__manual-hint">
              <p>1. 手动将模型权重文件放到以下目录：</p>
              <code>{meta.weightsPath}/</code>
              <p>2. 确认文件已就位后，点击下方按钮标记为已安装。</p>
              <p style={{ fontSize: '0.85em', opacity: 0.7 }}>
                MinerU: 使用 Docker 镜像，无需手动拷贝
              </p>
            </div>
            <div className="module-card__actions">
              <button className="btn btn-primary" onClick={onManualInstall} disabled={busy}>
                <CheckCircle size={14} /> 标记为已安装
              </button>
              <button className="btn btn-secondary" onClick={() => setShowManual(false)}>
                返回
              </button>
            </div>
          </>
        )}
      </div>
    );
  }

  if (status === 'installing') {
    return (
      <div className="module-card__local">
        <div className="module-card__progress">
          <Loader2 size={14} className="spin" /> {isMinerU ? '部署中…' : '下载中…'}
        </div>
      </div>
    );
  }

  return (
    <div className="module-card__local">
      <div className="module-card__info-row">
        <HardDrive size={14} /> {isMinerU ? '镜像版本' : '权重路径'}: <code>{isMinerU ? mineruImage : (state?.weightsPath ?? '-')}</code>
      </div>
      {!isMinerU && state?.weightsSizeMb !== null && state?.weightsSizeMb !== undefined && (
        <div className="module-card__info-row">
          占用空间: <strong>{state.weightsSizeMb} MB</strong>
        </div>
      )}
      <div className="module-card__info-row">
        GPU 模式:
        <button
          className={`btn btn-sm ${state?.gpuRequired ? 'btn-gpu-active' : 'btn-gpu-inactive'}`}
          onClick={onToggleGpu}
          disabled={busy || status === 'running'}
          title={status === 'running' ? '请先停止服务再切换 GPU 模式' : '点击切换 CPU/GPU'}
        >
          {state?.gpuRequired ? (
            <><Cpu size={12} /> GPU 已启用</>
          ) : (
            <><Cpu size={12} /> CPU 模式（点击启用 GPU）</>
          )}
        </button>
        {gpu && !state?.gpuRequired && (
          <span style={{ fontSize: '0.85em', opacity: 0.7, marginLeft: '4px' }}>
            检测到: {gpu.deviceName ?? 'GPU'}
          </span>
        )}
      </div>
      {state?.lastError && (
        <div className="module-card__error-row">
          <AlertCircle size={14} /> {state.lastError}
          <button
            className="btn btn-secondary btn-sm"
            onClick={onResetError}
            disabled={busy}
            style={{ marginLeft: 'auto', flexShrink: 0 }}
          >
            清除错误
          </button>
        </div>
      )}
      <div className="module-card__actions">
        {status === 'running' ? (
          <button className="btn btn-stop" onClick={onStop} disabled={busy}>
            <PauseCircle size={14} /> 停止
          </button>
        ) : (
          <button className="btn btn-primary" onClick={onStart} disabled={busy}>
            <PlayCircle size={14} /> 启动
          </button>
        )}
        <button className="btn btn-secondary" onClick={onUninstall} disabled={busy}>
          <Trash2 size={14} /> 卸载
        </button>
      </div>
    </div>
  );
}

function RemoteSection({
  state, moduleId, busy, onSave,
}: {
  state: ModuleState | null;
  moduleId: ModuleId;
  busy: boolean;
  onSave: (patch: Partial<ModuleState>) => void;
}) {
  const saveLabel = moduleId === 'mineru' ? '保存并启用外部 MinerU API' : '保存并启用远端 API';
  const [endpoint, setEndpoint] = useState(state?.remoteEndpoint ?? '');
  const [apiKey, setApiKey] = useState(state?.remoteApiKey ?? '');

  useEffect(() => {
    setEndpoint(state?.remoteEndpoint ?? '');
    setApiKey(state?.remoteApiKey ?? '');
  }, [state?.remoteEndpoint, state?.remoteApiKey]);

  if (moduleId === 'asr') {
    return (
      <div className="module-card__remote">
        <span>远端 ASR 使用下方已绑定的 ASR Provider。</span>
      </div>
    );
  }

  return (
    <div className="module-card__remote">
      <label className="module-card__field">
        <span>Endpoint</span>
        <input
          type="text"
          value={endpoint}
          onChange={(e) => setEndpoint(e.target.value)}
          placeholder="https://api.example.com/v1"
        />
      </label>
      <label className="module-card__field">
        <span>API Key</span>
        <input
          type="password"
          value={apiKey}
          onChange={(e) => setApiKey(e.target.value)}
          placeholder="sk-…"
        />
      </label>
      <button
        className="btn btn-primary"
        onClick={() => onSave({ remoteEndpoint: endpoint, remoteApiKey: apiKey })}
        disabled={busy || !endpoint.trim()}
      >
        {saveLabel}
      </button>
    </div>
  );
}
