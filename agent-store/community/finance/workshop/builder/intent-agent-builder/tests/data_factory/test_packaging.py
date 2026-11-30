"""Packaging checks: data_factory must ship in the installable wheel."""

from __future__ import annotations

import sys
import zipfile
from pathlib import Path

import pytest
from finance_builder_base.runtime import run_process

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "src"


def test_setuptools_discovers_data_factory() -> None:
    from setuptools import find_packages

    packages = find_packages(where=str(SRC), include=["data_factory*"])
    assert "data_factory" in packages
    assert "data_factory.a2a" in packages
    assert "data_factory.orchestration" in packages


def test_pyproject_includes_data_factory_and_extra() -> None:
    tomllib = pytest.importorskip("tomllib")
    data = tomllib.loads((ROOT / "pyproject.toml").read_text(encoding="utf-8"))
    modules = data["tool"]["setuptools"]["py-modules"]
    assert "transport_policy" in modules
    includes = data["tool"]["setuptools"]["packages"]["find"]["include"]
    assert any(item.startswith("data_factory") for item in includes)
    extras = data["project"]["optional-dependencies"]["data-factory"]
    joined = "\n".join(extras)
    assert "a2a-sdk" in joined
    assert "fastapi" in joined
    assert "uvicorn" in joined


def test_built_wheel_contains_data_factory(tmp_path: Path) -> None:
    pytest.importorskip("build")
    dist = tmp_path / "dist"
    run_process(
        [
            sys.executable,
            "-m",
            "build",
            "--no-isolation",
            "--wheel",
            "--outdir",
            str(dist),
        ],
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
    )
    wheels = sorted(dist.glob("*.whl"))
    assert wheels, "expected a wheel artifact"
    with zipfile.ZipFile(wheels[-1]) as archive:
        names = archive.namelist()
    assert any(name.startswith("data_factory/") for name in names)
    assert "data_factory/__main__.py" in names
    assert "data_factory/agent.py" in names
    assert "transport_policy.py" in names
