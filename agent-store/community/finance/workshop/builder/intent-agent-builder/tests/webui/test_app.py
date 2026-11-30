"""FEAT-001 VER-001/VER-002：/health 就绪语义与地址隔离、API 行为、前端骨架。"""

from __future__ import annotations

from pathlib import Path

from fastapi.testclient import TestClient

from tests.webui.conftest import ORCHESTRATOR_BASE_URL, absolute_url_prefix
from webui.backend.app import create_webui_app

FRONTEND_DIR = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"


class TestVer001Health:
    @staticmethod
    def test_ready_when_dirs_accessible(client: TestClient) -> None:
        resp = client.get("/health")
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "healthy"
        assert set(body["checks"]) == {"process", "state_root", "workspace_root"}
        assert all(value == "ok" for value in body["checks"].values())

    @staticmethod
    def test_not_ready_when_state_root_missing_at_startup(config) -> None:
        """启动期状态目录缺失 → ConfigError（SessionStore 不静默重建目录）。"""
        import shutil

        import pytest

        from webui.backend.config import ConfigError

        shutil.rmtree(config.state_root)
        with pytest.raises(ConfigError):
            create_webui_app(config)

    @staticmethod
    def test_not_ready_when_state_root_removed_at_runtime(self, client: TestClient, config) -> None:
        """运行期状态目录不可访问 → 探针报非就绪（§4 语义单元验证）。

        Windows 下 SQLite 句柄持有 db 文件、运行期整目录删除不可复现，
        故以探针直查缺失路径验证同一判定逻辑。
        """
        from webui.backend.health import ReadinessProbe

        probe = ReadinessProbe(
            state_root=str(Path(config.state_root) / "gone"),
            workspace_root=config.workspace_root,
        )
        ready, checks = probe.check()
        assert ready is False
        assert checks["state_root"] == "unavailable"

    @staticmethod
    def test_not_ready_when_workspace_root_missing(config) -> None:
        import shutil

        shutil.rmtree(config.workspace_root)
        app = create_webui_app(config)
        resp = TestClient(app).get("/health")
        assert resp.status_code == 503
        assert resp.json()["checks"]["workspace_root"] == "unavailable"


class TestVer002AddressIsolation:
    @staticmethod
    def test_health_response_has_no_upstream_address(client: TestClient) -> None:
        body = client.get("/health").text
        assert ORCHESTRATOR_BASE_URL not in body
        assert "127.0.0.1:8090" not in body

    @staticmethod
    def test_build_types_response_has_no_upstream_address(self, client: TestClient) -> None:
        body = client.get("/api/build-types").text
        assert ORCHESTRATOR_BASE_URL not in body

    @staticmethod
    def test_frontend_bundle_has_no_upstream_address() -> None:
        """前端包（静态资源）不含 Orchestrator 或专业 Agent 服务地址。"""
        for asset in FRONTEND_DIR.iterdir():
            if asset.is_file():
                content = asset.read_text(encoding="utf-8")
                assert ORCHESTRATOR_BASE_URL not in content
                assert "8090" not in content
                # 不引用任何绝对 URL：浏览器只访问 WebUI 源（VER-002）。
                assert absolute_url_prefix("http") not in content, asset.name
                assert absolute_url_prefix("https") not in content, asset.name

    @staticmethod
    def test_openapi_schema_has_no_upstream_address(client: TestClient) -> None:
        """FastAPI 默认暴露的 /openapi.json 也属于"响应"，不得含上游地址。"""
        body = client.get("/openapi.json").text
        assert ORCHESTRATOR_BASE_URL not in body
        assert "8090" not in body

    @staticmethod
    def test_template_response_has_no_server_absolute_paths(self, client: TestClient, config) -> None:
        resp = client.get("/api/templates/intents-template.csv")
        assert resp.status_code == 200
        combined = resp.text + str(resp.headers)
        assert str(Path(config.state_root)) not in combined
        assert str(Path(config.workspace_root)) not in combined

    @staticmethod
    def test_responses_have_no_server_absolute_paths(client: TestClient, config) -> None:
        for path in ("/health", "/api/build-types"):
            body = client.get(path).text
            assert str(Path(config.state_root)) not in body
            assert str(Path(config.workspace_root)) not in body


class TestVer003OrchestratorRetained:
    @staticmethod
    def test_app_state_holds_orchestrator_base_url(config) -> None:
        """VER-003：装配后进程内可读 Orchestrator 地址，供 FEAT-004 调用。"""
        app = create_webui_app(config)
        assert app.state.config.orchestrator.base_url == ORCHESTRATOR_BASE_URL


class TestBuildTypesApi:
    @staticmethod
    def test_returns_builder_and_files(client: TestClient) -> None:
        resp = client.get("/api/build-types")
        assert resp.status_code == 200
        body = resp.json()
        assert body["builder"]["name"] == "意图识别 Agent 构建"
        assert body["files"][0]["template"] == "intents-template.csv"
        assert body["files"][0]["target"] == "requirements/"

    @staticmethod
    def test_template_download_whitelist_hit(client: TestClient) -> None:
        resp = client.get("/api/templates/intents-template.csv")
        assert resp.status_code == 200
        assert "intent,description" in resp.text

    @staticmethod
    def test_template_download_unknown_404(client: TestClient) -> None:
        resp = client.get("/api/templates/other.csv")
        assert resp.status_code == 404

    @staticmethod
    def test_template_download_traversal_404(client: TestClient) -> None:
        for filename in (
            "..%2F..%2Fwebui.yml",
            "subdir%2Fintents-template.csv",
        ):
            resp = client.get(f"/api/templates/{filename}")
            assert resp.status_code == 404, filename

    @staticmethod
    def test_template_download_missing_file_404_not_500(config) -> None:
        """白名单命中但模版文件缺失（启动已告警）→ 404，而非 FileResponse 500。"""
        template_file = Path(config.build_types.path).parent / "templates" / "intents-template.csv"
        template_file.unlink()
        app = create_webui_app(config)
        resp = TestClient(app).get("/api/templates/intents-template.csv")
        assert resp.status_code == 404


class TestFrontendShell:
    @staticmethod
    def test_index_served_with_three_panes(client: TestClient) -> None:
        """浏览器可打开三栏页面骨架（L1 §3.2 五个区域）。"""
        resp = client.get("/")
        assert resp.status_code == 200
        html = resp.text
        for region in (
            "会话导航",
            "对话与输入",
            "工作区视图",
            "评估修正视图",
            "当前运行 Agent",
        ):
            assert region in html, region

    @staticmethod
    def test_stylesheet_served(client: TestClient) -> None:
        assert client.get("/styles.css").status_code == 200

    @staticmethod
    def test_session_and_workspace_routes_mounted(client: TestClient) -> None:
        """装配边界：sessions（002）、workspace（003）与编排对话（004/005）路由。"""
        paths = client.get("/openapi.json").json()["paths"]
        for expected in (
            "/api/sessions",
            "/api/sessions/{session_id}",
            "/api/sessions/{session_id}/workspace",
            "/api/sessions/{session_id}/workspace/tree",
            "/api/sessions/{session_id}/workspace/upload",
            "/api/sessions/{session_id}/workspace/files",
            "/api/sessions/{session_id}/query",
            "/api/sessions/{session_id}/events/stream",
            "/api/sessions/{session_id}/control",
        ):
            assert expected in paths, expected
        # 边界：不出现越界的专业 Agent 直控端点（VER-003——取消仅经编排层）。
        assert not any("agent" in path for path in paths)
