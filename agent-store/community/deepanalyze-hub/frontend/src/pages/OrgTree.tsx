// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState } from "react";
import { api, type OrgNode } from "../api/client.js";
import { OrgTreeNode, type OrgTreeNodeData } from "../components/hub/OrgTreeNode.js";
import { Badge } from "../components/ui/Badge.js";
import { Button } from "../components/ui/Button.js";

function toTreeNode(node: OrgNode): OrgTreeNodeData {
  return {
    id: node.id,
    name: node.name,
    code: node.code,
    type: node.type,
    level: node.level,
    user_count: node.user_count,
    children: node.children?.map(toTreeNode),
  };
}

const ICON_MAP: Record<string, string> = {
  company: "🏢",
  department: "📁",
  team: "👥",
};

type PanelMode = "view" | "addChild" | "rename" | "move" | "delete";

export function OrgTree() {
  const [tree, setTree] = useState<OrgNode | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [panelMode, setPanelMode] = useState<PanelMode>("view");
  const [childName, setChildName] = useState("");
  const [childCode, setChildCode] = useState("");
  const [childType, setChildType] = useState("department");
  const [renameName, setRenameName] = useState("");
  const [renameCode, setRenameCode] = useState("");
  const [renameQuota, setRenameQuota] = useState("");
  const [childQuota, setChildQuota] = useState("");
  const [moveParentId, setMoveParentId] = useState("");
  const [busy, setBusy] = useState(false);

  const reload = () => {
    setLoading(true);
    api.getOrgTree()
      .then((res) => {
        setTree(res.tree);
        setLoading(false);
      })
      .catch((err) => {
        console.error("Failed to load org tree:", err);
        setError(err instanceof Error ? err.message : String(err));
        setLoading(false);
      });
  };

  useEffect(() => { reload(); }, []);

  const findNode = (node: OrgNode, id: string): OrgNode | undefined => {
    if (node.id === id) return node;
    return (node.children ?? [])
      .map((c) => findNode(c, id))
      .find((r): r is OrgNode => r !== undefined);
  };

  // Flatten the tree for the move-parent dropdown (excludes selected node + descendants)
  const flatten = (node: OrgNode, out: OrgNode[] = []): OrgNode[] => {
    out.push(node);
    for (const c of node.children ?? []) flatten(c, out);
    return out;
  };

  const selectedNode = (tree && selectedId ? findNode(tree, selectedId) : null) ?? tree;

  const resetPanel = () => {
    setPanelMode("view");
    setChildName("");
    setChildCode("");
    setChildQuota("");
    setRenameName("");
    setRenameCode("");
    setRenameQuota("");
    setMoveParentId("");
  };

  const handleAddChild = async () => {
    if (!selectedNode || !childName.trim() || !childCode.trim()) return;
    const mw = childQuota.trim() === "" ? null : Number(childQuota);
    if (mw !== null && (!Number.isInteger(mw) || mw < 0)) {
      setError("Worker 配额必须是非负整数或留空");
      return;
    }
    setBusy(true);
    try {
      await api.createChildOrg(selectedNode.id, {
        name: childName.trim(),
        code: childCode.trim(),
        type: childType,
        max_workers: mw,
      });
      resetPanel();
      reload();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleRename = async () => {
    if (!selectedNode || !renameName.trim() || !renameCode.trim()) return;
    const mw = renameQuota.trim() === "" ? null : Number(renameQuota);
    if (mw !== null && (!Number.isInteger(mw) || mw < 0)) {
      setError("Worker 配额必须是非负整数或留空");
      return;
    }
    setBusy(true);
    try {
      await api.updateOrg(selectedNode.id, {
        name: renameName.trim(),
        code: renameCode.trim(),
        max_workers: mw,
      });
      resetPanel();
      reload();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleDelete = async () => {
    if (!selectedNode) return;
    setBusy(true);
    try {
      await api.deleteOrg(selectedNode.id);
      setSelectedId(null);
      resetPanel();
      reload();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleMove = async () => {
    if (!selectedNode) return;
    setBusy(true);
    try {
      const target = moveParentId === "" ? null : moveParentId;
      await api.moveOrg(selectedNode.id, target);
      resetPanel();
      reload();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  };

  if (loading) {
    return (
      <div style={{ padding: 40, textAlign: "center", color: "var(--text-tertiary)" }}>
        加载中...
      </div>
    );
  }

  if (error) {
    return (
      <div style={{ padding: 40, textAlign: "center", color: "var(--error)" }}>
        加载失败：{error}
        <div style={{ marginTop: 12 }}>
          <Button variant="secondary" size="sm" onClick={() => { setError(null); reload(); }}>
            重试
          </Button>
        </div>
      </div>
    );
  }

  if (!tree) {
    return (
      <div style={{ padding: 40, textAlign: "center", color: "var(--text-tertiary)" }}>
        无数据
      </div>
    );
  }

  // Candidates for "move parent": every org except the selected one and its descendants
  const isDescendantOf = (candidate: OrgNode, targetId: string): boolean => {
    if (candidate.id === targetId) return true;
    return (candidate.children ?? []).some((c) => isDescendantOf(c, targetId));
  };
  const moveCandidates = flatten(tree).filter(
    (o) => !isDescendantOf(o, selectedNode?.id ?? ""),
  );

  const inputStyle: React.CSSProperties = {
    padding: "6px 10px",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-sm)",
    fontSize: 13,
    background: "var(--bg-primary)",
    color: "var(--text-primary)",
  };

  return (
    <div style={{ display: "grid", gridTemplateColumns: "1fr 320px", gap: "var(--space-4)" }}>
      {/* 左侧：树 */}
      <div
        style={{
          background: "var(--bg-card)",
          border: "1px solid var(--border-primary)",
          borderRadius: "var(--radius-xl)",
          padding: "var(--space-4)",
        }}
      >
        <OrgTreeNode
          node={toTreeNode(tree)}
          selectedId={selectedNode?.id}
          onSelect={(n) => { setSelectedId(n.id); resetPanel(); }}
        />
      </div>

      {/* 右侧：详情侧栏 */}
      <div
        style={{
          background: "var(--bg-card)",
          border: "1px solid var(--border-primary)",
          borderRadius: "var(--radius-xl)",
          padding: "var(--space-5)",
          height: "fit-content",
          position: "sticky",
          top: "var(--space-6)",
        }}
      >
        {selectedNode && (
          <>
            <div
              style={{
                display: "flex",
                alignItems: "center",
                gap: "var(--space-2)",
                marginBottom: "var(--space-3)",
              }}
            >
              <span style={{ fontSize: 24 }}>
                {ICON_MAP[selectedNode.type] ?? "🏢"}
              </span>
              <div>
                <div style={{ fontSize: "var(--text-lg)", fontWeight: 600 }}>
                  {selectedNode.name}
                </div>
                <div
                  style={{
                    fontSize: "var(--text-xs)",
                    color: "var(--text-tertiary)",
                    fontFamily: "var(--font-mono)",
                  }}
                >
                  {selectedNode.code}
                </div>
              </div>
            </div>
            <div
              style={{
                display: "flex",
                gap: "var(--space-2)",
                marginBottom: "var(--space-4)",
              }}
            >
              <Badge>{selectedNode.type}</Badge>
              <Badge variant="info">Level {selectedNode.level}</Badge>
              {selectedNode.user_count != null && (
                <Badge variant="success">{selectedNode.user_count} 成员</Badge>
              )}
              <Badge variant={selectedNode.max_workers == null ? "default" : "warning"}>
                Worker 配额：{selectedNode.max_workers == null ? "不限" : selectedNode.max_workers}
              </Badge>
            </div>

            {/* Action buttons */}
            <div style={{ display: "flex", flexWrap: "wrap", gap: "var(--space-2)", marginBottom: "var(--space-3)" }}>
              <Button variant="secondary" size="sm" onClick={() => { setPanelMode(panelMode === "addChild" ? "view" : "addChild"); }}>
                添加子节点
              </Button>
              <Button variant="secondary" size="sm" onClick={() => {
                setPanelMode(panelMode === "rename" ? "view" : "rename");
                setRenameName(selectedNode.name);
                setRenameCode(selectedNode.code);
                setRenameQuota(selectedNode.max_workers == null ? "" : String(selectedNode.max_workers));
              }}>
                重命名
              </Button>
              <Button variant="secondary" size="sm" onClick={() => { setPanelMode(panelMode === "move" ? "view" : "move"); setMoveParentId(selectedNode.parent_id ?? ""); }}>
                移动
              </Button>
              {selectedNode.parent_id !== null && (
                <Button variant="danger" size="sm" onClick={() => { setPanelMode(panelMode === "delete" ? "view" : "delete"); }}>
                  删除
                </Button>
              )}
            </div>
          </>
        )}

        {/* Add child panel */}
        {panelMode === "addChild" && selectedNode && (
          <div style={{ marginTop: 12, padding: 16, background: "var(--bg-secondary)", borderRadius: "var(--radius-md)", display: "flex", flexDirection: "column", gap: 8 }}>
            <div style={{ fontSize: 13, fontWeight: 600, color: "var(--text-primary)" }}>
              在「{selectedNode.name}」下创建子组织
            </div>
            <input type="text" placeholder="组织名称" value={childName} onChange={(e) => setChildName(e.target.value)} style={inputStyle} />
            <input type="text" placeholder="组织代码" value={childCode} onChange={(e) => setChildCode(e.target.value)} style={inputStyle} />
            <select value={childType} onChange={(e) => setChildType(e.target.value)} style={inputStyle}>
              <option value="company">公司</option>
              <option value="department">部门</option>
              <option value="team">团队</option>
            </select>
            <input
              type="number"
              min={0}
              placeholder="Worker 配额（留空 = 不限）"
              value={childQuota}
              onChange={(e) => setChildQuota(e.target.value)}
              style={inputStyle}
            />
            <div style={{ display: "flex", gap: 8 }}>
              <Button variant="primary" size="sm" onClick={handleAddChild} disabled={busy || !childName.trim() || !childCode.trim()}>
                {busy ? "创建中..." : "创建"}
              </Button>
              <Button variant="secondary" size="sm" onClick={resetPanel}>取消</Button>
            </div>
          </div>
        )}

        {/* Rename panel */}
        {panelMode === "rename" && selectedNode && (
          <div style={{ marginTop: 12, padding: 16, background: "var(--bg-secondary)", borderRadius: "var(--radius-md)", display: "flex", flexDirection: "column", gap: 8 }}>
            <div style={{ fontSize: 13, fontWeight: 600, color: "var(--text-primary)" }}>
              重命名「{selectedNode.name}」
            </div>
            <input type="text" placeholder="组织名称" value={renameName} onChange={(e) => setRenameName(e.target.value)} style={inputStyle} />
            <input type="text" placeholder="组织代码" value={renameCode} onChange={(e) => setRenameCode(e.target.value)} style={inputStyle} />
            <input
              type="number"
              min={0}
              placeholder="Worker 配额（留空 = 不限）"
              value={renameQuota}
              onChange={(e) => setRenameQuota(e.target.value)}
              style={inputStyle}
            />
            <div style={{ fontSize: 12, color: "var(--text-tertiary)" }}>
              配额作用于本组织子树（含后代）的 active worker 数；留空表示不受限，沿用上级限制。
            </div>
            <div style={{ display: "flex", gap: 8 }}>
              <Button variant="primary" size="sm" onClick={handleRename} disabled={busy || !renameName.trim() || !renameCode.trim()}>
                {busy ? "保存中..." : "保存"}
              </Button>
              <Button variant="secondary" size="sm" onClick={resetPanel}>取消</Button>
            </div>
          </div>
        )}

        {/* Move panel */}
        {panelMode === "move" && selectedNode && (
          <div style={{ marginTop: 12, padding: 16, background: "var(--bg-secondary)", borderRadius: "var(--radius-md)", display: "flex", flexDirection: "column", gap: 8 }}>
            <div style={{ fontSize: 13, fontWeight: 600, color: "var(--text-primary)" }}>
              移动「{selectedNode.name}」到新父组织
            </div>
            <select value={moveParentId} onChange={(e) => setMoveParentId(e.target.value)} style={inputStyle}>
              <option value="">（顶层 — 无父组织）</option>
              {moveCandidates.map((o) => (
                <option key={o.id} value={o.id}>
                  {"  ".repeat(o.level)}{o.name} ({o.code})
                </option>
              ))}
            </select>
            <div style={{ fontSize: 12, color: "var(--text-tertiary)" }}>
              系统会自动检测循环依赖，防止把组织移动到其自身的子节点下。
            </div>
            <div style={{ display: "flex", gap: 8 }}>
              <Button variant="primary" size="sm" onClick={handleMove} disabled={busy}>
                {busy ? "移动中..." : "移动"}
              </Button>
              <Button variant="secondary" size="sm" onClick={resetPanel}>取消</Button>
            </div>
          </div>
        )}

        {/* Delete confirm */}
        {panelMode === "delete" && selectedNode && (
          <div style={{ marginTop: 12, padding: 16, background: "var(--error-light)", border: "1px solid var(--error)", borderRadius: "var(--radius-md)", display: "flex", flexDirection: "column", gap: 8 }}>
            <div style={{ fontSize: 13, fontWeight: 600, color: "var(--error-dark)" }}>
              确认删除「{selectedNode.name}」？
            </div>
            <div style={{ fontSize: 12, color: "var(--text-secondary)" }}>
              仅允许删除叶子节点且无关联用户/Worker。如有子节点或关联资源，需先清理。
            </div>
            <div style={{ display: "flex", gap: 8 }}>
              <Button variant="danger" size="sm" onClick={handleDelete} disabled={busy}>
                {busy ? "删除中..." : "确认删除"}
              </Button>
              <Button variant="secondary" size="sm" onClick={resetPanel}>取消</Button>
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
