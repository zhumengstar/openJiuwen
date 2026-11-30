"""FEAT-003 VER-001~007：Session Workspace 文件上传/浏览/下载/删除。"""

from __future__ import annotations

from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from webui.backend.workspaces import WorkspaceError, WorkspaceManager


def create_session(client: TestClient) -> str:
    return client.post("/api/sessions").json()["session_id"]


def upload(client: TestClient, session_id: str, path: str, content: bytes) -> int:
    return client.post(
        f"/api/sessions/{session_id}/workspace/upload",
        params={"path": path},
        files={"file": ("upload.bin", content, "application/octet-stream")},
    ).status_code


def workspace_dir(config, session_id: str) -> Path:
    return Path(config.workspace_root) / session_id


class TestResolvePathUnit:
    """L2 §6.2 路径解析：统一 / → 拒 \0/绝对路径 → realpath → 前缀校验。"""

    @staticmethod
    def make_manager(config) -> WorkspaceManager:
        return WorkspaceManager(workspace_root=config.workspace_root)

    def test_normal_relative_path_resolves_inside(self, config) -> None:
        manager = self.make_manager(config)
        session_id = "a" * 32
        manager.create_skeleton(session_id)
        resolved = manager.resolve_path(session_id, "requirements/intents.csv")
        assert resolved.is_relative_to(manager.workspace_dir(session_id).resolve())

    def test_dotdot_escape_rejected(self, config) -> None:
        manager = self.make_manager(config)
        session_id = "a" * 32
        manager.create_skeleton(session_id)
        for bad in (
            "../evil.txt",
            "requirements/../../evil.txt",
            "requirements/../../../etc/passwd",
        ):
            with pytest.raises(WorkspaceError):
                manager.resolve_path(session_id, bad)

    def test_absolute_and_drive_paths_rejected(self, config) -> None:
        manager = self.make_manager(config)
        session_id = "a" * 32
        manager.create_skeleton(session_id)
        for bad in ("/etc/passwd", "C:/Windows/system32", "C:\\Windows"):
            with pytest.raises(WorkspaceError):
                manager.resolve_path(session_id, bad)

    def test_null_byte_rejected(self, config) -> None:
        manager = self.make_manager(config)
        session_id = "a" * 32
        manager.create_skeleton(session_id)
        with pytest.raises(WorkspaceError):
            manager.resolve_path(session_id, "requirements/int\0ents.csv")

    def test_session_escape_rejected(self, config) -> None:
        """逃逸到其它 Session 目录同样被拒（VER-001 Session 边界）。"""
        manager = self.make_manager(config)
        session_id = "a" * 32
        manager.create_skeleton(session_id)
        other = "b" * 32
        manager.create_skeleton(other)
        with pytest.raises(WorkspaceError):
            manager.resolve_path(session_id, f"../{other}/reports/x.txt")


class TestVer001SessionBoundary:
    @staticmethod
    def test_upload_download_list_bound_to_session(self, client: TestClient, config) -> None:
        """VER-001：上传/浏览/下载均校验 Session 边界。"""
        s1 = create_session(client)
        s2 = create_session(client)
        assert upload(client, s1, "requirements/intents.csv", b"intent,data") == 201

        # 树：s1 有文件，s2 无（互不可见）。
        tree1 = client.get(f"/api/sessions/{s1}/workspace/tree").json()["entries"]
        tree2 = client.get(f"/api/sessions/{s2}/workspace/tree").json()["entries"]
        assert any(e["path"] == "requirements/intents.csv" for e in tree1)
        assert not any("intents.csv" in e["path"] for e in tree2)

        # s2 下载 s1 的文件 → 404（边界拒绝）。
        resp = client.get(
            f"/api/sessions/{s2}/workspace/files",
            params={"path": "requirements/intents.csv"},
        )
        assert resp.status_code == 404

    @staticmethod
    def test_upload_escape_path_rejected(self, client: TestClient, config) -> None:
        """越界上传（..）被拒，磁盘无逃逸文件。"""
        session_id = create_session(client)
        status = upload(client, session_id, "../escape.txt", b"x")
        assert status == 400
        assert not (Path(config.workspace_root) / "escape.txt").exists()

    @staticmethod
    def test_operations_on_unknown_session_404(client: TestClient) -> None:
        unknown_session_id = "c" * 32
        workspace_api = f"/api/sessions/{unknown_session_id}/workspace"
        for path in (
            f"{workspace_api}/tree",
            f"{workspace_api}/files?path=a.txt",
        ):
            assert client.get(path).status_code == 404
        assert upload(client, unknown_session_id, "a.txt", b"x") == 404


