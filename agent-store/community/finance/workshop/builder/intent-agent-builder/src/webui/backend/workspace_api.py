"""Session Workspace 文件 API：列表 / 上传 / 下载 / 删除（L2 §4、FEAT-003）。

路由薄层：参数提取与错误映射（WorkspaceError → 400/404，不回显绝对路径）；
文件系统逻辑全部在 WorkspaceManager（workspaces.py）。
所有端点先经 SessionStore 校验会话存在，再绑定该 Session 操作。
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from tempfile import NamedTemporaryFile

from fastapi import FastAPI, File, HTTPException, Query, UploadFile
from fastapi.responses import FileResponse, JSONResponse

from webui.backend.sessions import SessionStore, require_session
from webui.backend.workspaces import (
    WorkspaceError,
    WorkspaceManager,
    normalize_relative_path,
)

_MAX_UPLOAD_BYTES = 64 * 1024 * 1024
#: 分块大小：上传流式落盘（不整文件读入内存），1MiB/块。
_UPLOAD_CHUNK_BYTES = 1024 * 1024


def _error_response(exc: WorkspaceError) -> HTTPException:
    """WorkspaceError → HTTP 错误（400/404），detail 公共安全。"""
    if exc.reason in ("file not found", "session workspace does not exist"):
        return HTTPException(status_code=404, detail=exc.reason)
    return HTTPException(status_code=400, detail=exc.reason)


def install_workspace_routes(app: FastAPI, store: SessionStore, workspaces: WorkspaceManager) -> None:
    """装配 workspace API（L2 §4）：树/上传/下载/删除，全部绑定 session_id。"""

    def _require_session(session_id: str) -> None:
        """校验 id 形状与会话记录存在（软删会话不允许再操作文件）。"""
        require_session(store, session_id)

    @app.get("/api/sessions/{session_id}/workspace/tree")
    async def list_tree(session_id: str) -> JSONResponse:
        """文件树：仅当前 Session（VER-002），不出现其它会话或全局目录。"""
        _require_session(session_id)
        try:
            entries = await asyncio.to_thread(workspaces.list_tree, session_id)
        except WorkspaceError as exc:
            raise _error_response(exc) from exc
        return JSONResponse(content={"entries": entries})

    @app.post("/api/sessions/{session_id}/workspace/upload")
    async def upload_file(
        session_id: str,
        path: str = Query(min_length=1),
        file: UploadFile = File(),
    ) -> JSONResponse:
        """上传写入当前 Session 用途目录（US-003/VER-005）。

        ``path`` 为工作区相对路径（前端按 build-types 的 ``target`` 拼接，
        如 ``requirements/intents.csv``）；服务端校验 Session 边界后
        分块流式落盘（大文件不整读入内存），累计超限 413 并清理半成品，
        块写入经线程池执行（不阻塞事件循环）。
        """
        _require_session(session_id)
        try:
            target = workspaces.prepare_write_target(session_id, path)
        except WorkspaceError as exc:
            raise _error_response(exc) from exc
        written = 0
        temporary: Path | None = None
        try:
            with NamedTemporaryFile(
                mode="wb",
                dir=target.parent,
                prefix=f".{target.name}.",
                suffix=".upload",
                delete=False,
            ) as sink:
                temporary = Path(sink.name)
                while True:
                    chunk = await file.read(_UPLOAD_CHUNK_BYTES)
                    if not chunk:
                        break
                    written += len(chunk)
                    if written > _MAX_UPLOAD_BYTES:
                        raise HTTPException(
                            status_code=413,
                            detail="uploaded file exceeds size limit",
                        )
                    await asyncio.to_thread(sink.write, chunk)
            # 同目录临时文件替换确保提交原子性：失败时旧目标保持不变。
            await asyncio.to_thread(temporary.replace, target)
        except BaseException:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
            raise
        return JSONResponse(content={"path": normalize_relative_path(path)}, status_code=201)

    @app.get("/api/sessions/{session_id}/workspace/files")
    async def download_file(session_id: str, path: str = Query(min_length=1)) -> FileResponse:
        """下载工作区文件；下载名用相对路径文件名，不泄露服务端路径。"""
        _require_session(session_id)
        try:
            target = workspaces.read_file(session_id, path)
        except WorkspaceError as exc:
            raise _error_response(exc) from exc
        return FileResponse(target, filename=target.name)

    @app.delete("/api/sessions/{session_id}/workspace/files")
    async def delete_file(
        session_id: str,
        path: str = Query(min_length=1),
        confirm: bool = Query(default=False),
    ) -> JSONResponse:
        """删除文件；必须 confirm=true（VER-004），目录不可删。"""
        _require_session(session_id)
        if not confirm:
            raise HTTPException(status_code=400, detail="confirm=true is required to delete")
        try:
            await asyncio.to_thread(workspaces.delete_file, session_id, path)
        except WorkspaceError as exc:
            raise _error_response(exc) from exc
        return JSONResponse(content={"deleted": path}, status_code=200)
