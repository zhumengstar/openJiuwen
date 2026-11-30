# coding: utf-8

"""参考宿主**真的读那份配置文件**——配置不是死配置。

来源：2026-08-19 独立复核（001b）实测到的断链，扫全后是四段全断：
`RuntimeConfig` 在 `bootstrap/` 与 `deploy/` 里零处被构造、零处被消费。
配置类有、加载器能解析、判据也验了解析——**唯独没有任何装配路径去读它**。
宿主照文档写一份配置文件，一个字都不生效，且不报错、不告警。

**为什么此前四条相关判据都能报绿**：它们各自直接构造 `ConfigLoader` 验解析，
或直调卡片构造件验字段投影，**没有一条经过装配根**。本文件补的正是那一段：
从「宿主进程起来」到「配置项出现在对外可见的地方」。

**取宿主没有显式传的项来验**（技能清单）：显式关键字参数一律优先于配置——
宿主编程式写下的值不该被一份配置文件悄悄改掉。拿显式传过的项（如描述）来断言，
测到的是「显式优先」这条规则，不是「配置读到了」。
"""
from __future__ import annotations

import importlib
import sys

import pytest


def _load_host(monkeypatch, config_file: str):
    """按给定配置文件重新装配一次参考宿主，返回它建出的卡片。

    **必须重新导入**：宿主在模块底部就完成装配，配置在导入期读一次；
    改环境变量后不重载，读到的还是上一次的装配结果。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", config_file)
    sys.modules.pop("host_app", None)
    module = importlib.import_module("host_app")
    return module.app.state.agent_card


@pytest.fixture(autouse=True)
def _host_on_path(monkeypatch):
    from pathlib import Path

    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[2] / "deploy"))
    yield
    sys.modules.pop("host_app", None)


def test_the_host_actually_reads_the_configuration_file(monkeypatch, tmp_path) -> None:
    """配了配置文件，里面写的技能就出现在对外卡片上。

    **这条判据能失败**：把宿主组合根调用里的 `config=` 那一行去掉，本条转红——
    配置解析照样成功，只是没人读它，卡片回到空技能。
    """
    path = tmp_path / "runtime.yaml"
    path.write_text(
        "openjiuwen:\n"
        "  service:\n"
        "    a2a_access:\n"
        "      skills:\n"
        "        - id: balance\n"
        "          name: 查余额\n",
        encoding="utf-8",
    )
    card = _load_host(monkeypatch, str(path))
    assert [s.id for s in (card.skills or [])] == ["balance"], (
        "配置文件里的技能没出现在卡片上——装配路径没读配置"
    )


def test_without_a_configuration_file_the_host_still_starts(monkeypatch) -> None:
    """不配配置文件时宿主照常起来，卡片按编程式装配。

    **与上一条一起把行为夹住**：只锁「配了要生效」时，把配置改成必填也能过，
    而那会让不带配置文件的部署整个起不来——本 SDK 嵌在宿主进程里，
    去哪找配置、读不读由宿主决定，「不传就是不读」是它的既定语义。

    **这条判据能失败**：把配置来源改成必填（缺文件即抛），本条转红。
    """
    card = _load_host(monkeypatch, "")
    assert card is not None, "没有配置文件时宿主起不来了"
    assert not card.skills, "没配技能却发出了技能清单"