class TestVer002TreeOnlyCurrentSession:
    @staticmethod
    def test_tree_no_sibling_session_and_no_root_leak(self, client: TestClient, config) -> None:
        """VER-002：文件树不出现其它 Session 或全局目录。"""
        s1 = create_session(client)
        s2 = create_session(client)
        upload(client, s1, "requirements/a.csv", b"a")
        upload(client, s2, "testsets/b.json", b"b")

        tree1 = client.get(f"/api/sessions/{s1}/workspace/tree")
        assert tree1.status_code == 200
        text = tree1.text
        assert "b.json" not in text
        assert s2 not in text
        # 不含 workspace_root 绝对路径。
        assert str(Path(config.workspace_root)) not in text

        entries = tree1.json()["entries"]
        paths = {e["path"] for e in entries}
        assert "requirements/a.csv" in paths
        # 五个骨架目录（可能含空目录）都在树中，但仅限 s1。
        assert {"requirements", "testsets", "agents", "evaluations", "reports"} <= paths

    @staticmethod
    def test_tree_entry_shape(client: TestClient) -> None:
        session_id = create_session(client)
        upload(client, session_id, "requirements/a.csv", b"a")
        entries = client.get(f"/api/sessions/{session_id}/workspace/tree").json()["entries"]
        for entry in entries:
            assert set(entry) == {"path", "type"}
            assert entry["type"] in ("dir", "file")


class TestVer003RelativePathOnly:
    @staticmethod
    def test_upload_response_uses_relative_path(client: TestClient) -> None:
        session_id = create_session(client)
        resp = client.post(
            f"/api/sessions/{session_id}/workspace/upload",
            params={"path": "requirements/intents.csv"},
            files={"file": ("f.csv", b"intent,data", "text/csv")},
        )
        assert resp.status_code == 201
        assert resp.json() == {"path": "requirements/intents.csv"}

    @staticmethod
    def test_all_responses_no_absolute_paths(self, client: TestClient, config) -> None:
        session_id = create_session(client)
        upload(client, session_id, "requirements/a.csv", b"a")
        roots = (str(Path(config.workspace_root)), str(Path(config.state_root)))
        checks = [
            client.get(f"/api/sessions/{session_id}/workspace/tree"),
            client.get(
                f"/api/sessions/{session_id}/workspace/files",
                params={"path": "requirements/a.csv"},
            ),
            client.delete(
                f"/api/sessions/{session_id}/workspace/files",
                params={"path": "requirements/a.csv", "confirm": "true"},
            ),
        ]
        for resp in checks:
            combined = resp.text + str(resp.headers)
            for root in roots:
                assert root not in combined


