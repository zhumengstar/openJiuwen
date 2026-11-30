// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, type ReactNode } from "react";
import { api, type OrgNode } from "../../api/client.js";

interface Props {
  open: boolean;
  onPick: (orgId: string) => void;
  onClose: () => void;
}

export function OrgPickerModal({ open, onPick, onClose }: Props) {
  const [tree, setTree] = useState<OrgNode | null>(null);
  const [selected, setSelected] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    api.getOrgTree().then((r) => setTree(r.tree)).catch(() => setTree(null));
  }, [open]);

  if (!open) return null;

  const renderNode = (node: OrgNode | null, depth = 0): ReactNode => {
    if (!node) return <></>;
    return (
      <>
        <div
          key={node.id}
          onClick={() => setSelected(node.id)}
          style={{
            paddingLeft: `${depth * 16 + 8}px`,
            padding: "8px",
            cursor: "pointer",
            background: selected === node.id ? "var(--bg-active, #e0f0ff)" : "transparent",
            borderRadius: "4px",
          }}
        >
          {node.name} <span style={{ color: "var(--text-muted)" }}>({node.code})</span>
        </div>
        {node.children?.map((c) => renderNode(c, depth + 1))}
      </>
    );
  };

  return (
    <div style={{
      position: "fixed", inset: 0, background: "rgba(0,0,0,0.5)",
      display: "flex", alignItems: "center", justifyContent: "center", zIndex: 1000,
    }}>
      <div style={{ background: "white", padding: 24, borderRadius: 8, minWidth: 400, maxHeight: "80vh", overflow: "auto" }}>
        <h3 style={{ marginTop: 0 }}>选择组织</h3>
        <div style={{ borderBottom: "1px solid #ddd", paddingBottom: 8, marginBottom: 8 }}>
          {renderNode(tree)}
        </div>
        <div style={{ display: "flex", gap: 8, justifyContent: "flex-end" }}>
          <button onClick={onClose}>取消</button>
          <button
            disabled={!selected}
            onClick={() => selected && onPick(selected)}
            style={{ opacity: selected ? 1 : 0.5 }}
          >
            确认
          </button>
        </div>
      </div>
    </div>
  );
}
