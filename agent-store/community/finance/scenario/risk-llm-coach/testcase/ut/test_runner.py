"""runner 隔离子进程安全运行测试（CVGS subprocess/shell 规则回归）。"""

import json
import os

import pytest
from coach import registry as registry_module
from coach import runner


@pytest.fixture
def fake_registry(monkeypatch):
    """白名单注册表（含 liqrisk，不含恶意 id）。"""
    monkeypatch.setattr(registry_module, "load_registry", lambda: {"liqrisk": {"id": "liqrisk"}})


class _FakeCtx:
    """桩 spawn 上下文：不真正起进程，模拟子进程写出 result.json。

    alive=True 时模拟进程 join 后仍存活（超时场景），其余为正常完成。
    """

    def __init__(self, alive=False):
        self.alive = alive
        self.processes = []

    class FakeProcess:
        def __init__(self, target=None, args=(), name=None):
            # 与 multiprocessing.Context.Process 一致：构造不接收 ctx；
            # 测试里 runner._SPAWN_CTX 已被替换为本 FakeCtx 实例。
            self._ctx = runner._SPAWN_CTX
            self._target = target
            self.args = args
            self._name = name
            self.exitcode = 0

        @property
        def name(self):
            return self._name

        def start(self):
            self._ctx.processes.append(self)
            # 模拟子进程：读取 job.json 后写出 result.json 与 stderr.log
            job_path, artifacts_dir, err_log, agent_dir = self.args
            with open(job_path, encoding="utf-8") as fh:
                spec = json.load(fh)
            payload = {
                "engine_id": spec["engine_id"],
                "engine_label": "liq",
                "param_version": "v1",
                "engine_version": "0.1",
                "params_used": spec.get("params", {}),
                "disclaimer": "",
                "summary_rows": [{"name": "净稳定资金比例", "value": 1.2}],
                "sections": [],
                "narrative": "模拟叙述",
                "charts": [],
                "data": {"csv_files": []},
            }
            with open(os.path.join(artifacts_dir, "result.json"), "w", encoding="utf-8") as fh:
                json.dump(payload, fh, ensure_ascii=False)
            with open(err_log, "w", encoding="utf-8") as fh:
                fh.write("mock child log\n")

        def join(self, timeout=None):
            _ = (self, timeout)
            return None

        def is_alive(self):
            return self._ctx.alive

        def terminate(self):
            self.exitcode = -15

        def kill(self):
            self.exitcode = -9


setattr(_FakeCtx, "Process", _FakeCtx.FakeProcess)


def test_unknown_engine_rejected_before_start(monkeypatch, tmp_path, fake_registry):
    """engine_id 不在注册表白名单 → ValueError，绝不创建隔离进程。"""
    ctx = _FakeCtx()
    monkeypatch.setattr(runner, "_SPAWN_CTX", ctx)
    with pytest.raises(ValueError, match="白名单"):
        runner.run_engine("evil --pwn;touch x", {"a": 1}, artifacts_root=str(tmp_path))
    assert ctx.processes == []


def test_valid_engine_isolated_process(monkeypatch, tmp_path, fake_registry):
    """合法引擎：engine_id/params 经 job.json 传给 spawn 隔离子进程。"""
    ctx = _FakeCtx()
    monkeypatch.setattr(runner, "_SPAWN_CTX", ctx)

    params = {"amount": 1e8, "note": "a;b |c &&d"}
    result = runner.run_engine("liqrisk", params, artifacts_root=str(tmp_path))

    assert len(ctx.processes) == 1
    proc = ctx.processes[0]
    assert proc.name == "engine-liqrisk"
    job_path, artifacts_dir, err_log, agent_dir = proc.args
    # job.json 承载引擎 id 与参数，进程名/目录不掺入用户输入
    assert os.path.dirname(job_path) == artifacts_dir
    assert artifacts_dir == result["run_dir"]
    with open(job_path, encoding="utf-8") as fh:
        spec = json.load(fh)
    assert spec["engine_id"] == "liqrisk"
    assert spec["params"] == params
    assert os.path.isdir(agent_dir)  # coach/agent 目录存在
    # 结果正常返回
    assert result["engine_id"] == "liqrisk"
    assert result["summary_rows"][0]["name"] == "净稳定资金比例"


def test_timeout_terminates_process(monkeypatch, tmp_path, fake_registry):
    """隔离进程超时 → terminate/kill 并返回错误结果。"""
    ctx = _FakeCtx(alive=True)
    monkeypatch.setattr(runner, "_SPAWN_CTX", ctx)
    result = runner.run_engine("liqrisk", {}, artifacts_root=str(tmp_path), timeout=1)
    assert "执行超时" in (result.get("error") or "")
    assert ctx.processes[0].exitcode in (-15, -9)
