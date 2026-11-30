"""FEAT-001 VER-004：build-types.yml 加载、模版存在性校验与白名单。"""

from __future__ import annotations

from pathlib import Path

import pytest

from webui.backend.buildtypes import load_build_types
from webui.backend.config import ConfigError


def test_loads_fields_per_l2_section9(deploy: Path, config) -> None:
    bundle = load_build_types(config.build_types.path)
    assert bundle.config.builder.name == "意图识别 Agent 构建"
    assert bundle.config.builder.purpose
    assert bundle.config.builder.scenario == "意图识别"
    files = bundle.config.files
    assert [f.name for f in files] == ["意图清单", "测试集"]
    assert files[0].format == "CSV"
    assert files[0].required is True
    assert files[0].template == "intents-template.csv"
    assert files[0].target == "requirements/"
    assert files[1].required is False
    assert files[1].template is None


def test_missing_template_warns_not_fatal(deploy: Path, config) -> None:
    """VER-004：模版缺失 → 启动告警（missing 列表 + 日志），不阻塞启动。"""
    templates_dir = deploy / "package" / "templates"
    (templates_dir / "intents-template.csv").unlink()
    bundle = load_build_types(config.build_types.path)
    assert bundle.missing_templates == ["intents-template.csv"]


def test_missing_template_logs_warning(deploy: Path, config, caplog) -> None:
    """VER-004："缺失时启动告警"以 WARNING 日志为可观测行为。"""
    import logging

    (deploy / "package" / "templates" / "intents-template.csv").unlink()
    with caplog.at_level(logging.WARNING, logger="webui.backend.buildtypes"):
        load_build_types(config.build_types.path)
    assert any(rec.levelno == logging.WARNING and "intents-template.csv" in rec.message for rec in caplog.records)


def test_template_present_no_missing(deploy: Path, config) -> None:
    bundle = load_build_types(config.build_types.path)
    assert bundle.missing_templates == []


def test_missing_build_types_file_rejected(tmp_path: Path) -> None:
    with pytest.raises(ConfigError):
        load_build_types(tmp_path / "no-such-build-types.yml")


class TestTemplateWhitelist:
    @staticmethod
    def test_whitelist_hit(deploy: Path, config) -> None:
        bundle = load_build_types(config.build_types.path)
        resolved = bundle.resolve_template("intents-template.csv")
        assert resolved is not None
        assert resolved.parent == deploy / "package" / "templates"

    @staticmethod
    def test_whitelist_hit_but_file_missing_returns_none(self, deploy: Path, config) -> None:
        """命中白名单但文件缺失（启动已告警）→ 解析失败，下载回 404 非 500。"""
        (deploy / "package" / "templates" / "intents-template.csv").unlink()
        bundle = load_build_types(config.build_types.path)
        assert bundle.resolve_template("intents-template.csv") is None

    @staticmethod
    def test_unknown_filename_misses_whitelist(deploy: Path, config) -> None:
        bundle = load_build_types(config.build_types.path)
        assert bundle.resolve_template("other.csv") is None

    @pytest.mark.parametrize(
        "filename",
        [
            "../webui.yml",
            "subdir/intents-template.csv",
            "..\\..\\webui.yml",
            "..",
            "",
        ],
    )
    def test_path_traversal_misses_whitelist(self, deploy: Path, config, filename: str) -> None:
        """含分隔符/.. 天然不命中白名单（L2 §9：不访问文件系统）。"""
        bundle = load_build_types(config.build_types.path)
        assert bundle.resolve_template(filename) is None


class TestTargetPathValidation:
    @staticmethod
    def test_absolute_target_rejected(tmp_path: Path) -> None:
        from webui.backend.buildtypes import BuildTypesConfig

        with pytest.raises(ValueError):
            BuildTypesConfig.model_validate(
                {
                    "builder": {"name": "b"},
                    "files": [
                        {"name": "f", "target": "/etc"},
                    ],
                }
            )

    @staticmethod
    def test_parent_escape_target_rejected() -> None:
        from webui.backend.buildtypes import BuildTypesConfig

        with pytest.raises(ValueError):
            BuildTypesConfig.model_validate(
                {
                    "builder": {"name": "b"},
                    "files": [
                        {"name": "f", "target": "requirements/../.."},
                    ],
                }
            )

    @staticmethod
    def test_template_path_value_rejected() -> None:
        """files[].template 必须是纯文件名，不允许携带路径。"""
        from webui.backend.buildtypes import BuildTypesConfig

        with pytest.raises(ValueError):
            BuildTypesConfig.model_validate(
                {
                    "builder": {"name": "b"},
                    "files": [
                        {"name": "f", "target": "requirements/", "template": "a/b.csv"},
                    ],
                }
            )
