"""TEST-002 · VER-002/003/004：语义目录、双工作区隔离、越界拒绝与相对路径交换。

- VER-002：双工作区同一相对路径不同内容；解析始终位于对应工作区；任何
  一次调用都不能读取或覆盖另一个 Session 的文件；
- VER-003：``..``、宿主机绝对路径、越界符号链接在进入 Agent 领域处理前
  拒绝，错误不含宿主绝对路径；合法相对路径继续可用；
- VER-004：对外产物引用（ResourceRef）只含工作区相对 locator。

Windows 无符号链接权限时按既有约定明确跳过并记录，不伪造通过。
"""

from __future__ import annotations

import os
from pathlib import Path

import pytest
from finance_builder_base.runtime.workspace import UnsafeWorkspacePath

from deployment.context.workspace import SEMANTIC_DIRECTORIES, SessionWorkspace

REQUIREMENTS_INPUT = "requirements/input.md"


class TestSemanticDirectories:
    @staticmethod
    def test_ensure_semantic_directories_is_idempotent(workspace_root: Path):
        workspace = SessionWorkspace(workspace_root)
        assert workspace.ensure_semantic_directories() == SEMANTIC_DIRECTORIES
        for name in SEMANTIC_DIRECTORIES:
            assert (workspace_root / name).is_dir()
        # 幂等：重复创建不报错，目录结构不变。
        workspace.ensure_semantic_directories()
        assert sorted(p.name for p in workspace_root.iterdir() if p.is_dir()) == sorted(SEMANTIC_DIRECTORIES)

    @staticmethod
    def test_semantic_file_rejects_unknown_directory_and_unsafe_name(self, workspace_root: Path):
        workspace = SessionWorkspace(workspace_root)
        assert workspace.semantic_file("reports", "run-1.md") == "reports/run-1.md"
        with pytest.raises(UnsafeWorkspacePath) as excinfo:
            workspace.semantic_file("scratch", "x.md")
        assert excinfo.value.code == "workspace.unknown_semantic_directory"
        with pytest.raises(UnsafeWorkspacePath):
            workspace.semantic_file("reports", "../escape.md")

    @staticmethod
    def test_missing_workspace_root_is_rejected_not_created(tmp_path: Path):
        missing = tmp_path / "not-created-by-runtime"
        with pytest.raises(UnsafeWorkspacePath) as excinfo:
            SessionWorkspace(missing)
        assert excinfo.value.code == "workspace.root_missing"
        assert not missing.exists()


class TestDualWorkspaceIsolation:
    """VER-002：两个 Builder Session 的工作区严格隔离。"""

    @staticmethod
    def test_same_relative_path_resolves_per_workspace(dual_workspaces):
        w1, w2 = dual_workspaces
        ws1 = SessionWorkspace(w1)
        ws2 = SessionWorkspace(w2)
        ws1.ensure_semantic_directories()
        ws2.ensure_semantic_directories()

        ref1 = ws1.write_text(REQUIREMENTS_INPUT, "W1 的需求内容")
        ref2 = ws2.write_text(REQUIREMENTS_INPUT, "W2 的不同需求内容")
        # 对外引用是相对路径，两侧 locator 相同但内容各自独立。
        assert ref1.locator == ref2.locator == REQUIREMENTS_INPUT
        assert ws1.read_text(REQUIREMENTS_INPUT) == "W1 的需求内容"
        assert ws2.read_text(REQUIREMENTS_INPUT) == "W2 的不同需求内容"

        resolved1 = ws1.resolve(REQUIREMENTS_INPUT)
        resolved2 = ws2.resolve(REQUIREMENTS_INPUT)
        assert resolved1 != resolved2
        assert resolved1.is_relative_to(w1.resolve())
        assert resolved2.is_relative_to(w2.resolve())

    @staticmethod
    def test_no_call_can_read_or_overwrite_the_other_workspace(dual_workspaces):
        w1, w2 = dual_workspaces
        ws1 = SessionWorkspace(w1)
        ws2 = SessionWorkspace(w2)
        ws2.write_text(REQUIREMENTS_INPUT, "W2 私有内容")

        # 经 ".." 试图读取/覆盖 W2：进入领域处理前拒绝。
        with pytest.raises(UnsafeWorkspacePath):
            ws1.read_text(f"../{w2.name}/{REQUIREMENTS_INPUT}")
        with pytest.raises(UnsafeWorkspacePath):
            ws1.write_text(f"../{w2.name}/{REQUIREMENTS_INPUT}", "越界覆盖")
        # 经宿主绝对路径试图读取/覆盖 W2：同样拒绝。
        absolute_w2 = str(w2.resolve() / REQUIREMENTS_INPUT)
        with pytest.raises(UnsafeWorkspacePath):
            ws1.read_text(absolute_w2)
        with pytest.raises(UnsafeWorkspacePath):
            ws1.write_text(absolute_w2, "越界覆盖")
        # W2 内容未被任何调用读取或修改。
        assert ws2.read_text(REQUIREMENTS_INPUT) == "W2 私有内容"


