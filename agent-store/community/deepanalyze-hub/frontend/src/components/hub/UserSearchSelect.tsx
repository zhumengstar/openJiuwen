// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, type CSSProperties } from "react";
import { api } from "../../api/client.js";

/* -------------------------------------------------------------------------- */
/*  Types                                                                     */
/* -------------------------------------------------------------------------- */

export interface DeployUser {
  id: string;
  display_name: string | null;
  username: string;
  org_id: string | null;
  org_path: string | null;
}

export interface PickedUser {
  id: string;
  display_name: string | null;
  org_id: string | null;
}

interface Props {
  onPick: (user: PickedUser & { username: string; org_path: string | null }) => void;
  value: PickedUser | null;
}

/* -------------------------------------------------------------------------- */
/*  Component                                                                 */
/* -------------------------------------------------------------------------- */

export function UserSearchSelect({ onPick, value }: Props) {
  const [query, setQuery] = useState("");
  const [debouncedQuery, setDebouncedQuery] = useState("");
  const [results, setResults] = useState<DeployUser[]>([]);
  const [loading, setLoading] = useState(false);

  /* ----- debounce query by 200ms ----- */
  useEffect(() => {
    const timer = setTimeout(() => setDebouncedQuery(query), 200);
    return () => clearTimeout(timer);
  }, [query]);

  /* ----- fetch results when debounced query changes ----- */
  useEffect(() => {
    if (debouncedQuery.trim().length < 2) {
      setResults([]);
      return;
    }
    let cancelled = false;
    setLoading(true);
    api.searchUsersForDeploy(debouncedQuery.trim())
      .then((r) => {
        if (!cancelled) setResults(r.users);
      })
      .catch(() => {
        if (!cancelled) setResults([]);
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [debouncedQuery]);

  /* ----- styles ----- */

  const inputStyle: CSSProperties = {
    width: "100%",
    height: 36,
    padding: "0 var(--space-3)",
    background: "var(--bg-primary)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-sm)",
    color: "var(--text-primary)",
    outline: "none",
    fontFamily: "var(--font-sans)",
    boxSizing: "border-box",
  };

  const hintStyle: CSSProperties = {
    color: "var(--text-tertiary)",
    fontSize: "var(--text-sm)",
    padding: "var(--space-1) var(--space-2)",
  };

  const resultRowStyle = (isSelected: boolean): CSSProperties => ({
    padding: "var(--space-2) var(--space-3)",
    cursor: "pointer",
    background: isSelected ? "var(--brand-light)" : "transparent",
    borderBottom: "1px solid var(--border-primary)",
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    transition: "background var(--transition-fast)",
  });

  const nameStyle: CSSProperties = {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)",
    color: "var(--text-primary)",
  };

  const orgStyle: CSSProperties = {
    fontSize: "var(--text-xs)",
    color: "var(--text-tertiary)",
  };

  const selectedBoxStyle: CSSProperties = {
    marginTop: "var(--space-2)",
    padding: "var(--space-2) var(--space-3)",
    background: "var(--bg-secondary)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-sm)",
    color: "var(--text-primary)",
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    gap: "var(--space-2)",
  };

  const clearBtnStyle: CSSProperties = {
    border: "none",
    background: "transparent",
    color: "var(--text-tertiary)",
    cursor: "pointer",
    fontSize: "var(--text-sm)",
    padding: 0,
    outline: "none",
  };

  /* ----- render ----- */

  return (
    <div>
      <input
        type="text"
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        placeholder="搜索用户名 / 邮箱 / 部门..."
        style={inputStyle}
        onFocus={(e) => {
          e.currentTarget.style.borderColor = "var(--border-focus)";
        }}
        onBlur={(e) => {
          e.currentTarget.style.borderColor = "var(--border-primary)";
        }}
      />

      {loading && <div style={hintStyle}>搜索中...</div>}

      {!loading && results.length === 0 && debouncedQuery.trim().length >= 2 && (
        <div style={hintStyle}>无匹配用户</div>
      )}

      {results.map((u) => (
        <div
          key={u.id}
          onClick={() => {
            onPick(u);
            setQuery("");
            setResults([]);
          }}
          onMouseEnter={(e) => {
            if (value?.id !== u.id) {
              e.currentTarget.style.background = "var(--bg-hover)";
            }
          }}
          onMouseLeave={(e) => {
            if (value?.id !== u.id) {
              e.currentTarget.style.background = "transparent";
            }
          }}
          style={resultRowStyle(value?.id === u.id)}
        >
          <span style={nameStyle}>{u.display_name ?? u.username}</span>
          <span style={orgStyle}>({u.org_path ?? "无组织"})</span>
        </div>
      ))}

      {value && (
        <div style={selectedBoxStyle}>
          <span>
            已选：<strong>{value.display_name}</strong>
            {value.org_id && (
              <span style={{ color: "var(--text-tertiary)", marginLeft: "var(--space-1)" }}>
                ({value.org_id})
              </span>
            )}
          </span>
          <button
            type="button"
            style={clearBtnStyle}
            onClick={() => onPick({ id: "", display_name: null, org_id: null, username: "", org_path: null })}
            aria-label="清除选择"
          >
            ✕
          </button>
        </div>
      )}
    </div>
  );
}

export default UserSearchSelect;
