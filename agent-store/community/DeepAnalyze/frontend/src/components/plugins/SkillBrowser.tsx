// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - SkillBrowser Component
// Browse, create, execute and delete skills (agent_skills table)
// =============================================================================

import { useState, useEffect, useCallback, useMemo, useRef } from "react";
import { api } from "../../api/client";
import { useChatStore } from "../../store/chat";
import { useToast } from "../../hooks/useToast";
import { useConfirm } from "../../hooks/useConfirm";
import { Spinner } from "../ui/Spinner";
import { Button } from "../ui/Button";
import { Badge } from "../ui/Badge";
import { EmptyState } from "../ui/EmptyState";
import { Modal } from "../ui/Modal";
import { Input } from "../ui/Input";
import { TextArea } from "../ui/TextArea";
import { useHubStore } from "../../store/hub";
import type {
  AgentSkillInfo,
  AgentSkillPackageTree,
  AskOption,
  PendingAskUserQuestion,
  RemoteSkillSyncState,
} from "../../types/index";
import {
  Zap,
  Plus,
  Trash2,
  RefreshCw,
  Play,
  CheckCircle,
  Wrench,
  Package,
  AlertCircle,
  Shield,
  Power,
  Search,
  Share2,
  FileText,
  Upload,
} from "lucide-react";

// =============================================================================
// Main SkillBrowser component
// =============================================================================

