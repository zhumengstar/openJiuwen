"""WebUI 后端应用装配：路由注册与前端静态资源服务。

装配边界（L2 §3）：组装配置、build-types、就绪探针（FEAT-001）、
SessionStore 与 sessions 路由（FEAT-002）、WorkspaceManager 与 workspace
路由（FEAT-003）、OrchestratorClient/SessionOrchestrator 与编排对话路由
（FEAT-004）；取消控制路由由 FEAT-005 挂载。

安全约束：所有响应不含 Orchestrator 或专业 Agent 服务地址、不含服务端
绝对路径（FEAT-001 VER-002）；Orchestrator 基址与受信令牌只保留在后端
进程内（``app.state.config``，FEAT-001 VER-003）。
"""

from __future__ import annotations

from pathlib import Path

from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles

from webui.backend.buildtypes import BuildTypesBundle, load_build_types
from webui.backend.config import WebUIDeploymentConfig
from webui.backend.health import ReadinessProbe, install_health_route
from webui.backend.orchestration import SessionOrchestrator
from webui.backend.orchestrator_client import OrchestratorClient
from webui.backend.query_api import install_query_routes
from webui.backend.sessions import SessionStore, install_sessions_routes
from webui.backend.workspace_api import install_workspace_routes
from webui.backend.workspaces import WorkspaceManager

_FRONTEND_DIR = Path(__file__).resolve().parent.parent / "frontend"

#: 状态目录内的 SessionStore SQLite 库文件名（L2 §9：状态目录为存储位置）。
SESSIONS_DB_NAME = "webui.db"


def create_webui_app(config: WebUIDeploymentConfig) -> FastAPI:
    """按部署配置装配 WebUI 后端（含 build-types 加载与模版校验）。"""
    app = FastAPI(
        title=config.agent.name,
        version=config.agent.version,
        description="IntentAgent Builder 统一 WebUI 后端（面向浏览器）",
    )
    # VER-003：后端进程持有完整部署配置（含 Orchestrator 基址），供后续 Feature 读取。
    app.state.config = config
    bundle: BuildTypesBundle = load_build_types(config.build_types.path)

    install_health_route(
        app,
        ReadinessProbe(
            state_root=config.state_root,
            workspace_root=config.workspace_root,
        ),
    )

    store = SessionStore(Path(config.state_root) / SESSIONS_DB_NAME)
    workspaces = WorkspaceManager(workspace_root=config.workspace_root)
    # 编排对话（FEAT-004）：受信通道凭据只进客户端，不下发浏览器。
    orchestrator_client = OrchestratorClient(
        config.orchestrator.base_url,
        token=config.orchestrator.token,
    )
    orchestration = SessionOrchestrator(store, workspaces, orchestrator_client)
    # 活跃轮删除防护：删除会话记录前校验无活跃编排消费（有则 409）。
    install_sessions_routes(app, store, workspaces, is_turn_active=orchestration.is_turn_active)
    install_workspace_routes(app, store, workspaces)
    install_query_routes(app, store, orchestration)
    # 进程内句柄：FEAT-005 控制转发复用客户端；测试替换受信通道实现。
    app.state.orchestrator_client = orchestrator_client
    app.state.orchestration = orchestration

    @app.get("/api/build-types")
    async def build_types() -> JSONResponse:
        """文件需求清单（L2 §4）：名称、格式说明、模版路径、目标目录。"""
        return JSONResponse(content=bundle.public_payload())

    @app.get("/api/templates/{filename}")
    async def download_template(filename: str) -> FileResponse:
        """模版下载；白名单逐字节命中，否则 404（L2 §9，不访问文件系统）。"""
        resolved = bundle.resolve_template(filename)
        if resolved is None:
            raise HTTPException(status_code=404, detail="template not found")
        return FileResponse(resolved, filename=filename)

    # 前端三栏页面骨架（L1 §3.2）；业务区域由 FEAT-002～005 填充。
    app.mount("/", StaticFiles(directory=_FRONTEND_DIR, html=True), name="frontend")
    return app