class TestVer004DownloadAndDeleteOnly:
    @staticmethod
    def test_download_returns_file_content(client: TestClient) -> None:
        session_id = create_session(client)
        upload(client, session_id, "requirements/a.csv", b"intent,data")
        resp = client.get(
            f"/api/sessions/{session_id}/workspace/files",
            params={"path": "requirements/a.csv"},
        )
        assert resp.status_code == 200
        assert resp.content == b"intent,data"

    @staticmethod
    def test_delete_without_confirm_rejected(client: TestClient, config) -> None:
        """VER-004：无二次确认（confirm）不删。"""
        session_id = create_session(client)
        upload(client, session_id, "requirements/a.csv", b"a")
        resp = client.delete(
            f"/api/sessions/{session_id}/workspace/files",
            params={"path": "requirements/a.csv"},
        )
        assert resp.status_code == 400
        assert (workspace_dir(config, session_id) / "requirements/a.csv").is_file()

    @staticmethod
    def test_delete_directory_rejected(client: TestClient) -> None:
        """VER-004：目录不可删。"""
        session_id = create_session(client)
        resp = client.delete(
            f"/api/sessions/{session_id}/workspace/files",
            params={"path": "requirements", "confirm": "true"},
        )
        assert resp.status_code == 400

    @staticmethod
    def test_delete_confirmed_removes_file(client: TestClient, config) -> None:
        session_id = create_session(client)
        upload(client, session_id, "requirements/a.csv", b"a")
        resp = client.delete(
            f"/api/sessions/{session_id}/workspace/files",
            params={"path": "requirements/a.csv", "confirm": "true"},
        )
        assert resp.status_code == 200
        assert not (workspace_dir(config, session_id) / "requirements/a.csv").exists()

    @staticmethod
    def test_delete_missing_file_404(client: TestClient) -> None:
        session_id = create_session(client)
        resp = client.delete(
            f"/api/sessions/{session_id}/workspace/files",
            params={"path": "requirements/none.csv", "confirm": "true"},
        )
        assert resp.status_code == 404


class TestVer005UploadFromChatArea:
    @staticmethod
    def test_upload_writes_target_dir_on_disk(client: TestClient, config) -> None:
        """US-003/VER-005：对话区上传命中后端写入磁盘规则（用途目录）。"""
        session_id = create_session(client)
        assert upload(client, session_id, "requirements/intents.csv", b"intent,data") == 201
        target = workspace_dir(config, session_id) / "requirements" / "intents.csv"
        assert target.is_file()
        assert target.read_bytes() == b"intent,data"

    @staticmethod
    def test_upload_creates_missing_target_dir(client: TestClient, config) -> None:
        session_id = create_session(client)
        status = upload(client, session_id, "testsets/new.json", b"{}")
        assert status == 201
        assert (workspace_dir(config, session_id) / "testsets" / "new.json").is_file()

    @staticmethod
    def test_upload_overwrites_same_name(client: TestClient, config) -> None:
        session_id = create_session(client)
        upload(client, session_id, "requirements/a.csv", b"old")
        upload(client, session_id, "requirements/a.csv", b"new")
        target = workspace_dir(config, session_id) / "requirements" / "a.csv"
        assert target.read_bytes() == b"new"

    @staticmethod
    def test_workspace_view_has_no_upload_entry() -> None:
        """VER-005：工作区视图不出现上传入口（上传入口只在对话与输入区）。"""
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        html = (frontend_dir / "index.html").read_text(encoding="utf-8")
        # 上传按钮位于对话区（chat-input-area）内。
        chat_area = html.split('class="chat-input-area"')[1].split("</div>")[0]
        assert "upload-btn" in chat_area
        # 工作区视图区域内无上传控件。
        workspace_area = html.split('class="workspace-area"')[1].split('class="eval-area"')[0]
        assert "upload" not in workspace_area.lower()
        assert "上传" not in workspace_area

    @staticmethod
    def test_upload_failure_is_visible_and_target_is_chosen() -> None:
        """VER-005 配套：上传失败不静默；多用途目录由用户选择。

        覆盖自检 M1（413/400 上传失败无任何提示）与 M2（同扩展名匹配多个
        用途时自动取首个，会把测试集静默写入 requirements/）。
        """
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        js = (frontend_dir / "app.js").read_text(encoding="utf-8")
        # M1：失败提示可见（"上传失败：" 仅出现在上传链路，为唯一锚点；
        # resp.ok 在 apiFetch 等处已存在，不能作为本修复的判别锚点）。
        assert "上传失败：" in js
        # M2：目标目录经 resolveUploadTarget 解析，存在歧义分支（用户选择）。
        assert "resolveUploadTarget" in js
        assert "匹配多个用途" in js