export function SkillBrowser() {
  const { success, warning, error: toastError } = useToast();
  const confirm = useConfirm();
  const [skills, setSkills] = useState<AgentSkillInfo[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [deletingId, setDeletingId] = useState<string | null>(null);
  const [sharingId, setSharingId] = useState<string | null>(null);
  const [packageSkillId, setPackageSkillId] = useState<string | null>(null);
  const isWorkerMode = useHubStore((s) => s.isWorkerMode);

  // Execution state
  const [executeModalOpen, setExecuteModalOpen] = useState(false);
  const [executeSkillId, setExecuteSkillId] = useState<string | null>(null);
  const [executingId, setExecutingId] = useState<string | null>(null);
  const [executingResult, setExecutingResult] = useState<{
    skillName: string;
    output: string;
    empty: boolean;
  } | null>(null);
  const [awaitingQuestion, setAwaitingQuestion] = useState<(PendingAskUserQuestion & { skillName: string }) | null>(null);
  const [submittingAnswer, setSubmittingAnswer] = useState(false);
  const [followingAnswer, setFollowingAnswer] = useState(false);
  const [cancellingAnswer, setCancellingAnswer] = useState(false);
  const [continuationError, setContinuationError] = useState<string | null>(null);
  const continuationRef = useRef<{ abort: () => void } | null>(null);
  const continuationGeneration = useRef(0);
  const answeredQuestions = useRef(new Set<string>());
  useEffect(() => () => {
    continuationGeneration.current++;
    continuationRef.current?.abort();
  }, []);

  // Create skill state
  const [createModalOpen, setCreateModalOpen] = useState(false);
  const [creating, setCreating] = useState(false);

  // Search state
  const [searchQuery, setSearchQuery] = useState("");

  const currentSessionId = useChatStore((s) => s.currentSessionId);

  const remoteSyncMessage = (sync?: RemoteSkillSyncState): string | null => {
    if (!sync) { return null; }
    if (sync.status === "ok") { return "，兼容模式：对账请求成功，执行生效未验证"; }
    if (sync.reason === "engine_unreachable") { return "，已保存；对账请求失败，执行生效未验证"; }
    if (sync.reason === "global_reconcile_unsupported") { return "，已保存；远端应用未支持/未验证"; }
    return "，已保存；对账请求未成功，执行生效未验证";
  };

  const loadSkills = useCallback(async () => {
    setLoading(true);
    setLoadError(null);
    try {
      const data = await api.listAgentSkills();
      setSkills(data);
    } catch (err) {
      setLoadError(
        err instanceof Error ? err.message : "Failed to load skills"
      );
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    loadSkills();
  }, [loadSkills]);

  // ---- Filtered skills by search query ----
  const filteredSkills = useMemo(() => {
    if (!searchQuery.trim()) { return skills; }
    const q = normalizeSkillSearchText(searchQuery);
    const tokens = q.split(" ").filter(Boolean);
    return skills.filter((s) => {
      const haystack = `${normalizeSkillSearchText(s.name)} ${normalizeSkillSearchText(s.description ?? "")}`;
      return tokens.every((token) => haystack.includes(token));
    });
  }, [skills, searchQuery]);

  // ---- Delete handler ----
  const handleDelete = async (skill: AgentSkillInfo) => {
    const ok = await confirm({
      title: "删除技能",
      message: `确定要删除技能"${skill.name}"吗？此操作不可撤销。`,
      variant: "danger",
    });
    if (!ok) { return; }
    setDeletingId(skill.id);
    try {
      await api.deleteAgentSkill(skill.id);
      success(`技能"${skill.name}"已删除；执行生效未验证`);
      await loadSkills();
    } catch {
      toastError("删除失败");
    } finally {
      setDeletingId(null);
    }
  };

  // ---- Execute handlers ----
  const openExecuteModal = (skillId: string) => {
    if (awaitingQuestion) {
      warning("请先完成或取消当前技能任务");
      return;
    }
    setExecuteSkillId(skillId);
    setExecuteModalOpen(true);
  };

  const closeExecuteModal = () => {
    setExecuteModalOpen(false);
    setExecuteSkillId(null);
  };

  const handleExecute = async (input?: string) => {
    if (!executeSkillId) { return; }
    const skill = skills.find((s) => s.id === executeSkillId);
    setExecutingId(executeSkillId);
    try {
      const result = await api.runAgentSkill(
        currentSessionId ?? "",
        executeSkillId,
        input,
      );
      if (result.status === "awaiting_answer") {
        answeredQuestions.current.clear();
        setFollowingAnswer(false);
        setContinuationError(null);
        setAwaitingQuestion({
          taskId: result.taskId,
          skillName: result.skillName || skill?.name || "",
          question: result.question || "请补充技能执行所需的信息",
          options: result.options ?? [],
          ...(result.toolCallId ? { toolCallId: result.toolCallId } : {}),
          ...(result.questions ? { questions: result.questions } : {}),
        });
        success(`技能"${skill?.name}"等待输入`);
      } else if (result.status === "failed") {
        const detail = result.error || "未知错误";
        const hint = result.code === "ENGINE_MODEL_ERROR"
          ? `${detail}。请检查设置中的模型接入地址、API Key 和模型名，并重试`
          : detail;
        toastError(`技能"${skill?.name}"执行失败: ${hint}`);
      } else {
        const empty = !result.output?.trim();
        setExecutingResult({
          skillName: result.skillName || skill?.name || "",
          output: result.output || "",
          empty,
        });
        if (empty) {
          warning(`技能"${skill?.name}"已结束，但没有返回结果`);
        } else {
          success(`技能"${skill?.name}"执行成功`);
        }
      }
    } catch (err) {
      toastError("执行失败: " + String(err));
    }
    setExecutingId(null);
    closeExecuteModal();
  };

  const questionKey = (question: PendingAskUserQuestion) => question.toolCallId ?? question.question;

  const followSkillTask = async (current: PendingAskUserQuestion & { skillName: string }) => {
    const generation = ++continuationGeneration.current;
    setFollowingAnswer(true);
    setContinuationError(null);
    const pending = new Map<string, PendingAskUserQuestion>();
    let status: string | undefined;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let stream: ReturnType<typeof api.reconnectAgentStream> | undefined;
    try {
      stream = api.reconnectAgentStream(current.taskId, {
        onAskUser: question => {
          if (question.taskId !== current.taskId) { return; }
          if (!answeredQuestions.current.has(questionKey(question))) {
            pending.set(questionKey(question), question);
          }
        },
        onAskUserAnswered: answer => {
          if (answer.toolCallId) {
            answeredQuestions.current.add(answer.toolCallId);
            pending.delete(answer.toolCallId);
          }
        },
        onDone: done => { if (done.taskId === current.taskId) { status = done.status; } },
      }, { fullReplay: true });
      continuationRef.current = stream;
      await Promise.race([
        stream.promise,
        new Promise<never>((_, reject) => {
          timer = setTimeout(() => reject(new Error("等待任务结果超时，可恢复任务或取消任务")), 60_000);
        }),
      ]);
      if (generation !== continuationGeneration.current) { return; }
      if (status === "completed") {
        const task = await api.getAgentTask(current.taskId);
        if (generation !== continuationGeneration.current) { return; }
        setExecutingResult({ skillName: current.skillName, output: task.output || "", empty: !task.output?.trim() });
        setAwaitingQuestion(null);
        if (!task.output?.trim()) { warning(`技能"${current.skillName}"已结束，但没有返回结果`); }
        else { success(`技能"${current.skillName}"执行成功`); }
      } else if (status === "failed" || status === "cancelled") {
        setAwaitingQuestion(null);
        if (status === "failed") { toastError("技能执行失败，请在任务列表查看详情"); }
      } else {
        const next = pending.values().next().value;
        if (!next) { throw new Error("后续问题尚未读取，可恢复任务或取消任务"); }
        setAwaitingQuestion({ ...next, skillName: current.skillName });
        setFollowingAnswer(false);
      }
    } catch (err) {
      stream?.abort();
      // Keep the accepted-answer task visible. Recovery must never resubmit it.
      if (generation === continuationGeneration.current) {
        setContinuationError(err instanceof Error ? err.message : String(err));
      }
    } finally {
      if (timer) { clearTimeout(timer); }
      if (continuationRef.current === stream) { continuationRef.current = null; }
    }
  };

  const handleAnswer = async (answer: string) => {
    if (!awaitingQuestion || !answer.trim() || followingAnswer) { return; }
    setSubmittingAnswer(true);
    try {
      await api.answerAskUser(awaitingQuestion.taskId, answer.trim(), awaitingQuestion.toolCallId);
      answeredQuestions.current.add(questionKey(awaitingQuestion));
      await followSkillTask(awaitingQuestion);
    } catch (err) {
      toastError("回答提交失败: " + (err instanceof Error ? err.message : String(err)));
    } finally {
      setSubmittingAnswer(false);
    }
  };

  const handleCancelAnswer = async () => {
    if (!awaitingQuestion) { return; }
    setCancellingAnswer(true);
    try {
      await api.cancelAgentTask(awaitingQuestion.taskId);
      continuationGeneration.current++;
      continuationRef.current?.abort();
      setAwaitingQuestion(null);
    } catch (err) {
      toastError("取消失败: " + (err instanceof Error ? err.message : String(err)));
    } finally {
      setCancellingAnswer(false);
    }
  };

  // ---- Toggle active handler ----
  const handleToggleActive = async (skill: AgentSkillInfo) => {
    try {
      const updated = await api.updateAgentSkill(skill.id, { isActive: !skill.isActive });
      success(`技能"${skill.name}"已${skill.isActive ? "禁用" : "启用"}${remoteSyncMessage(updated.remoteSkillSync) ?? ""}`);
      await loadSkills();
    } catch {
      toastError("操作失败");
    }
  };

  // ---- Share to Hub handler ----
  const handleShareToHub = async (skill: AgentSkillInfo) => {
    if (isWorkerMode !== true) {
      warning('当前未连接 Hub，无法分享。请配置 DA_SERVER_URL 并完成 Hub 注册后重试。');
      return;
    }
    const ok = await confirm({
      title: "分享到 Hub",
      message: `确定要将技能"${skill.name}"提交到 Hub 市场分享吗？\n提交后需要等待管理员审核。`,
      confirmLabel: "分享",
    });
    if (!ok) { return; }
    setSharingId(skill.id);
    try {
      const result = await api.publishSkillToMarket(skill.id);
      success(result.message || `技能"${skill.name}"已提交到 Hub，等待审核`);
    } catch (err) {
      toastError("分享失败: " + (err instanceof Error ? err.message : String(err)));
    } finally {
      setSharingId(null);
    }
  };

  // ---- Create handler ----
  const handleCreate = async (data: {
    name: string;
    description: string;
    prompt: string;
    tools: string[];
  }) => {
    setCreating(true);
    try {
      const created = await api.createAgentSkill({
        name: data.name,
        description: data.description,
        prompt: data.prompt,
        tools: data.tools,
      });
      success(`技能"${data.name}"创建成功${remoteSyncMessage(created.remoteSkillSync) ?? ""}`);
      setCreateModalOpen(false);
      await loadSkills();
    } catch (err) {
      toastError("创建失败: " + String(err));
    } finally {
      setCreating(false);
    }
  };

  // ===========================================================================
  // Loading state
  // ===========================================================================
  // 刷新已有列表时保留内容，只在工具栏显示小 spinner；首次加载才占满屏
  if (loading && skills.length === 0) {
    return (
      <div style={styles.centerContainer}>
        <Spinner size="lg" />
      </div>
    );
  }

  // ===========================================================================
  // Main render
  // ===========================================================================
  return (
    <>
      <div style={styles.wrapper}>
        {/* Execution result banner */}
        {executingResult && (
          <div style={executingResult.empty ? styles.resultWarningBanner : styles.resultBanner}>
            <p style={executingResult.empty ? styles.resultWarningTitle : styles.resultTitle}>
              {executingResult.empty ? <AlertCircle size={16} /> : <CheckCircle size={16} />}
              {executingResult.skillName}
              {executingResult.empty ? "已结束，但没有返回结果" : " 执行成功"}
            </p>
            <pre style={styles.resultOutput}>{executingResult.output}</pre>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setExecutingResult(null)}
            >
              关闭
            </Button>
          </div>
        )}

        {awaitingQuestion && (
          <div style={styles.awaitingBanner}>
            <p style={styles.awaitingTitle}>
              <AlertCircle size={16} />
              {awaitingQuestion.skillName} 等待输入
            </p>
            {followingAnswer ? (
              <>
                <p style={styles.awaitingQuestion}>{continuationError || "\u56de\u7b54\u5df2\u63d0\u4ea4\uff0c\u7b49\u5f85\u540e\u7eed\u95ee\u9898\u6216\u7ed3\u679c"}</p>
                {!submittingAnswer && (
                  <Button onClick={async () => {
                    setSubmittingAnswer(true);
                    try { await followSkillTask(awaitingQuestion); }
                    finally { setSubmittingAnswer(false); }
                  }}>{"\u6062\u590d\u4efb\u52a1"}</Button>
                )}
              </>
            ) : (
              <SkillAnswerForm
                key={awaitingQuestion.taskId + '/' + questionKey(awaitingQuestion)}
                question={awaitingQuestion}
                disabled={submittingAnswer || cancellingAnswer}
                onAnswer={handleAnswer}
              />
            )}
            <Button
              variant="ghost"
              size="sm"
              onClick={handleCancelAnswer}
              loading={cancellingAnswer}
            >
              {"\u53d6\u6d88\u4efb\u52a1"}
            </Button>
          </div>
        )}

        {/* Toolbar */}
        <div style={styles.toolbar}>
          <Button
            variant="primary"
            size="sm"
            icon={<Plus size={14} />}
            onClick={() => setCreateModalOpen(true)}
          >
            创建技能
          </Button>
          <Button
            variant="secondary"
            size="sm"
            icon={<RefreshCw size={14} />}
            onClick={loadSkills}
            disabled={loading}
          >
            刷新
          </Button>
          {loading && <Spinner size="sm" />}
          <div style={{ flex: 1 }} />
          <div style={{ position: "relative", minWidth: 200 }}>
            <Search
              size={14}
              style={{
                position: "absolute",
                left: 10,
                top: "50%",
                transform: "translateY(-50%)",
                color: "var(--text-tertiary)",
                pointerEvents: "none",
              }}
            />
            <input
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
              placeholder="搜索技能..."
              style={{
                width: "100%",
                paddingLeft: 32,
                paddingRight: 10,
                paddingTop: 6,
                paddingBottom: 6,
                fontSize: "var(--text-sm)",
                background: "var(--bg-primary)",
                border: "1px solid var(--border-primary)",
                borderRadius: "var(--radius-md)",
                color: "var(--text-primary)",
                outline: "none",
              }}
            />
          </div>
        </div>

        {/* Error display */}
        {loadError && (
          <div style={styles.errorBanner}>
            <AlertCircle size={18} style={{ flexShrink: 0 }} />
            <div style={styles.errorText}>
              <strong>加载失败</strong>
              <p style={styles.errorMessage}>{loadError}</p>
            </div>
            <Button
              variant="secondary"
              size="sm"
              onClick={loadSkills}
              style={{ marginLeft: "auto", flexShrink: 0 }}
            >
              重试
            </Button>
          </div>
        )}

        {/* Empty state */}
        {!loadError && skills.length === 0 ? (
          <EmptyState
            icon={<Package size={24} />}
            title="暂无可用技能"
            description="创建一个新技能来开始使用"
            actionLabel="创建技能"
            onAction={() => setCreateModalOpen(true)}
          />
        ) : filteredSkills.length === 0 ? (
          <EmptyState
            icon={<Search size={24} />}
            title="未找到匹配的技能"
            description={`没有名称或描述包含"${searchQuery}"的技能`}
          />
        ) : (
          <div style={styles.grid}>
            {filteredSkills.map((skill) => (
              <div key={skill.id} style={styles.card}>
                {/* Header row */}
                <div style={styles.cardHeader}>
                  <h4 style={styles.cardName}>
                    <Zap size={14} style={{ color: "var(--interactive)", flexShrink: 0 }} />
                    {skill.name}
                  </h4>
                  <div style={styles.cardBadges}>
                    {skill.antiHallucinationLevel && (
                      <Badge variant="info" size="sm">
                        <Shield size={10} style={{ marginRight: 2 }} />
                        {skill.antiHallucinationLevel}
                      </Badge>
                    )}
                    {(skill.packageFileCount ?? 0) > 0 && (
                      <Badge variant="default" size="sm">
                        {skill.packageFileCount} 文件
                      </Badge>
                    )}
                    {!skill.isActive && (
                      <Badge variant="default" size="sm">
                        已禁用
                      </Badge>
                    )}
                  </div>
                </div>

                {/* Description */}
                <p style={styles.cardDescription}>{skill.description || "无描述"}</p>

                {/* Tool tags */}
                {(skill.tools?.length ?? 0) > 0 && (
                  <div style={styles.toolsRow}>
                    {skill.tools.slice(0, 4).map((t) => (
                      <span key={t} style={styles.toolTag}>
                        <Wrench size={9} />
                        {t}
                      </span>
                    ))}
                    {skill.tools.length > 4 && (
                      <span style={styles.toolMore}>
                        {"+" + (skill.tools.length - 4)}
                      </span>
                    )}
                  </div>
                )}

                {/* Actions */}
                <div style={styles.cardActions}>
                  <Button
                    variant="primary"
                    size="sm"
                    icon={executingId === skill.id ? <Spinner size="sm" color="currentColor" /> : <Play size={14} />}
                    onClick={() => openExecuteModal(skill.id)}
                    disabled={!currentSessionId || !skill.isActive || executingId !== null}
                  >
                    执行
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<Power size={14} />}
                    onClick={() => handleToggleActive(skill)}
                    title={skill.isActive ? "禁用" : "启用"}
                    style={{
                      color: skill.isActive ? "var(--text-tertiary)" : "var(--success)",
                    }}
                  >
                    {skill.isActive ? "禁用" : "启用"}
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<Package size={14} />}
                    onClick={() => setPackageSkillId(skill.id)}
                    title="管理技能文件包"
                    style={{ color: "var(--text-tertiary)" }}
                  >
                    文件包
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={
                      sharingId === skill.id ? (
                        <Spinner size="sm" color="currentColor" />
                      ) : (
                        <Share2 size={14} />
                      )
                    }
                    onClick={() => handleShareToHub(skill)}
                    disabled={sharingId === skill.id}
                    title={isWorkerMode === true
                      ? '分享到 Hub 市场'
                      : '未连接 Hub，点击查看分享配置说明'}
                    style={{ color: 'var(--text-tertiary)' }}
                  >
                    分享
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={
                      deletingId === skill.id ? (
                        <Spinner size="sm" color="currentColor" />
                      ) : (
                        <Trash2 size={14} />
                      )
                    }
                    onClick={() => handleDelete(skill)}
                    disabled={deletingId === skill.id}
                    style={
                      deletingId === skill.id
                        ? undefined
                        : { color: "var(--text-tertiary)" }
                    }
                  >
                    删除
                  </Button>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Skill Execution Modal */}
      {executeModalOpen && executeSkillId && (
        <SkillExecuteModal
          skillId={executeSkillId}
          skills={skills}
          sessionId={currentSessionId}
          executing={executingId !== null}
          onExecute={handleExecute}
          onClose={closeExecuteModal}
        />
      )}

      {/* Create Skill Modal */}
      {createModalOpen && (
        <CreateSkillModal
          creating={creating}
          onCreate={handleCreate}
          onClose={() => setCreateModalOpen(false)}
        />
      )}

      {packageSkillId && (
        <SkillPackageModal
          skillId={packageSkillId}
          skillName={skills.find((skill) => skill.id === packageSkillId)?.name ?? ""}
          onChanged={loadSkills}
          onClose={() => setPackageSkillId(null)}
        />
      )}
    </>
  );
}

// =============================================================================
// SkillExecuteModal - modal for input before execution
// =============================================================================

function SkillExecuteModal({
  skillId,
  skills,
  sessionId,
  executing,
  onExecute,
  onClose,
}: {
  skillId: string;
  skills: AgentSkillInfo[];
  sessionId: string | null;
  executing: boolean;
  onExecute: (input?: string) => Promise<void>;
  onClose: () => void;
}) {
  const skill = skills.find((s) => s.id === skillId);
  const [input, setInput] = useState("");
  const [elapsedSeconds, setElapsedSeconds] = useState(0);

  useEffect(() => {
    if (!executing) { return; }
    const startedAt = Date.now();
    const timer = window.setInterval(() => {
      setElapsedSeconds(Math.max(0, Math.floor((Date.now() - startedAt) / 1000)));
    }, 1000);
    return () => window.clearInterval(timer);
  }, [executing]);

  if (!skill) { return null; }

  const handleExecute = async () => {
    await onExecute(input.trim());
  };

  return (
    <Modal
      open={true}
      onClose={onClose}
      title={"执行技能: " + skill.name}
      size="md"
    >
      {/* Skill description */}
      <p style={styles.modalDescription}>{skill.description || "无描述"}</p>

      {/* Optional input */}
      <TextArea
        label="任务输入"
        value={input}
        onChange={setInput}
        placeholder="请描述要让技能执行的具体任务..."
        rows={3}
      />

      {/* Session warning */}
      {!sessionId && (
        <div style={styles.sessionWarning}>
          <AlertCircle size={14} />
          <span>请先创建一个会话以执行技能</span>
        </div>
      )}

      {/* Action buttons */}
      <div style={styles.modalFooter}>
        <Button variant="secondary" onClick={onClose}>
          取消
        </Button>
        <Button
          variant="primary"
          onClick={handleExecute}
          loading={executing}
          disabled={!sessionId || !input.trim()}
          icon={<Play size={14} />}
        >
          {executing ? `执行中 (${elapsedSeconds}s)` : "执行"}
        </Button>
      </div>
    </Modal>
  );
}

function SkillAnswerForm({ question, disabled, onAnswer }: {
  question: PendingAskUserQuestion;
  disabled: boolean;
  onAnswer: (answer: string) => void;
}) {
  const items = question.questions?.length ? question.questions : [question];
  const [answers, setAnswers] = useState<string[]>(() => items.map(() => ""));
  const setAnswer = (index: number, answer: string) =>
    setAnswers(previous => previous.map((value, i) => i === index ? answer : value));
  const submit = () => onAnswer(items.length === 1 ? answers[0].trim()
    : items.map((item, index) => `${index + 1}. ${item.question}：${answers[index].trim()}`).join("\n"));
  return (
    <div>
      {items.map((item, index) => (
        <div key={index}>
          <p style={styles.awaitingQuestion}>{item.question}</p>
          <div style={styles.optionRow}>
            {(item.options ?? []).map(option => {
              const label = typeof option === "string" ? option : option.label || "选项";
              return <Button key={label} variant={answers[index] === label ? "primary" : "secondary"}
                onClick={() => setAnswer(index, label)} disabled={disabled}>{label}</Button>;
            })}
          </div>
          <TextArea label={items.length === 1 ? "自定义回答" : `回答 ${index + 1}`}
            value={answers[index] ?? ""} onChange={answer => setAnswer(index, answer)} rows={2} />
        </div>
      ))}
      <Button variant="primary" onClick={submit} disabled={disabled || items.some((_, index) => !answers[index]?.trim())}>
        提交回答
      </Button>
    </div>
  );
}

function normalizeSkillSearchText(value: string): string {
  return value
    .toLowerCase()
    .replace(/[_\-./]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

const PACKAGE_PREVIEW_EXTENSIONS = new Set([
  ".md", ".markdown", ".txt", ".json", ".py", ".sh", ".js", ".mjs", ".cjs",
  ".ts", ".rb", ".pl", ".lua", ".bat",
]);

function isPackageFilePreviewable(path: string): boolean {
  const dot = path.lastIndexOf(".");
  const ext = dot >= 0 ? path.slice(dot).toLowerCase() : "";
  return PACKAGE_PREVIEW_EXTENSIONS.has(ext);
}

function formatPackageFileSize(bytes: number): string {
  if (bytes < 1024) { return `${bytes} B`; }
  if (bytes < 1024 * 1024) { return `${(bytes / 1024).toFixed(1)} KB`; }
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

function SkillPackageModal({
  skillId,
  skillName,
  onChanged,
  onClose,
}: {
  skillId: string;
  skillName: string;
  onChanged: () => void | Promise<void>;
  onClose: () => void;
}) {
  const { success, error: toastError } = useToast();
  const confirm = useConfirm();
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const [activeSkillId, setActiveSkillId] = useState(skillId);
  const [tree, setTree] = useState<AgentSkillPackageTree | null>(null);
  const [loading, setLoading] = useState(true);
  const [uploading, setUploading] = useState(false);
  const [deletingPath, setDeletingPath] = useState<string | null>(null);
  const [packageError, setPackageError] = useState<string | null>(null);
  const [selectedPath, setSelectedPath] = useState<string | null>(null);
  const [selectedContent, setSelectedContent] = useState<string | null>(null);
  const [fileLoading, setFileLoading] = useState(false);
  const [fileError, setFileError] = useState<string | null>(null);

  const loadTree = useCallback(async (id = activeSkillId) => {
    setLoading(true);
    setPackageError(null);
    try {
      setTree(await api.listAgentSkillPackage(id));
    } catch (err) {
      setPackageError(err instanceof Error ? err.message : "文件包加载失败");
    } finally {
      setLoading(false);
    }
  }, [activeSkillId]);

  useEffect(() => {
    void loadTree();
  }, [loadTree]);

  const handleUpload = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(event.target.files ?? []);
    if (files.length === 0) { return; }

    setUploading(true);
    setPackageError(null);
    setFileError(null);
    try {
      const result = await api.uploadAgentSkillPackage(activeSkillId, files);
      if (result.forkedSkillId) {
        setActiveSkillId(result.forkedSkillId);
        success("已创建技能副本，后续文件写入只影响副本");
      } else {
        success(`已上传 ${files.length} 个文件；执行生效未验证`);
      }
      setTree(result);
      setSelectedPath(null);
      setSelectedContent(null);
      await onChanged();
    } catch (err) {
      setPackageError(err instanceof Error ? err.message : "文件上传失败");
    } finally {
      setUploading(false);
      if (fileInputRef.current) { fileInputRef.current.value = ""; }
    }
  };

  const handleSelectFile = async (path: string) => {
    setSelectedPath(path);
    setSelectedContent(null);
    setFileError(null);
    if (!isPackageFilePreviewable(path)) { return; }

    setFileLoading(true);
    try {
      setSelectedContent(await api.readAgentSkillPackageFile(activeSkillId, path));
    } catch (err) {
      setFileError(err instanceof Error ? err.message : "文件预览失败");
    } finally {
      setFileLoading(false);
    }
  };

  const handleDeleteFile = async (path: string) => {
    const ok = await confirm({
      title: "删除文件",
      message: `确定要删除"${path}"吗？`,
      variant: "danger",
    });
    if (!ok) { return; }

    setDeletingPath(path);
    setPackageError(null);
    setFileError(null);
    try {
      const result = await api.deleteAgentSkillPackageFile(activeSkillId, path);
      const nextId = result.forkedSkillId ?? activeSkillId;
      if (result.forkedSkillId) {
        setActiveSkillId(nextId);
        success("已创建技能副本，删除只影响副本");
      } else {
        success(`已删除"${path}"；执行生效未验证`);
      }
      if (selectedPath === path) {
        setSelectedPath(null);
        setSelectedContent(null);
      }
      await loadTree(nextId);
      await onChanged();
    } catch (err) {
      setPackageError(err instanceof Error ? err.message : "文件删除失败");
    } finally {
      setDeletingPath(null);
    }
  };

  return (
    <Modal
      open={true}
      onClose={onClose}
      title={`技能文件包: ${skillName}`}
      size="lg"
    >
      <input
        ref={fileInputRef}
        type="file"
        multiple
        style={{ display: "none" }}
        onChange={handleUpload}
      />

      {packageError && (
        <div style={styles.formError}>
          <AlertCircle size={14} />
          {packageError}
        </div>
      )}

      <div style={styles.packageToolbar}>
        <Button
          variant="primary"
          size="sm"
          icon={<Upload size={14} />}
          loading={uploading}
          disabled={loading}
          onClick={() => fileInputRef.current?.click()}
        >
          上传文件
        </Button>
        <Button
          variant="secondary"
          size="sm"
          icon={<RefreshCw size={14} />}
          loading={loading}
          onClick={() => loadTree()}
        >
          刷新
        </Button>
      </div>

      {loading && !tree ? (
        <div style={styles.packageLoading}>
          <Spinner size="md" />
        </div>
      ) : tree ? (
        <>
          {tree.truncated && (
            <div style={styles.packageWarning}>
              <AlertCircle size={14} />
              文件数量超过展示上限，请清理后重试
            </div>
          )}

          <div style={styles.packageMeta}>
            {tree.packageDir ?? "尚未创建文件包"}
            {tree.files.length > 0 && ` · ${tree.files.length} 个文件`}
          </div>

          {tree.files.length === 0 ? (
            <EmptyState
              icon={<Package size={24} />}
              title="暂无文件"
              description="上传文件后可在此管理和预览"
            />
          ) : (
            <div style={styles.packageFileList}>
              {tree.files.map((file) => (
                <div key={file.path} style={styles.packageFileRow}>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<FileText size={14} />}
                    onClick={() => handleSelectFile(file.path)}
                    title={file.path}
                    style={{
                      flex: 1,
                      minWidth: 0,
                      justifyContent: "flex-start",
                      ...(selectedPath === file.path
                        ? { background: "var(--bg-hover)", color: "var(--text-primary)" }
                        : {}),
                    }}
                  >
                    <span style={styles.packageFilePath}>{file.path}</span>
                    <span style={styles.packageFileSize}>
                      {formatPackageFileSize(file.size)}
                    </span>
                  </Button>
                  <Button
                    variant="danger"
                    size="sm"
                    icon={<Trash2 size={14} />}
                    loading={deletingPath === file.path}
                    disabled={deletingPath !== null}
                    onClick={() => handleDeleteFile(file.path)}
                    title={`删除 ${file.path}`}
                  />
                </div>
              ))}
            </div>
          )}

          {selectedPath && (
            <div style={styles.packagePreview}>
              <div style={styles.packagePreviewHeader}>
                <FileText size={14} />
                <span style={styles.packageFilePath}>{selectedPath}</span>
              </div>
              {fileLoading ? (
                <div style={styles.packageLoading}>
                  <Spinner size="sm" />
                </div>
              ) : fileError ? (
                <div style={styles.formError}>
                  <AlertCircle size={14} />
                  {fileError}
                </div>
              ) : isPackageFilePreviewable(selectedPath) ? (
                <pre style={styles.packagePreviewContent}>
                  {selectedContent ?? ""}
                </pre>
              ) : (
                <div style={styles.packageBinaryHint}>
                  该文件格式暂不支持预览
                </div>
              )}
            </div>
          )}
        </>
      ) : null}

      <div style={styles.modalFooter}>
        <Button variant="secondary" onClick={onClose}>
          关闭
        </Button>
      </div>
    </Modal>
  );
}

// =============================================================================
// CreateSkillModal - modal for creating a new skill
// =============================================================================

function CreateSkillModal({
  creating,
  onCreate,
  onClose,
}: {
  creating: boolean;
  onCreate: (data: {
    name: string;
    description: string;
    prompt: string;
    tools: string[];
  }) => Promise<void>;
  onClose: () => void;
}) {
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [prompt, setPrompt] = useState("");
  const [toolsInput, setToolsInput] = useState("");
  const [formError, setFormError] = useState<string | null>(null);

  const handleSubmit = async () => {
    // Validate
    if (!name.trim()) {
      setFormError("请输入技能名称");
      return;
    }
    if (!prompt.trim()) {
      setFormError("请输入提示词");
      return;
    }

    const tools = toolsInput
      .split(",")
      .map((t) => t.trim())
      .filter(Boolean);

    setFormError(null);
    await onCreate({
      name: name.trim(),
      description: description.trim(),
      prompt: prompt.trim(),
      tools,
    });
  };

  return (
    <Modal
      open={true}
      onClose={onClose}
      title="创建新技能"
      size="lg"
    >
      <div style={styles.formContainer}>
        {/* Form error */}
        {formError && (
          <div style={styles.formError}>
            <AlertCircle size={14} />
            {formError}
          </div>
        )}

        {/* Name field */}
        <Input
          label={"技能名称 *"}
          value={name}
          onChange={(e: React.ChangeEvent<HTMLInputElement>) => setName(e.target.value)}
          placeholder="e.g. summarize_document"
          hint="技能的唯一标识符"
        />

        {/* Description field */}
        <Input
          label="描述"
          value={description}
          onChange={(e: React.ChangeEvent<HTMLInputElement>) => setDescription(e.target.value)}
          placeholder="简要描述该技能的用途"
        />

        {/* Prompt field */}
        <TextArea
          label={"提示词 *"}
          value={prompt}
          onChange={setPrompt}
          placeholder="定义技能的行为和指令..."
          rows={5}
        />

        {/* Tools field */}
        <Input
          label="工具列表"
          value={toolsInput}
          onChange={(e: React.ChangeEvent<HTMLInputElement>) => setToolsInput(e.target.value)}
          placeholder="tool_a, tool_b, tool_c"
          hint="逗号分隔的工具名称列表"
        />

        {/* Action buttons */}
        <div style={styles.modalFooter}>
          <Button variant="secondary" onClick={onClose}>
            取消
          </Button>
          <Button
            variant="primary"
            onClick={handleSubmit}
            loading={creating}
            icon={<Plus size={14} />}
          >
            创建
          </Button>
        </div>
      </div>
    </Modal>
  );
}

// =============================================================================
// Styles
// =============================================================================

const styles: Record<string, React.CSSProperties> = {
  wrapper: {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-4)",
  },
  centerContainer: {
    height: "100%",
    display: "flex",
    alignItems: "center",
    justifyContent: "center",
  },

  // Toolbar
  toolbar: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
  },

  // Error banner (matches PluginManager pattern)
  errorBanner: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-3)",
    padding: "var(--space-3) var(--space-4)",
    background: "var(--error-light)",
    border: "1px solid var(--error)",
    borderRadius: "var(--radius-lg)",
    color: "var(--error-dark)",
  },
  errorText: {
    display: "flex",
    flexDirection: "column",
    gap: "2px",
    minWidth: 0,
  },
  errorMessage: {
    fontSize: "var(--text-xs)",
    margin: 0,
    opacity: 0.85,
    wordBreak: "break-word" as const,
  },

  // Execution result banner
  resultBanner: {
    padding: "var(--space-3) var(--space-4)",
    background: "var(--success-light)",
    border: "1px solid var(--success)",
    borderRadius: "var(--radius-lg)",
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-2)",
  },
  resultTitle: {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)" as unknown as number,
    color: "var(--success)",
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    margin: 0,
  },
  resultWarningBanner: {
    padding: "var(--space-3) var(--space-4)",
    background: "var(--warning-light)",
    border: "1px solid var(--warning)",
    borderRadius: "var(--radius-lg)",
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-2)",
  },
  resultWarningTitle: {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)" as unknown as number,
    color: "var(--warning-dark)",
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    margin: 0,
  },
  resultOutput: {
    fontSize: "var(--text-xs)",
    color: "var(--text-secondary)",
    whiteSpace: "pre-wrap" as const,
    maxHeight: 160,
    overflowY: "auto" as const,
    margin: 0,
    background: "var(--bg-primary)",
    padding: "var(--space-2) var(--space-3)",
    borderRadius: "var(--radius-md)",
  },

  // Waiting-answer banner for skill runs that need user input
  awaitingBanner: {
    padding: "var(--space-3) var(--space-4)",
    background: "var(--warning-light)",
    border: "1px solid var(--warning)",
    borderRadius: "var(--radius-lg)",
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-2)",
  },
  awaitingTitle: {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)" as unknown as number,
    color: "var(--warning-dark)",
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    margin: 0,
  },
  awaitingQuestion: {
    fontSize: "var(--text-sm)",
    color: "var(--text-primary)",
    whiteSpace: "pre-wrap" as const,
    margin: 0,
  },
  optionRow: {
    display: "flex",
    flexWrap: "wrap" as const,
    gap: "var(--space-2)",
  },

  // Grid of skill cards
  grid: {
    display: "grid",
    gridTemplateColumns: "repeat(auto-fill, minmax(280px, 1fr))",
    gap: "var(--space-4)",
  },

  // Individual card
  card: {
    padding: "var(--space-4) var(--space-5)",
    background: "var(--bg-secondary)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-lg)",
    boxShadow: "var(--shadow-sm)",
    display: "flex",
    flexDirection: "column",
  },
  cardHeader: {
    display: "flex",
    alignItems: "flex-start",
    justifyContent: "space-between",
    marginBottom: "var(--space-2)",
  },
  cardName: {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)" as unknown as number,
    color: "var(--text-primary)",
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    margin: 0,
  },
  cardBadges: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-1)",
    flexShrink: 0,
  },
  cardDescription: {
    fontSize: "var(--text-xs)",
    color: "var(--text-secondary)",
    marginBottom: "var(--space-3)",
    display: "-webkit-box",
    WebkitLineClamp: 2,
    WebkitBoxOrient: "vertical",
    overflow: "hidden",
    margin: "0 0 var(--space-3) 0",
    lineHeight: "var(--leading-relaxed)" as unknown as number,
  },

  // Tool tags
  toolsRow: {
    display: "flex",
    flexWrap: "wrap" as const,
    gap: "var(--space-1)",
    marginBottom: "var(--space-3)",
  },
  toolTag: {
    fontSize: "10px",
    padding: "2px 6px",
    background: "var(--bg-tertiary)",
    color: "var(--text-tertiary)",
    borderRadius: "var(--radius-sm)",
    display: "inline-flex",
    alignItems: "center",
    gap: "2px",
  },
  toolMore: {
    fontSize: "10px",
    color: "var(--text-tertiary)",
  },

  // Card actions
  cardActions: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    flexWrap: "wrap" as const,
    marginTop: "auto",
  },

  // Package modal
  packageToolbar: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    marginBottom: "var(--space-3)",
  },
  packageLoading: {
    display: "flex",
    justifyContent: "center",
    padding: "var(--space-5) 0",
  },
  packageWarning: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    padding: "var(--space-2) var(--space-3)",
    marginBottom: "var(--space-3)",
    background: "var(--warning-light)",
    color: "var(--warning-dark)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-xs)",
  },
  packageMeta: {
    fontSize: "var(--text-xs)",
    color: "var(--text-tertiary)",
    marginBottom: "var(--space-3)",
    wordBreak: "break-all" as const,
  },
  packageFileList: {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-1)",
    maxHeight: 240,
    overflowY: "auto" as const,
    paddingRight: "var(--space-1)",
  },
  packageFileRow: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-1)",
  },
  packageFilePath: {
    flex: 1,
    minWidth: 0,
    overflow: "hidden",
    textOverflow: "ellipsis",
    whiteSpace: "nowrap" as const,
    textAlign: "left",
  },
  packageFileSize: {
    flexShrink: 0,
    fontSize: "var(--text-xs)",
    opacity: 0.7,
  },
  packagePreview: {
    marginTop: "var(--space-4)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-md)",
    overflow: "hidden",
  },
  packagePreviewHeader: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    padding: "var(--space-2) var(--space-3)",
    background: "var(--bg-tertiary)",
    borderBottom: "1px solid var(--border-primary)",
    fontSize: "var(--text-xs)",
    color: "var(--text-secondary)",
  },
  packagePreviewContent: {
    margin: 0,
    padding: "var(--space-3)",
    maxHeight: 220,
    overflowY: "auto" as const,
    fontSize: "var(--text-xs)",
    lineHeight: "var(--leading-relaxed)" as unknown as number,
    whiteSpace: "pre-wrap" as const,
    wordBreak: "break-word" as const,
    color: "var(--text-primary)",
    background: "var(--bg-primary)",
  },
  packageBinaryHint: {
    padding: "var(--space-3)",
    fontSize: "var(--text-xs)",
    color: "var(--text-tertiary)",
  },

  // Modal styles
  modalDescription: {
    fontSize: "var(--text-sm)",
    color: "var(--text-secondary)",
    margin: "0 0 var(--space-4) 0",
    lineHeight: "var(--leading-relaxed)" as unknown as number,
  },
  sessionWarning: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    padding: "var(--space-2) var(--space-3)",
    background: "var(--warning-light)",
    color: "var(--warning-dark)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-xs)",
    marginBottom: "var(--space-4)",
  },
  modalFooter: {
    display: "flex",
    justifyContent: "flex-end",
    gap: "var(--space-2)",
    marginTop: "var(--space-4)",
  },

  // Create form
  formContainer: {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-4)",
  },
  formError: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    padding: "var(--space-2) var(--space-3)",
    background: "var(--error-light)",
    color: "var(--error-dark)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-xs)",
  },
};
