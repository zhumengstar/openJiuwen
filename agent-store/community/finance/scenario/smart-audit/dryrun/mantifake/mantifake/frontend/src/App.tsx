import { useState, useEffect, useRef } from 'react';
import { UploadZone } from './components/UploadZone';
import { MultiTabDashboard } from './components/MultiTabDashboard';
import { HistoryGrid } from './components/HistoryGrid';
import { SettingsModal } from './components/SettingsModal';
import { ScenarioConfigModal } from './components/ScenarioConfigModal';
import { SmokeTestDashboard } from './components/SmokeTestDashboard';
import { ConfirmDialog } from './components/ConfirmDialog';
import type { TaskState, FileAnalysisState, HistoryRecord, RoutingScenario } from './types';
import './index.css';

function App() {
  const [theme, setTheme] = useState('light');
  const [scenarios, setScenarios] = useState<RoutingScenario[]>([]);
  const [activeScenario, setActiveScenario] = useState<string>('');
  const [enableOfficialVerify, setEnableOfficialVerify] = useState(false);
  const [enableLlmJudgement, setEnableLlmJudgement] = useState(true);
  const [detectorCount, setDetectorCount] = useState({ ready: 0, total: 0 });
  const [history, setHistory] = useState<HistoryRecord[]>([]);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [isSettingsOpen, setIsSettingsOpen] = useState(false);
  const [scenarioConfigOpen, setScenarioConfigOpen] = useState<RoutingScenario | null>(null);
  const [addScenarioOpen, setAddScenarioOpen] = useState(false);
  const [newScenarioName, setNewScenarioName] = useState('');
  const [newScenarioDesc, setNewScenarioDesc] = useState('');
  const [addScenarioError, setAddScenarioError] = useState('');
  const [addScenarioSaving, setAddScenarioSaving] = useState(false);
  const [activeTab, setActiveTab] = useState<'forensics' | 'history' | 'smoketest'>('forensics');
  const [taskView, setTaskView] = useState<'forensics' | 'history' | null>(null);
  const [toast, setToast] = useState<{message: string, type: 'success' | 'error'} | null>(null);

  const [taskState, setTaskState] = useState<TaskState | null>(null);

  const showToast = (message: string, type: 'success' | 'error' = 'success') => {
    setToast({ message, type });
    setTimeout(() => setToast(null), 3000);
  };

  // 自定义确认弹窗（Promise 化），替代浏览器原生 window.confirm
  const [confirmState, setConfirmState] = useState<{
    message: string;
    danger: boolean;
    resolve: (ok: boolean) => void;
  } | null>(null);

  const askConfirm = (message: string, danger = false): Promise<boolean> => {
    return new Promise<boolean>(resolve => {
      setConfirmState({ message, danger, resolve });
    });
  };

  const closeConfirm = (ok: boolean) => {
    confirmState?.resolve(ok);
    setConfirmState(null);
  };

  // Reference for the queue processing to avoid stale closures
  const taskStateRef = useRef<TaskState | null>(null);
  taskStateRef.current = taskState;

  useEffect(() => {
    // Load initial data
    const savedTheme = localStorage.getItem('theme') || 'light';
    setTheme(savedTheme);
    document.documentElement.setAttribute('data-theme', savedTheme);

    fetch('/api/routing_strategies')
      .then(res => res.json())
      .then(data => {
        setScenarios(data.scenarios || []);
        if (data.scenarios && data.scenarios.length > 0) {
          setActiveScenario(data.scenarios[0].id);
        }
      })
      .catch(console.error);

    fetch('/api/detectors')
      .then(res => res.json())
      .then(data => {
        setDetectorCount({
          ready: data.filter((d: any) => d.ready).length,
          total: data.length
        });
      })
      .catch(console.error);

    loadHistory();
  }, []);

  const loadScenarios = () => {
    fetch('/api/routing_strategies')
      .then(res => res.json())
      .then(data => {
        const list = data.scenarios || [];
        setScenarios(list);
        // 若当前选中场景被删除，回退到第一个
        if (list.length > 0 && !list.find((s: RoutingScenario) => s.id === activeScenario)) {
          setActiveScenario(list[0].id);
        }
      })
      .catch(console.error);
  };

  const handleAddScenario = async () => {
    const name = newScenarioName.trim();
    if (!name) {
      setAddScenarioError('场景名称不能为空');
      return;
    }
    setAddScenarioSaving(true);
    setAddScenarioError('');
    try {
      const res = await fetch('/api/scenarios', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name, description: newScenarioDesc.trim() })
      });
      const data = await res.json();
      if (!res.ok) {
        setAddScenarioError(data.message || '创建失败');
        return;
      }
      await loadScenarios();
      const newId = data?.scenario?.id;
      if (newId) setActiveScenario(newId);
      setAddScenarioOpen(false);
      setNewScenarioName('');
      setNewScenarioDesc('');
      showToast(`场景「${name}」已创建`, 'success');
    } catch (e: any) {
      setAddScenarioError(e.message || '网络异常');
    } finally {
      setAddScenarioSaving(false);
    }
  };

  const handleDeleteScenario = async (scenario: RoutingScenario) => {
    const ok = await askConfirm(`确定要删除场景「${scenario.name}」吗？该场景的独立配置也将一并删除。`, true);
    if (!ok) return;
    try {
      const res = await fetch(`/api/scenarios/${scenario.id}`, { method: 'DELETE' });
      if (!res.ok) {
        const data = await res.json();
        showToast(data.message || '删除失败', 'error');
        return;
      }
      await loadScenarios();
      showToast(`场景「${scenario.name}」已删除`, 'success');
    } catch (e: any) {
      showToast(e.message || '网络异常', 'error');
    }
  };

  const loadHistory = () => {
    setHistoryLoading(true);
    fetch('/api/history?t=' + Date.now())
      .then(res => res.json())
      .then(data => {
        setHistory(data);
      })
      .catch(console.error)
      .finally(() => setHistoryLoading(false));
  };

  const loadAllHistory = () => {
    setHistoryLoading(true);
    fetch('/api/history?all=1&t=' + Date.now())
      .then(res => res.json())
      .then(data => {
        setHistory(data);
      })
      .catch(console.error)
      .finally(() => setHistoryLoading(false));
  };

  const toggleTheme = () => {
    const next = theme === 'dark' ? 'light' : 'dark';
    setTheme(next);
    document.documentElement.setAttribute('data-theme', next);
    localStorage.setItem('theme', next);
  };

  const handleFilesSelected = (files: File[]) => {
    const taskId = 'task-' + Math.random().toString(36).substring(2, 11);
    
    const newFiles: FileAnalysisState[] = files.map(file => ({
      fileId: 'file-' + Math.random().toString(36).substring(2, 11),
      file,
      previewUrl: URL.createObjectURL(file),
      status: 'pending',
      progressMsg: '等待排队...',
      stepTimings: []
    }));

    if (!taskState) {
      setTaskState({
        taskId,
        files: newFiles,
        currentFileIndex: 0
      });
      setTaskView(activeTab === 'history' ? 'history' : 'forensics');
    } else {
      setTaskState(prev => prev ? {
        ...prev,
        files: [...prev.files, ...newFiles]
      } : null);
    }
  };

  useEffect(() => {
    // Queue processor
    if (!taskState) return;

    const pendingIndex = taskState.files.findIndex(f => f.status === 'pending');
    const isAnyAnalyzing = taskState.files.some(f => f.status === 'analyzing' || f.status === 'uploading');

    if (pendingIndex !== -1 && !isAnyAnalyzing) {
      processFile(pendingIndex);
    }
  }, [taskState]);

  const processFile = async (index: number) => {
    if (!taskStateRef.current) return;
    const fileState = taskStateRef.current.files[index];
    const taskId = taskStateRef.current.taskId; // use task id for backend grouping if needed, but per-file is safer for API
    
    // Update status to uploading
    setTaskState(prev => {
      if (!prev) return prev;
      const newFiles = [...prev.files];
      newFiles[index] = { ...newFiles[index], status: 'uploading', progressMsg: '正在上传...', lastStepStartTime: Date.now() };
      return { ...prev, files: newFiles };
    });

    const formData = new FormData();
    formData.append('image', fileState.file);
    formData.append('scenario_id', activeScenario);
    formData.append('enable_official_verify', enableOfficialVerify.toString());
    formData.append('enable_llm_judgement', enableLlmJudgement.toString());
    const singleTaskId = `sub-${taskId}-${index}`;
    formData.append('task_id', singleTaskId);
    formData.append('batch_id', taskId);

    // Start progress polling
    const progressInterval = setInterval(async () => {
      try {
        const res = await fetch(`/api/progress?task_id=${singleTaskId}`);
        const data = await res.json();
        if (data && data.total > 0) {
          setTaskState(prev => {
            if (!prev) return prev;
            const currentFile = prev.files[index];
            const newMsg = `[${data.current}/${data.total}] ${data.message}`;
            
            let updatedTimings = [...currentFile.stepTimings];
            let lastStartTime = currentFile.lastStepStartTime || Date.now();
            
            if (newMsg !== currentFile.progressMsg && data.message !== '正在处理' && data.message !== '') {
               const duration = ((Date.now() - lastStartTime) / 1000).toFixed(1);
               updatedTimings.push({ step: currentFile.progressMsg.replace(/\[\d+\/\d+\]\s*/, ''), duration });
               lastStartTime = Date.now();
            }

            const newFiles = [...prev.files];
            newFiles[index] = {
              ...currentFile,
              status: 'analyzing',
              progressMsg: newMsg,
              stepTimings: updatedTimings,
              lastStepStartTime: lastStartTime,
              pipelineMode: (data.judgement_mode as 'parallel' | 'serial') || currentFile.pipelineMode,
              pipelineSteps: data.pipeline_steps || currentFile.pipelineSteps,
            };
            return { ...prev, files: newFiles };
          });
        }
      } catch (e) {}
    }, 500);

    try {
      const res = await fetch('/api/detect', { method: 'POST', body: formData });
      clearInterval(progressInterval);
      const data = await res.json();
      
      setTaskState(prev => {
        if (!prev) return prev;
        const newFiles = [...prev.files];
        if (data.error) {
          newFiles[index] = { ...newFiles[index], status: 'error', error: data.error };
        } else {
          // 从响应中提取 saved filename（格式：/api/uploads/xxxxxxxx.jpg -> xxxxxxxx.jpg）
          const savedFilename = data.image_url ? data.image_url.split('/').pop() : undefined;
          // 完成时把所有 pending/running 的 pipeline_steps 强制标为 done（progress_store 完成后被弹出，最后一次轮询可能漏掉 summary=done）
          const completedMode: 'parallel' | 'serial' =
            (newFiles[index].pipelineMode) ||
            (data.judgement_mode === 'serial' ? 'serial' : 'parallel');
          const completedSteps = (newFiles[index].pipelineSteps || []).map(s => ({
            ...s,
            status: (s.status === 'skipped' ? 'skipped' : 'done') as 'done' | 'skipped',
          }));
          newFiles[index] = {
            ...newFiles[index],
            status: 'completed',
            resultData: data,
            savedFilename,
            pipelineMode: completedMode,
            pipelineSteps: completedSteps,
          };
        }
        return { ...prev, files: newFiles };
      });
      
      loadHistory(); // Reload history after each file completes
    } catch (e: any) {
      clearInterval(progressInterval);
      setTaskState(prev => {
        if (!prev) return prev;
        const newFiles = [...prev.files];
        newFiles[index] = { ...newFiles[index], status: 'error', error: e.message || '请求失败' };
        return { ...prev, files: newFiles };
      });
    }
  };

  const isAnyProcessing = taskState?.files.some(f => f.status === 'analyzing' || f.status === 'uploading');

  const handleRetryFile = (index: number) => {
    setTaskState(prev => {
      if (!prev) return prev;
      const fileState = prev.files[index];
      // 如果之前上传成功过（有 savedFilename），则通过 detect_by_path 重试，避免浏览器临时文件失效问题
      if (fileState.savedFilename || fileState.resultData?.image_url) {
        const savedFilename = fileState.savedFilename || (fileState.resultData?.image_url ? fileState.resultData.image_url.split('/').pop() : undefined);
        const taskId = `sub-${prev.taskId}-${index}-retry`;
        const newFiles = [...prev.files];
        newFiles[index] = { ...fileState, status: 'analyzing', error: undefined, progressMsg: '正在重试（复用已上传图片）...', stepTimings: [], resultData: undefined, lastStepStartTime: Date.now() };
        const updatedState = { ...prev, files: newFiles };
        // 异步发起请求，不阻塞状态更新
        setTimeout(() => {
          // 增加进度轮询
          const progressInterval = setInterval(async () => {
            try {
              const res = await fetch(`/api/progress?task_id=${taskId}`);
              const data = await res.json();
              if (data && data.total > 0) {
                setTaskState(cur => {
                  if (!cur) return cur;
                  const currentFile = cur.files[index];
                  const newMsg = `[${data.current}/${data.total}] ${data.message}`;
                  
                  let updatedTimings = [...currentFile.stepTimings];
                  let lastStartTime = currentFile.lastStepStartTime || Date.now();
                  
                  if (newMsg !== currentFile.progressMsg && data.message !== '正在处理' && data.message !== '') {
                     const duration = ((Date.now() - lastStartTime) / 1000).toFixed(1);
                     updatedTimings.push({ step: currentFile.progressMsg.replace(/\[\d+\/\d+\]\s*/, ''), duration });
                     lastStartTime = Date.now();
                  }

                  const newFiles = [...cur.files];
                  newFiles[index] = {
                    ...currentFile,
                    status: 'analyzing',
                    progressMsg: newMsg,
                    stepTimings: updatedTimings,
                    lastStepStartTime: lastStartTime,
                    pipelineMode: (data.judgement_mode as 'parallel' | 'serial') || currentFile.pipelineMode,
                    pipelineSteps: data.pipeline_steps || currentFile.pipelineSteps,
                  };
                  return { ...cur, files: newFiles };
                });
              }
            } catch (e) {}
          }, 500);

          fetch('/api/detect_by_path', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              saved_filename: savedFilename,
              original_filename: fileState.file.name,
              scenario_id: activeScenario,
              enable_official_verify: enableOfficialVerify,
              enable_llm_judgement: enableLlmJudgement,
              task_id: taskId,
              batch_id: prev.taskId,
            })
          }).then(r => r.json()).then(data => {
            clearInterval(progressInterval);
            setTaskState(cur => {
              if (!cur) return cur;
              const updated = [...cur.files];
              if (data.error) {
                updated[index] = { ...updated[index], status: 'error', error: data.error };
              } else {
                const sf = data.image_url ? data.image_url.split('/').pop() : savedFilename;
                const completedModeRetry: 'parallel' | 'serial' =
                  (updated[index].pipelineMode) ||
                  (data.judgement_mode === 'serial' ? 'serial' : 'parallel');
                const completedStepsRetry = (updated[index].pipelineSteps || []).map(s => ({
                  ...s,
                  status: (s.status === 'skipped' ? 'skipped' : 'done') as 'done' | 'skipped',
                }));
                updated[index] = {
                  ...updated[index],
                  status: 'completed',
                  resultData: data,
                  savedFilename: sf,
                  pipelineMode: completedModeRetry,
                  pipelineSteps: completedStepsRetry,
                };
              }
              return { ...cur, files: updated };
            });
            loadHistory();
          }).catch(e => {
            clearInterval(progressInterval);
            setTaskState(cur => {
              if (!cur) return cur;
              const updated = [...cur.files];
              updated[index] = { ...updated[index], status: 'error', error: e.message || '重试失败' };
              return { ...cur, files: updated };
            });
          });
        }, 0);
        return updatedState;
      }
      // 没有 savedFilename 说明从未上传成功过，走普通的 pending 重新排队
      const newFiles = [...prev.files];
      newFiles[index] = { ...newFiles[index], status: 'pending', error: undefined, progressMsg: '等待排队...', stepTimings: [], resultData: undefined };
      return { ...prev, files: newFiles };
    });
  };

  const handleRetryAll = () => {
    setTaskState(prev => {
      if (!prev) return prev;
      const newFiles = prev.files.map(f => {
        if (f.status === 'error' || f.status === 'completed') {
          return { ...f, status: 'pending' as const, error: undefined, progressMsg: '等待排队...', stepTimings: [], resultData: undefined };
        }
        return f;
      });
      return { ...prev, files: newFiles };
    });
  };

  const handleDeleteHistory = async (groupId: string) => {
    const ok = await askConfirm(
      '确认删除这组检测记录吗？\n若是批量检测，将同时删除该批次下的所有图片记录，且不可恢复。',
      true
    );
    if (!ok) return;
    try {
      const res = await fetch(`/api/history/${groupId}`, { method: 'DELETE' });
      if (res.ok) {
        loadHistory();
        showToast('检测记录已成功删除', 'success');
      } else {
        console.error('Failed to delete history');
        showToast('删除失败，请重试', 'error');
      }
    } catch (e) {
      console.error(e);
      showToast('删除时发生网络错误', 'error');
    }
  };

  const handleDeleteFile = async (index: number) => {
    if (!taskState) return;
    const fileState = taskState.files[index];
    const recordId = fileState?.resultData?.id;
    if (!recordId) {
      showToast('无法删除：该记录尚未持久化或缺少 ID', 'error');
      return;
    }
    const filename = fileState?.file?.name || '该图';
    const ok = await askConfirm(
      `确认删除「${filename}」的检测记录吗？\n该操作将同时删除磁盘上的存档，且不可恢复。`,
      true
    );
    if (!ok) return;
    try {
      const res = await fetch(`/api/history/${recordId}`, { method: 'DELETE' });
      if (res.ok) {
        // 从当前任务面板移除该文件
        setTaskState(prev => {
          if (!prev) return prev;
          const newFiles = prev.files.filter((_, i) => i !== index);
          if (newFiles.length === 0) return null; // 全删完则回到上传区/历史列表
          const newIndex = Math.min(prev.currentFileIndex, newFiles.length - 1);
          return { ...prev, files: newFiles, currentFileIndex: newIndex };
        });
        if (taskState && taskState.files.length === 1) {
          setTaskView(null);
        }
        loadHistory();
        showToast('已删除该图记录', 'success');
      } else {
        showToast('删除失败，请重试', 'error');
      }
    } catch (e) {
      console.error(e);
      showToast('删除时发生网络错误', 'error');
    }
  };

  return (
    <>
      {toast && (
        <div style={{
          position: 'fixed',
          top: '24px',
          left: '50%',
          transform: 'translateX(-50%)',
          background: toast.type === 'success' ? '#3fb950' : '#f85149',
          color: '#fff',
          padding: '10px 20px',
          borderRadius: '8px',
          boxShadow: '0 4px 12px rgba(0,0,0,0.15)',
          zIndex: 9999,
          fontSize: '14px',
          fontWeight: 600,
          display: 'flex',
          alignItems: 'center',
          gap: '8px',
          transition: 'all 0.3s ease-in-out'
        }}>
          <span>{toast.type === 'success' ? '✅' : '❌'}</span>
          {toast.message}
        </div>
      )}

      <header className="header">
        <div className="header-left">
          <div className="logo">M</div>
          <h1><span className="text-m">M</span>AntiFake <span style={{fontSize: '14px', color: 'var(--text-secondary)', fontWeight: 'normal', marginLeft: '8px'}}>v0.75</span> <span>/ 鉴伪操练场</span></h1>
          <span className="header-badge" style={{ marginLeft: '12px' }}>
            {detectorCount.ready}/{detectorCount.total} 模型就绪
          </span>
        </div>
        <div className="header-right">
          <button className="btn btn-ghost" onClick={() => setIsSettingsOpen(true)} style={{ padding: '8px 12px', fontSize: '13px' }}>
            ⚙️ 主系统设置
          </button>
          <button className="btn btn-ghost" onClick={toggleTheme} style={{ padding: '8px', borderRadius: '50%' }}>
            {theme === 'dark' ? '☀️' : '🌙'}
          </button>
        </div>
      </header>

      <main className="main" style={{ marginTop: '32px' }}>
        <div className="tabs">
          <button
            className={`tab-btn ${activeTab === 'forensics' ? 'active' : ''}`}
            onClick={() => {
              setActiveTab('forensics');
              loadHistory();
            }}
          >批量取证</button>
          <button
            className={`tab-btn ${activeTab === 'history' ? 'active' : ''}`}
            onClick={() => {
              setActiveTab('history');
              loadHistory();
            }}
          >检测历史</button>
          <button
            className={`tab-btn ${activeTab === 'smoketest' ? 'active' : ''}`}
            onClick={() => setActiveTab('smoketest')}
          >🧪 测试集评测</button>
        </div>

        <div className={`tab-content ${activeTab === 'smoketest' ? 'active' : ''}`}>
          <SmokeTestDashboard
            activeScenario={activeScenario}
            enableLlmJudgement={enableLlmJudgement}
          />
        </div>

        <div className={`tab-content ${activeTab === 'history' ? 'active' : ''}`}>
          {taskState && taskView === 'history' ? (
            <MultiTabDashboard
              taskState={taskState}
              scenarios={scenarios}
              activeScenarioName={scenarios.find(s => s.id === activeScenario)?.name}
              onTabSwitch={(idx) => setTaskState(prev => prev ? { ...prev, currentFileIndex: idx } : null)}
              onAddMore={() => {
                const input = document.createElement('input');
                input.type = 'file';
                input.multiple = true;
                input.accept = 'image/*';
                input.onchange = (e: any) => {
                  if (e.target.files?.length > 0) {
                    handleFilesSelected(Array.from(e.target.files));
                  }
                };
                input.click();
              }}
              onNewAnalysis={() => {
                // 历史视图下：跳转至批量取证页签，清空当前任务
                setTaskState(null);
                setTaskView(null);
                setActiveTab('forensics');
                window.scrollTo({ top: 0, behavior: 'smooth' });
              }}
              onBackToList={() => {
                // 返回检测历史列表
                setTaskState(null);
                setTaskView(null);
                loadHistory();
                window.scrollTo({ top: 0, behavior: 'smooth' });
              }}
              onRetryFile={handleRetryFile}
              onRetryAll={handleRetryAll}
              onDeleteFile={handleDeleteFile}
            />
          ) : (
            <HistoryGrid
              history={history}
              loading={historyLoading}
              onLoadAll={loadAllHistory}
              onDelete={handleDeleteHistory}
              onSelect={(groupId, records) => {
                setTaskState({
                  taskId: groupId || 'history-' + Math.random().toString(36).substring(2, 9),
                  files: records.map(r => ({
                    fileId: r.id || 'history-file',
                    file: new File([""], r.filename || "history_image", { type: "image/jpeg" }),
                    previewUrl: r.image_url || '',
                    status: 'completed' as const,
                    progressMsg: '加载历史记录完成',
                    stepTimings: [{ step: '总耗时', duration: ((r.elapsed_ms || 0) / 1000).toFixed(1) }],
                    resultData: r,
                    savedFilename: r.image_url ? r.image_url.split('/').pop() : undefined
                  })),
                  currentFileIndex: 0
                });
                setTaskView('history');
                window.scrollTo({ top: 0, behavior: 'smooth' });
              }}
            />
          )}
        </div>

        <div className={`tab-content ${activeTab === 'forensics' ? 'active' : ''}`}>
          <div className="controls-bar">
            <div className="form-group" style={{ display: 'flex', alignItems: 'flex-end', gap: '6px', flexWrap: 'wrap' }}>
              <div>
                <label>选择分析场景:</label>
                <select value={activeScenario} onChange={e => setActiveScenario(e.target.value)}>
                  {scenarios.map(s => <option key={s.id} value={s.id}>{s.name}</option>)}
                </select>
              </div>
              <button
                className="btn btn-ghost"
                style={{ padding: '8px 12px', fontSize: '13px', whiteSpace: 'nowrap' }}
                onClick={() => {
                  const sc = scenarios.find(s => s.id === activeScenario);
                  if (sc) setScenarioConfigOpen(sc);
                }}
                disabled={!activeScenario}
                title="为当前场景设置独立配置"
              >
                场景配置
              </button>
              <button
                className="btn btn-ghost"
                style={{ padding: '8px 12px', fontSize: '13px', whiteSpace: 'nowrap' }}
                onClick={() => setAddScenarioOpen(true)}
                title="新增分析场景"
              >
                新建场景
              </button>
              {activeScenario && scenarios.find(s => s.id === activeScenario) && (
                <button
                  className="btn btn-ghost"
                  style={{ padding: '8px 12px', fontSize: '13px', whiteSpace: 'nowrap', color: 'var(--red)' }}
                  onClick={() => {
                    const sc = scenarios.find(s => s.id === activeScenario);
                    if (sc) handleDeleteScenario(sc);
                  }}
                  title="删除当前场景"
                >
                  删除场景
                </button>
              )}
            </div>
            <div style={{ display: 'flex', gap: '24px' }}>
              <label style={{ display: 'flex', alignItems: 'center', gap: '6px', fontSize: '13px', cursor: 'pointer' }}>
                <input type="checkbox" checked={enableOfficialVerify} onChange={e => setEnableOfficialVerify(e.target.checked)} />
                ✅ 启用官方底层查验
              </label>
              <label style={{ display: 'flex', alignItems: 'center', gap: '6px', fontSize: '13px', cursor: 'pointer' }}>
                <input type="checkbox" checked={enableLlmJudgement} onChange={e => setEnableLlmJudgement(e.target.checked)} />
                启用大模型综合研判
              </label>
            </div>
          </div>

          {(!taskState || taskView !== 'forensics') && (
            <UploadZone onFilesSelected={handleFilesSelected} disabled={isAnyProcessing} />
          )}

          {taskState && taskView === 'forensics' && (
            <MultiTabDashboard
              taskState={taskState}
              scenarios={scenarios}
              activeScenarioName={scenarios.find(s => s.id === activeScenario)?.name}
              onTabSwitch={(idx) => setTaskState(prev => prev ? { ...prev, currentFileIndex: idx } : null)}
              onAddMore={() => {
                const input = document.createElement('input');
                input.type = 'file';
                input.multiple = true;
                input.accept = 'image/*';
                input.onchange = (e: any) => {
                  if (e.target.files?.length > 0) {
                    handleFilesSelected(Array.from(e.target.files));
                  }
                };
                input.click();
              }}
              onNewAnalysis={() => {
                // 清空当前任务，回到上传区，开始新的检测
                setTaskState(null);
                setTaskView(null);
                window.scrollTo({ top: 0, behavior: 'smooth' });
              }}
              onRetryFile={handleRetryFile}
              onRetryAll={handleRetryAll}
              onDeleteFile={handleDeleteFile}
            />
          )}
        </div>
      </main>

      {isSettingsOpen && (
        <SettingsModal
          onClose={() => setIsSettingsOpen(false)}
          onSave={() => {}}
        />
      )}

      {scenarioConfigOpen && (
        <ScenarioConfigModal
          scenario={scenarioConfigOpen}
          onClose={() => setScenarioConfigOpen(null)}
          onSaved={() => {
            // 场景配置已保存，无需额外操作
          }}
        />
      )}

      {addScenarioOpen && (
        <div className="modal-overlay active" style={{ display: 'flex' }}>
          <div className="modal-content active" style={{ maxWidth: '480px' }}>
            <div className="modal-header">
              <div style={{ fontSize: '18px', fontWeight: '600' }}>新建分析场景</div>
            </div>
            <div className="modal-body" style={{ paddingTop: '20px' }}>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>场景名称</label>
                <input
                  type="text"
                  value={newScenarioName}
                  onChange={e => setNewScenarioName(e.target.value)}
                  placeholder="例如：电子发票 v2"
                  style={{ width: '100%' }}
                />
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>描述 <span style={{ color: 'var(--text-muted)', fontSize: '12px' }}>(可选)</span></label>
                <textarea
                  value={newScenarioDesc}
                  onChange={e => setNewScenarioDesc(e.target.value)}
                  placeholder="场景用途说明"
                  style={{ width: '100%', minHeight: '60px', resize: 'vertical' }}
                />
              </div>
              {addScenarioError && (
                <div style={{ color: 'var(--red)', fontSize: '13px', marginBottom: '12px' }}>{addScenarioError}</div>
              )}
            </div>
            <div className="modal-footer" style={{ display: 'flex', justifyContent: 'flex-end', gap: '8px', marginTop: '16px' }}>
              <button className="btn btn-ghost" onClick={() => { setAddScenarioOpen(false); setAddScenarioError(''); }}>取消</button>
              <button className="btn btn-primary" onClick={handleAddScenario} disabled={addScenarioSaving}>
                {addScenarioSaving ? '创建中...' : '创建场景'}
              </button>
            </div>
          </div>
        </div>
      )}

      <ConfirmDialog
        open={!!confirmState}
        message={confirmState?.message || ''}
        danger={confirmState?.danger}
        onCancel={() => closeConfirm(false)}
        onConfirm={() => closeConfirm(true)}
      />
    </>
  );
}

export default App;
