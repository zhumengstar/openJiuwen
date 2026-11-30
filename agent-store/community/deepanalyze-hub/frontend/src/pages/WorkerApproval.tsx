// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback, type CSSProperties } from "react";
import { Plus, KeyRound, Copy, Trash2, Check } from "lucide-react";
import { Link } from "react-router-dom";
import { api, type PendingWorker, type JoinToken } from "../api/client.js";
import { Badge } from "../components/ui/Badge.js";
import { Button } from "../components/ui/Button.js";
import { StatusBadge } from "../components/hub/StatusBadge.js";
import { DeployWorkerModal } from "../components/hub/DeployWorkerModal.js";
import { OrgPickerModal } from "../components/hub/OrgPickerModal.js";
import { useUIStore } from "../store/ui.js";

/* -------------------------------------------------------------------------- */
/*  Types                                                                     */
/* -------------------------------------------------------------------------- */

type TokenGenState = "idle" | "loading_me" | "picking_org" | "creating";

/* -------------------------------------------------------------------------- */
/*  Component                                                                 */
/* -------------------------------------------------------------------------- */

export function WorkerApproval() {
  const showConfirm = useUIStore((s) => s.showConfirm);
  const addToast = useUIStore((s) => s.addToast);

  const [pending, setPending] = useState<PendingWorker[]>([]);
  const [all, setAll] = useState<PendingWorker[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [approvedToken, setApprovedToken] = useState<{ id: string; token: string } | null>(null);
  const [deployOpen, setDeployOpen] = useState(false);
  const [joinTokens, setJoinTokens] = useState<JoinToken[]>([]);
  const [tokenGenState, setTokenGenState] = useState<TokenGenState>("idle");
  const [pendingOrgPick, setPendingOrgPick] = useState<{ resolve: (id: string | null) => void } | null>(null);
  const [cachedMe, setCachedMe] = useState<{ is_super_admin: boolean; organization_id: string | null } | null>(null);
  const [copiedToken, setCopiedToken] = useState<string | null>(null);

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [p, a, t] = await Promise.all([
        api.getPendingWorkers(),
        api.getAllWorkers(),
        api.listJoinTokens().catch(() => ({ tokens: [] })),
      ]);
      setPending(p.workers);
      setAll(a.workers);
      setJoinTokens(t.tokens);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to load workers");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    load();
  }, [load]);

  const handleApprove = async (id: string) => {
    const confirmed = await showConfirm({
      title: "批准 Worker",
      message: "确定要批准此 Worker 的接入请求吗？",
      confirmLabel: "确认批准",
      variant: "default",
    });
    if (!confirmed) return;

    try {
      const resp = await api.approveWorker(id);
      setApprovedToken({ id, token: resp.worker_token });
      addToast("success", "Worker 已批准");
      await load();
    } catch (err) {
      const msg = err instanceof Error ? err.message : "Failed to approve worker";
      setError(msg);
      addToast("error", msg);
    }
  };

  const handleReject = async (id: string) => {
    const confirmed = await showConfirm({
      title: "拒绝 Worker",
      message: "确定要拒绝此 Worker 的接入请求吗？",
      confirmLabel: "确认拒绝",
      variant: "danger",
    });
    if (!confirmed) return;

    try {
      await api.rejectWorker(id, "Rejected via admin UI");
      addToast("success", "Worker 已拒绝");
      await load();
    } catch (err) {
      const msg = err instanceof Error ? err.message : "Failed to reject worker";
      setError(msg);
      addToast("error", msg);
    }
  };

  const handleGenerateToken = async () => {
    setTokenGenState("loading_me");
    try {
      // Cache me result to avoid refetching on every click
      let me = cachedMe;
      if (!me) {
        me = await api.me();
        setCachedMe(me);
      }

      let orgId: string;
      if (me.is_super_admin) {
        setTokenGenState("picking_org");
        orgId = await new Promise<string | null>((resolve) => setPendingOrgPick({ resolve })) ?? "";
        if (!orgId) {
          setTokenGenState("idle");
          return;
        }
      } else if (me.organization_id) {
        orgId = me.organization_id;
      } else {
        throw new Error("你的账号未绑定组织");
      }

      setTokenGenState("creating");
      const result = await api.createJoinTokens({
        organization_id: orgId,
        count: 1,
        expires_in_hours: 48,
      });
      addToast("success", `已生成 ${result.tokens.length} 个 Join Token（48 小时有效，归属 ${orgId}）`);
      await load();
    } catch (err) {
      addToast("error", `生成失败: ${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setTokenGenState("idle");
      setPendingOrgPick(null);
    }
  };

  /* -- styles -- */

  const pageStyle: CSSProperties = {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-5)",
  };

  const titleStyle: CSSProperties = {
    fontSize: "var(--text-xl)",
    fontWeight: "var(--font-semibold)",
    color: "var(--text-primary)",
    margin: 0,
  };

  const headerRowStyle: CSSProperties = {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "var(--space-3)",
  };

  const sectionTitleStyle: CSSProperties = {
    fontSize: "var(--text-base)",
    fontWeight: "var(--font-semibold)",
    color: "var(--text-primary)",
    margin: 0,
  };

  const errorStyle: CSSProperties = {
    padding: "var(--space-4) var(--space-5)",
    background: "var(--error-light)",
    border: "1px solid var(--error)",
    borderRadius: "var(--radius-lg)",
    color: "var(--error-dark)",
    fontSize: "var(--text-sm)",
  };

  const tokenBannerStyle: CSSProperties = {
    padding: "var(--space-4)",
    background: "var(--success-light)",
    border: "1px solid var(--success)",
    borderRadius: "var(--radius-xl)",
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-2)",
  };

  const tokenTitleStyle: CSSProperties = {
    fontWeight: 600,
    color: "var(--success-dark)",
    fontSize: "var(--text-sm)",
  };

  const tokenValueStyle: CSSProperties = {
    fontSize: "var(--text-xs)",
    color: "var(--success-dark)",
    fontFamily: "var(--font-mono)",
    wordBreak: "break-all",
  };

  const loadingStyle: CSSProperties = {
    padding: "var(--space-10)",
    textAlign: "center",
    color: "var(--text-tertiary)",
    fontSize: "var(--text-sm)",
  };

  const emptyStyle: CSSProperties = {
    padding: "var(--space-5)",
    background: "var(--bg-card)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-xl)",
    textAlign: "center",
    color: "var(--text-tertiary)",
    fontSize: "var(--text-sm)",
  };

  const pendingCardStyle: CSSProperties = {
    background: "var(--bg-card)",
    border: "1px solid var(--border-primary)",
    borderLeft: "4px solid var(--warning)",
    borderRadius: "var(--radius-xl)",
    padding: "var(--space-4)",
  };

  const cardRowStyle: CSSProperties = {
    display: "flex",
    justifyContent: "space-between",
    alignItems: "center",
    gap: "var(--space-3)",
    flexWrap: "wrap",
  };

  const workerNameStyle: CSSProperties = {
    fontSize: "var(--text-sm)",
    fontWeight: 600,
    color: "var(--text-primary)",
  };

  const workerMetaStyle: CSSProperties = {
    fontSize: "var(--text-xs)",
    color: "var(--text-secondary)",
    marginTop: "var(--space-1)",
  };

  const workerIdStyle: CSSProperties = {
    fontSize: 11,
    color: "var(--text-tertiary)",
    marginTop: "var(--space-1)",
    fontFamily: "var(--font-mono)",
  };

  const actionRowStyle: CSSProperties = {
    display: "flex",
    gap: "var(--space-2)",
  };

  const tableCardStyle: CSSProperties = {
    background: "var(--bg-card)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-xl)",
    overflow: "hidden",
  };

  const thStyle: CSSProperties = {
    textAlign: "left",
    padding: "var(--space-3)",
    fontWeight: 500,
    color: "var(--text-primary)",
    fontSize: "var(--text-sm)",
    background: "var(--bg-tertiary)",
  };

  const tdStyle: CSSProperties = {
    padding: "var(--space-3)",
    color: "var(--text-primary)",
    fontSize: "var(--text-sm)",
    borderTop: "1px solid var(--border-primary)",
  };

  const sectionHeaderStyle: CSSProperties = {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
  };

  return (
    <div style={pageStyle}>
      <div style={headerRowStyle}>
        <h2 style={titleStyle}>Worker 审批</h2>
        <Button
          variant="primary"
          size="sm"
          icon={<Plus size={14} />}
          onClick={() => setDeployOpen(true)}
        >
          添加 Worker
        </Button>
      </div>

      <DeployWorkerModal
        open={deployOpen}
        onClose={() => setDeployOpen(false)}
        onDeployed={load}
      />

      {error && <div style={errorStyle}>{error}</div>}

      {approvedToken && (
        <div style={tokenBannerStyle}>
          <div style={tokenTitleStyle}>
            Worker {approvedToken.id.slice(0, 12)} 已批准
          </div>
          <div style={tokenValueStyle}>
            Token: {approvedToken.token}
          </div>
          <div>
            <Button
              variant="secondary"
              size="sm"
              onClick={() => setApprovedToken(null)}
            >
              关闭
            </Button>
          </div>
        </div>
      )}

      {/* Join Token management section */}
      <div style={sectionHeaderStyle}>
        <h3 style={sectionTitleStyle}>Join Token 管理</h3>
        <Button
          variant="primary"
          size="sm"
          icon={<KeyRound size={14} />}
          loading={tokenGenState !== "idle"}
          onClick={handleGenerateToken}
        >
          生成 Token
        </Button>
      </div>

      <OrgPickerModal
        open={tokenGenState === "picking_org"}
        onPick={(id) => pendingOrgPick?.resolve(id)}
        onClose={() => pendingOrgPick?.resolve(null)}
      />

      {joinTokens.length > 0 && (
        <div style={{ ...tableCardStyle }}>
          <table style={{ width: "100%", borderCollapse: "collapse", fontSize: 13 }}>
            <thead>
              <tr style={{ borderBottom: "1px solid var(--border-primary)", textAlign: "left" }}>
                <th style={{ padding: "8px 12px", color: "var(--text-tertiary)", fontWeight: 500 }}>Token</th>
                <th style={{ padding: "8px 12px", color: "var(--text-tertiary)", fontWeight: 500 }}>状态</th>
                <th style={{ padding: "8px 12px", color: "var(--text-tertiary)", fontWeight: 500 }}>过期时间</th>
                <th style={{ padding: "8px 12px", color: "var(--text-tertiary)", fontWeight: 500 }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {joinTokens.map((t) => {
                const isExpired = new Date(t.expires_at) < new Date();
                const isConsumed = t.use_count >= t.max_uses;
                const status = isConsumed ? "已使用" : isExpired ? "已过期" : "可用";
                const statusVariant = isConsumed ? "default" : isExpired ? "default" : "success";
                return (
                  <tr key={t.id} style={{ borderBottom: "1px solid var(--border-primary)" }}>
                    <td style={{ padding: "8px 12px", fontFamily: "monospace", fontSize: 12, maxWidth: 300, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                      {t.token.slice(0, 20)}...
                    </td>
                    <td style={{ padding: "8px 12px" }}>
                      <Badge variant={statusVariant as "success" | "default"} size="sm">{status}</Badge>
                    </td>
                    <td style={{ padding: "8px 12px", color: "var(--text-secondary)" }}>
                      {new Date(t.expires_at).toLocaleString("zh-CN")}
                    </td>
                    <td style={{ padding: "8px 12px" }}>
                      <div style={{ display: "flex", gap: 4 }}>
                        <button
                          title="复制完整 Token"
                          onClick={() => {
                            navigator.clipboard.writeText(t.token);
                            setCopiedToken(t.id);
                            setTimeout(() => setCopiedToken(null), 2000);
                            addToast("success", "Token 已复制到剪贴板");
                          }}
                          style={{ padding: 4, border: "1px solid var(--border-primary)", borderRadius: "var(--radius-sm)", background: "transparent", cursor: "pointer", color: "var(--text-secondary)", display: "flex", alignItems: "center" }}
                        >
                          {copiedToken === t.id ? <Check size={14} color="var(--success)" /> : <Copy size={14} />}
                        </button>
                        {!isConsumed && (
                          <button
                            title="删除 Token"
                            onClick={async () => {
                              try {
                                await api.deleteJoinToken(t.id);
                                addToast("success", "Token 已删除");
                                await load();
                              } catch {
                                addToast("error", "删除失败");
                              }
                            }}
                            style={{ padding: 4, border: "1px solid var(--border-primary)", borderRadius: "var(--radius-sm)", background: "transparent", cursor: "pointer", color: "var(--text-tertiary)", display: "flex", alignItems: "center" }}
                          >
                            <Trash2 size={14} />
                          </button>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {/* Pending section */}
      <div style={sectionHeaderStyle}>
        <h3 style={sectionTitleStyle}>待审批</h3>
        <Badge variant="warning">{pending.length}</Badge>
      </div>

      {loading ? (
        <div style={loadingStyle}>加载中...</div>
      ) : pending.length === 0 ? (
        <div style={emptyStyle}>无待审批 Worker</div>
      ) : (
        <div style={{ display: "grid", gap: "var(--space-3)" }}>
          {pending.map((w) => (
            <div key={w.id} style={pendingCardStyle}>
              <div style={cardRowStyle}>
                <div>
                  <div style={workerNameStyle}>{w.name}</div>
                  <div style={workerMetaStyle}>
                    hostname: {w.hostname} · protocol: v{w.protocol_version} · applied: {w.applied_at ? new Date(w.applied_at).toLocaleString("zh-CN") : "-"}
                  </div>
                  <div style={workerIdStyle}>{w.id}</div>
                </div>
                <div style={actionRowStyle}>
                  <Button
                    variant="primary"
                    size="sm"
                    onClick={() => handleApprove(w.id)}
                  >
                    批准
                  </Button>
                  <Button
                    variant="danger"
                    size="sm"
                    onClick={() => handleReject(w.id)}
                  >
                    拒绝
                  </Button>
                </div>
              </div>
            </div>
          ))}
        </div>
      )}

      {/* All workers section */}
      <div style={sectionHeaderStyle}>
        <h3 style={sectionTitleStyle}>所有 Worker</h3>
        <Badge variant="default">{all.length}</Badge>
      </div>

      <div style={tableCardStyle}>
        <table style={{ width: "100%", borderCollapse: "collapse" }}>
          <thead>
            <tr>
              <th style={thStyle}>名称</th>
              <th style={thStyle}>Hostname</th>
              <th style={thStyle}>协议</th>
              <th style={thStyle}>状态</th>
            </tr>
          </thead>
          <tbody>
            {all.map((w) => (
              <tr key={w.id}>
                <td style={tdStyle}>
                  <Link to={`/workers/${w.id}`} style={{ color: "var(--brand-primary)", textDecoration: "none" }}>
                    {w.name}
                  </Link>
                </td>
                <td style={tdStyle}>{w.hostname}</td>
                <td style={tdStyle}>v{w.protocol_version}</td>
                <td style={tdStyle}>
                  <StatusBadge status={w.status} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