class TestUploadStreamingLimit:
    """评审 M5 回归：分块流式落盘（不整文件读入内存）+ 超限 413 清理半成品。"""

    @staticmethod
    def test_upload_over_limit_413_and_no_partial_file(
        self, client: TestClient, config, monkeypatch: pytest.MonkeyPatch
    ) -> None:
        import webui.backend.workspace_api as workspace_api

        monkeypatch.setattr(workspace_api, "_MAX_UPLOAD_BYTES", 1024)
        session_id = create_session(client)
        status = upload(client, session_id, "requirements/big.csv", b"x" * 2048)
        assert status == 413
        # 半成品已清理：不留残缺文件（目录为空壳即可被后续上传重写）。
        assert not (workspace_dir(config, session_id) / "requirements" / "big.csv").exists()

    @staticmethod
    def test_upload_multichunk_content_intact(client: TestClient, config) -> None:
        """跨分块边界（>1MiB/块）上传：分块写入不破坏内容完整性。"""
        session_id = create_session(client)
        content = bytes(range(256)) * (5 * 1024 * 4)  # =5MiB，跨 5 块
        assert upload(client, session_id, "requirements/blob.bin", content) == 201
        target = workspace_dir(config, session_id) / "requirements" / "blob.bin"
        assert target.read_bytes() == content

    @staticmethod
    def test_upload_over_limit_preserves_existing_target(
        self, client: TestClient, config, monkeypatch: pytest.MonkeyPatch
    ) -> None:
        """覆盖上传超限只删临时文件，不截断或删除已提交的同名文件。"""
        import webui.backend.workspace_api as workspace_api

        monkeypatch.setattr(workspace_api, "_MAX_UPLOAD_BYTES", 1024)
        session_id = create_session(client)
        target = workspace_dir(config, session_id) / "requirements" / "same.bin"
        original_content = b"previous-valid-content"
        target.write_bytes(original_content)

        status = upload(client, session_id, "requirements/same.bin", b"x" * 2048)

        assert status == 413
        assert target.read_bytes() == original_content
        assert not list(target.parent.glob(".same.bin.*.upload"))


class TestVer006BuildTypesConsistency:
    @staticmethod
    def test_build_types_payload_matches_yaml(client: TestClient) -> None:
        """VER-006：页面展示的文件需求清单与 build-types.yml 一致。"""
        resp = client.get("/api/build-types")
        assert resp.status_code == 200
        data = resp.json()
        assert data["builder"]["name"]
        files = data["files"]
        assert files
        for file in files:
            assert set(file) == {
                "name",
                "purpose",
                "format",
                "required",
                "template",
                "target",
            }

    @staticmethod
    def test_template_download_works(client: TestClient) -> None:
        """VER-006：模版可下载。"""
        files = client.get("/api/build-types").json()["files"]
        for file in files:
            if file["template"]:
                resp = client.get(f"/api/templates/{file['template']}")
                assert resp.status_code == 200, file["template"]


class TestVer007GuideCard:
    @staticmethod
    def test_guide_card_rendered_from_build_types_locally() -> None:
        """VER-007：引导卡片由前端本地渲染 build-types，不发 Orchestrator 调用。"""
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        js = (frontend_dir / "app.js").read_text(encoding="utf-8")
        # 卡片渲染函数存在且消费 build-types 数据。
        assert "guide-card" in js
        assert "function guideCardNode" in js
        # US-001 / L1 §3.5：无会话时仍渲染清单（进入页面即可见）。
        assert "请新建会话后上传文件并开始对话" in js
        assert "进入页面即可看到所需文件清单" in js or "不依赖已有会话" in js
        # 无 Orchestrator 直连（该 Feature 禁止越界）：前端不出现绝对服务
        # 地址/端口（所有请求均为本站相对路径；role 值判断属本地渲染）。
        code_only = "\n".join(line for line in js.splitlines() if not line.lstrip().startswith(("*", "/*", "//")))
        from tests.webui.conftest import absolute_url_prefix

        assert absolute_url_prefix("http") not in code_only
        assert absolute_url_prefix("https") not in code_only
        assert ":8090" not in code_only
        # 引导卡片仍由本地数据渲染：guideCardNode 不依赖 fetch（FEAT-004 的
        # EventSource/fetch 流程只服务对话提交，与本断言无关）。
