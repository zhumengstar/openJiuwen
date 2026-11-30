// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback } from "react";
import { api, type UserListResponse } from "../api/client.js";

export function UserList() {
  const [data, setData] = useState<UserListResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [showCreate, setShowCreate] = useState(false);
  const [newUser, setNewUser] = useState({
    username: "",
    password: "",
    display_name: "",
    organization_id: "",
    is_org_admin: false,
  });

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      setData(await api.getUsers({ limit: 100 }));
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to load users");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    load();
  }, [load]);

  const handleCreate = async () => {
    if (!newUser.username || !newUser.password) return;
    try {
      await api.createUser({
        username: newUser.username,
        password: newUser.password,
        display_name: newUser.display_name || undefined,
        organization_id: newUser.organization_id || null,
        is_org_admin: newUser.is_org_admin,
      });
      setNewUser({ username: "", password: "", display_name: "", organization_id: "", is_org_admin: false });
      setShowCreate(false);
      await load();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to create user");
    }
  };

  return (
    <div>
      <div style={{ display: "flex", justifyContent: "space-between", marginBottom: 16 }}>
        <h2 style={{ fontSize: 20, fontWeight: 600 }}>用户列表 ({data?.users?.length ?? 0})</h2>
        <button
          onClick={() => setShowCreate(!showCreate)}
          style={{
            padding: "6px 14px", background: "#2563eb", color: "white",
            border: "none", borderRadius: 4, fontSize: 13, cursor: "pointer",
          }}
        >
          {showCreate ? "取消" : "+ 新建用户"}
        </button>
      </div>

      {showCreate && (
        <div style={{
          background: "white", padding: 16, marginBottom: 16, borderRadius: 8,
          display: "flex", gap: 12, flexWrap: "wrap", alignItems: "flex-end",
        }}>
          <div>
            <label style={{ fontSize: 12, color: "#6b7280", display: "block" }}>用户名</label>
            <input value={newUser.username} onChange={(e) => setNewUser({ ...newUser, username: e.target.value })} style={inputStyle} />
          </div>
          <div>
            <label style={{ fontSize: 12, color: "#6b7280", display: "block" }}>密码</label>
            <input type="password" value={newUser.password} onChange={(e) => setNewUser({ ...newUser, password: e.target.value })} style={inputStyle} />
          </div>
          <div>
            <label style={{ fontSize: 12, color: "#6b7280", display: "block" }}>显示名</label>
            <input value={newUser.display_name} onChange={(e) => setNewUser({ ...newUser, display_name: e.target.value })} style={inputStyle} />
          </div>
          <div>
            <label style={{ fontSize: 12, color: "#6b7280", display: "block" }}>组织 ID</label>
            <input placeholder="可选" value={newUser.organization_id} onChange={(e) => setNewUser({ ...newUser, organization_id: e.target.value })} style={inputStyle} />
          </div>
          <label style={{ display: "flex", alignItems: "center", gap: 4, fontSize: 13 }}>
            <input type="checkbox" checked={newUser.is_org_admin} onChange={(e) => setNewUser({ ...newUser, is_org_admin: e.target.checked })} />
            组织管理员
          </label>
          <button onClick={handleCreate} style={{ padding: "8px 16px", background: "#059669", color: "white", border: "none", borderRadius: 4, cursor: "pointer" }}>
            创建
          </button>
        </div>
      )}

      {error && (
        <div style={{ padding: 12, background: "#fee2e2", color: "#991b1b", borderRadius: 4, marginBottom: 16 }}>
          {error}
        </div>
      )}

      <div style={{ background: "white", borderRadius: 8, overflow: "hidden" }}>
        <table style={{ width: "100%", borderCollapse: "collapse", fontSize: 13 }}>
          <thead>
            <tr style={{ background: "#f9fafb" }}>
              <th style={thStyle}>用户名</th>
              <th style={thStyle}>显示名</th>
              <th style={thStyle}>角色</th>
              <th style={thStyle}>状态</th>
              <th style={thStyle}>组织</th>
              <th style={thStyle}>最后登录</th>
              <th style={thStyle}>操作</th>
            </tr>
          </thead>
          <tbody>
            {loading ? (
              <tr><td colSpan={7} style={{ textAlign: "center", padding: 40, color: "#6b7280" }}>加载中...</td></tr>
            ) : data?.users.map((u) => (
              <tr key={u.id} style={{ borderTop: "1px solid #f3f4f6" }}>
                <td style={tdStyle}>{u.username}</td>
                <td style={tdStyle}>{u.display_name || "-"}</td>
                <td style={tdStyle}>
                  {u.is_super_admin ? (
                    <span style={{ color: "#dc2626", fontWeight: 500 }}>超级管理员</span>
                  ) : u.is_org_admin ? (
                    <span style={{ color: "#2563eb" }}>组织管理员</span>
                  ) : (
                    <span style={{ color: "#6b7280" }}>普通用户</span>
                  )}
                </td>
                <td style={tdStyle}>
                  <span style={{
                    padding: "2px 8px",
                    borderRadius: 4,
                    fontSize: 11,
                    fontWeight: 500,
                    background: u.status === "active" ? "#dcfce7" : u.status === "suspended" ? "#fef3c7" : u.status === "deleted" ? "#fee2e2" : "#f3f4f6",
                    color: u.status === "active" ? "#166534" : u.status === "suspended" ? "#92400e" : u.status === "deleted" ? "#991b1b" : "#374151",
                  }}>
                    {u.status === "active" ? "正常" : u.status === "suspended" ? "已停用" : u.status === "deleted" ? "已删除" : u.status}
                  </span>
                </td>
                <td style={tdStyle}>{u.organization_id?.slice(0, 8) ?? "-"}</td>
                <td style={tdStyle}>{u.last_login_at ? new Date(u.last_login_at).toLocaleString("zh-CN") : "从未"}</td>
                <td style={tdStyle}>
                  {u.username !== "admin" && u.username !== "system" && (
                    <div style={{ display: "flex", gap: 4, flexWrap: "wrap" }}>
                      {u.status === "active" && (
                        <button
                          onClick={async () => {
                            if (!confirm(`确定要停用用户「${u.username}」吗？停用后该用户将无法登录。`)) return;
                            try {
                              await api.disableUser(u.id);
                              setError(null);
                              await load();
                            } catch (e) {
                              setError("停用失败: " + String(e));
                            }
                          }}
                          style={{ padding: "2px 8px", fontSize: 12, border: "1px solid #f59e0b", borderRadius: 4, background: "transparent", color: "#f59e0b", cursor: "pointer" }}
                        >
                          停用
                        </button>
                      )}
                      {(u.status === "suspended" || u.status === "deleted") && (
                        <button
                          onClick={async () => {
                            try {
                              await api.enableUser(u.id);
                              setError(null);
                              await load();
                            } catch (e) {
                              setError("启用失败: " + String(e));
                            }
                          }}
                          style={{ padding: "2px 8px", fontSize: 12, border: "1px solid #059669", borderRadius: 4, background: "transparent", color: "#059669", cursor: "pointer" }}
                        >
                          启用
                        </button>
                      )}
                      <button
                        onClick={async () => {
                          if (!confirm(`确定要软删除用户「${u.username}」吗？（状态置为 deleted）`)) return;
                          try {
                            await api.deleteUser(u.id);
                            setError(null);
                            await load();
                          } catch (e) {
                            setError("删除失败: " + String(e));
                          }
                        }}
                        style={{ padding: "2px 8px", fontSize: 12, border: "1px solid #ef4444", borderRadius: 4, background: "transparent", color: "#ef4444", cursor: "pointer" }}
                      >
                        软删除
                      </button>
                      <button
                        onClick={async () => {
                          if (!confirm(`物理删除「${u.username}」？\n这将永久删除该用户及其所有关联数据（会话/技能/配置），不可恢复！`)) return;
                          try {
                            await api.physicallyDeleteUser(u.id);
                            setError(null);
                            await load();
                          } catch (e) {
                            setError("物理删除失败: " + String(e));
                          }
                        }}
                        style={{ padding: "2px 8px", fontSize: 12, border: "1px solid #991b1b", borderRadius: 4, background: "#991b1b", color: "white", cursor: "pointer" }}
                      >
                        物理删除
                      </button>
                    </div>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

const thStyle: React.CSSProperties = { textAlign: "left", padding: "10px 12px", fontWeight: 500, color: "#374151" };
const tdStyle: React.CSSProperties = { padding: "10px 12px", color: "#111827" };
const inputStyle: React.CSSProperties = {
  padding: "6px 10px", border: "1px solid #d1d5db", borderRadius: 4, fontSize: 13, minWidth: 120,
};