class TestOutOfBoundsRejection:
    """VER-003：越界输入在进入 Agent 领域处理前拒绝，错误不含宿主绝对路径。"""

    @staticmethod
    @pytest.mark.parametrize(
        "bad_path",
        [
            "../outside.md",
            "requirements/../../outside.md",
            "/etc/passwd",
            "/tmp/evil.md",
            "D:/evil/abs.md",
            "C:\\Users\\someone\\secret.md",
        ],
    )
    def test_unsafe_paths_rejected_before_domain_handling(self, workspace_root: Path, bad_path: str):
        workspace = SessionWorkspace(workspace_root)
        workspace.ensure_semantic_directories()
        sentinel = workspace_root / "requirements" / "sentinel.md"
        sentinel.write_text("不得被动", encoding="utf-8")

        for operation in (
            lambda: workspace.resolve(bad_path),
            lambda: workspace.resolve(bad_path, must_exist=False),
            lambda: workspace.read_text(bad_path),
            lambda: workspace.write_text(bad_path, "x"),
        ):
            with pytest.raises(UnsafeWorkspacePath) as excinfo:
                operation()
            error = excinfo.value
            assert error.code == "workspace.path_outside_root"
            # 错误不含宿主绝对路径（消息与逻辑路径都不含）。
            assert str(workspace_root) not in error.message
            assert str(workspace_root) not in error.logical_path
            assert str(workspace_root.parent) not in error.message
        # 未读取/修改任何目标文件：哨兵原样，工作区结构未变。
        assert sentinel.read_text(encoding="utf-8") == "不得被动"

    @staticmethod
    def test_escaping_symlink_rejected(workspace_root: Path, tmp_path: Path):
        outside = tmp_path / "outside"
        outside.mkdir()
        (outside / "secret.md").write_text("工作区外内容", encoding="utf-8")
        link = workspace_root / "link-out"
        try:
            os.symlink(outside, link, target_is_directory=True)
        except (OSError, NotImplementedError) as exc:
            pytest.skip(f"当前 Windows 环境无符号链接权限，按约定跳过并记录：{exc}")
        workspace = SessionWorkspace(workspace_root)
        with pytest.raises(UnsafeWorkspacePath) as excinfo:
            workspace.resolve("link-out/secret.md")
        error = excinfo.value
        assert error.code == "workspace.path_outside_root"
        assert str(outside) not in error.message
        # 目标文件未被读取。
        assert (outside / "secret.md").read_text(encoding="utf-8") == "工作区外内容"

    @staticmethod
    def test_legal_relative_path_keeps_working_after_rejections(self, workspace_root: Path):
        workspace = SessionWorkspace(workspace_root)
        workspace.ensure_semantic_directories()
        for bad in ("../x.md", "/etc/passwd", "D:/evil.md"):
            with pytest.raises(UnsafeWorkspacePath):
                workspace.read_text(bad)
        ref = workspace.write_text("reports/ok.md", "合法内容")
        assert ref.locator == "reports/ok.md"
        assert workspace.read_text("reports/ok.md") == "合法内容"
        # 子目录可继续创建（语义目录之下）。
        workspace.write_text("agents/candidate/spec.md", "子目录内容")
        assert workspace.read_text("agents/candidate/spec.md") == "子目录内容"


class TestRelativePathExchange:
    """VER-004（单元面）：对外引用只含相对 locator，绝不含绝对路径。"""

    @staticmethod
    def test_resource_ref_is_relative_only(workspace_root: Path):
        workspace = SessionWorkspace(workspace_root)
        ref = workspace.resource_ref("evaluations/run-1/records.jsonl", name="records")
        assert ref.kind.value == "workspace-path"
        assert ref.locator == "evaluations/run-1/records.jsonl"
        assert not Path(ref.locator).is_absolute()
        assert str(workspace_root) not in ref.model_dump_json()

    @staticmethod
    def test_write_returns_relative_ref_and_refuses_unsafe_locator(self, workspace_root: Path):
        workspace = SessionWorkspace(workspace_root)
        ref = workspace.write_text("testsets/ts-1.jsonl", "{}\n")
        assert ref.locator == "testsets/ts-1.jsonl"
        with pytest.raises(ValueError):
            workspace.resource_ref("../escape.md")
        with pytest.raises(ValueError):
            workspace.resource_ref("/abs/escape.md")
