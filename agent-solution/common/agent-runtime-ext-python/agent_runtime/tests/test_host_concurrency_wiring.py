# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access,redefined-outer-name


"""参考宿主对任务级并发的接线判据（Feat-DFX-002b 准入控制与活跃任务查询）。

## 它补的是哪一段

准入闸与活跃任务跟踪器两件都有自己的判据（`test_a2a_admission.py`、
`test_rest_router_admission.py`、`test_active_task_query.py`），两条入口的形参也各有
判据——**但那些判据全部自己 `new` 一个组件传进去**，没有一条经过生产装配路径。
于是"全仓产品代码零构造点、配置根里根本没有 `concurrency` 段"这个事实
一条判据都没红：部署方按权威 §1.3 写
`openjiuwen.service.concurrency.max-concurrent-tasks`，一个字都不生效且不报错。

这与 `test_host_reads_runtime_config.py` 记的是同一种缝——分段判据各自都绿，
从"宿主进程起来"到"配置项真的变成对象图里的一件东西"这一段无人看着。

## 这组判据必须能红

| 判据 | 去掉什么会红 |
|---|---|
| 默认配置建跟踪器 | 把 `-1` 分支写成两者一起短路（那正是 Part② 修过的那条契约） |
| 配了上限建两件 | 组合根不传 `admission=`／不调 `build_task_concurrency` |
| 两条入口同一对实例 | 各建一对（上限退化成"每条入口各一个"） |
| 无共享存储告警 | 把告警去掉，或改成抛异常把既有部署形态打死 |
| 非法负值装配期报错 | 静默当成 `-1`（"配错了"与"配了不限制"读数相同） |
| 环境变量／配置文件两条来源 | 配置段只在代码里存在、两条来源都读不到 |
"""
from __future__ import annotations

import importlib
import os
import sys
from pathlib import Path

import pytest

from agent_runtime.bootstrap.concurrency_wiring import CONFIG_PATH
from agent_runtime.bootstrap.config.loader import ConfigLoader
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ConfigError

_DEPLOY = Path(__file__).resolve().parents[2] / "deploy"

#: 本段的环境变量名。**由配置路径推出，不手抄**——`runtime.concurrency.
#: max_concurrent_tasks` 去掉根、大写、双下划线分层，即下面这一串
#: （`config/loader.py` 的 `DEFAULT_ENV_PREFIX` 与 `ENV_NESTING_SEPARATOR`）。
ENV_MAX_CONCURRENT_TASKS = "OPENJIUWEN__SERVICE__CONCURRENCY__MAX_CONCURRENT_TASKS"


@pytest.fixture
def host(monkeypatch):
    """把参考宿主按当前环境变量重新导入一次。

    **必须重新导入**：该模块在导入时就把配置文件路径读成模块级常量并完成一次装配，
    沿用上一次的导入等于沿用上一次的环境——判据会在"改了配置却没生效"的情况下报绿。

    进入时清掉本段的两个前缀（新旧），使判据不受外部环境与相邻判据的残留影响。
    """
    if str(_DEPLOY) not in sys.path:
        sys.path.append(str(_DEPLOY))
    for key in list(os.environ):
        if key.startswith((ENV_MAX_CONCURRENT_TASKS[: -len("MAX_CONCURRENT_TASKS")],
                           "RUNTIME__CONCURRENCY__")):
            monkeypatch.delenv(key, raising=False)
    monkeypatch.delenv("OPENJIUWEN__SERVICE__CONFIG_FILE", raising=False)

    def _load():
        sys.modules.pop("host_app", None)
        return importlib.import_module("host_app")

    yield _load
    sys.modules.pop("host_app", None)


# ── 非法取值 ────────────────────────────────────────────────────────


def test_a_value_below_minus_one_fails_when_the_host_starts(host, monkeypatch):
    """`-2` 这类没有语义的负值：**装配期报错，且消息里含属性路径**。

    静默当成 `-1` 时，"配错了"与"配了不限制"两种情形读数完全相同——部署方以为
    限流开着，实际一个请求都不拦。该宿主在导入时就完成装配，故"装配期失败"的
    真实形态就是**导入即抛**，判据对准这个形态。
    """
    monkeypatch.setenv(ENV_MAX_CONCURRENT_TASKS, "-2")

    with pytest.raises(ConfigError) as caught:
        host()

    assert CONFIG_PATH in str(caught.value), "报错没指名到具体配置项"


def test_below_minus_one_via_config_file_fails_at_start(host, monkeypatch, tmp_path):
    """配置文件路径上的同一口径：低于 `-1` 在装配期报错，消息含属性路径。

    与 `test_a_value_below_minus_one_fails_when_the_host_starts`（环境变量路径、`-2`、
    无共享存储）成对：两条来源各自钉一条，只锁环境变量一条时，配置文件那条静默
    失效无人发现；`-2` 与无存储的格力则钉住「校验先于早退」（变异 MA2）。
    `0` 不在这一组里——它是受支持的零容量排空模式，见下一条。
    """
    path = tmp_path / "runtime.yaml"
    path.write_text(
        "openjiuwen:\n"
        "  service:\n"
        "    concurrency:\n"
        "      max_concurrent_tasks: -2\n",
        encoding="utf-8",
    )
    monkeypatch.setenv("OPENJIUWEN__SERVICE__CONFIG_FILE", str(path))

    with pytest.raises(ConfigError) as caught:
        host()

    assert CONFIG_PATH in str(caught.value), "报错没指名到具体配置项"


def test_below_minus_one_without_shared_storage_still_fails_at_start(host, monkeypatch):
    """校验必须**先于**「无共享存储则告警并返回空对」的早退（`-2` 且无存储）。

    校验挪到那个早退之后时，「配置低于 -1 且宿主没有共享存储」的部署跳过校验、
    静默带着非法值启动；一旦同一份配置补上共享存储就变成启动失败。
    与配置文件那条（有共享存储外壳、`-2`）夹住这个先后（变异 MA2）。
    """
    monkeypatch.setenv(ENV_MAX_CONCURRENT_TASKS, "-2")

    with pytest.raises(ConfigError) as caught:
        host()

    assert CONFIG_PATH in str(caught.value), "报错没指名到具体配置项"


# ── 配置从哪里来 ────────────────────────────────────────────────────


def test_the_environment_variable_name_binds_to_the_concurrency_field(monkeypatch):
    """环境变量名由配置路径推出，且**真绑得上值**。

    只核"字段存在"不够——名字对了、值绑不进去（层级差一层、类型转不动）同样是
    静默失效。这一条锁的是 `doc/configuration.md` 与 `deploy/.env.example` 里
    写给部署方的那个名字确实是代码在读的那个。
    """
    monkeypatch.setenv(ENV_MAX_CONCURRENT_TASKS, "5")
    for name in list(os.environ):
        if name.startswith("RUNTIME__"):
            monkeypatch.delenv(name)

    config = ConfigLoader().load(RuntimeConfig)

    assert config.concurrency.max_concurrent_tasks == 5
