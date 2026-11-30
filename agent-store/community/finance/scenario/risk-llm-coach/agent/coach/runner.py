"""
引擎隔离子进程运行管理模块 (Engine Runner)
==========================================

将引擎执行放入**独立隔离进程**（``multiprocessing`` 的 spawn：全新 Python
解释器、不创建 shell、不经任何 shell 解析），规避 debt/entity 同名
``risk_engine`` 包冲突与第三方依赖差异；运行结果写入
``artifacts/{run_id}/result.json``，调用方读取并返回。

引擎 id 与运行参数**不进入任何命令/argv**：写入运行目录的 ``job.json``
任务文件，子进程经 ``coach.executor.run_job_file`` 读取；配合注册表白名单
校验（白名单外直接拒绝），不存在命令/参数注入面。

图表产物 PNG 位于同一 artifacts 目录，后端通过白名单路径提供访问
（见 dryrun/backend）。
"""

import json
import logging
import multiprocessing
import os
import sys
import time
import traceback
import uuid

logger = logging.getLogger(__name__)

# coach 包所在目录（<project>/agent），子进程全新解释器据此定位 coach.executor
_REPO_AGENT_DIR = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))  # <project>/agent

# 默认 artifacts 根（工程 output/artifacts）
_DEFAULT_ART_ROOT = os.path.abspath(
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "output", "artifacts")
)

# spawn 进程上下文：Windows/Linux 下子进程均为全新解释器，天然干净隔离
_SPAWN_CTX = multiprocessing.get_context("spawn")


def _run_id() -> str:
    """生成运行目录 id（纯内部随机名，不含任何引擎数据）。"""
    stamp = time.strftime("%Y%m%d-%H%M%S")
    return f"run_{stamp}_{uuid.uuid4().hex[:6]}"


def _executor_child(job_path: str, artifacts_dir: str, err_log: str, agent_dir: str) -> None:
    """隔离子进程入口（spawn 全新解释器）。

    子进程 stderr/stdout 重定向到 ``err_log`` 便于失败诊断；随后在
    ``coach.executor.run_job_file`` 内执行目标引擎教学流水线并写出
    ``result.json``。异常信息写入 err_log，不抛出到父进程。
    """
    if agent_dir not in sys.path:
        # 追加而非 insert(0)：避免抢占前序路径造成模块重名遮蔽（G.PSL.03）
        sys.path.append(agent_dir)
    redirect = None
    try:
        redirect = open(err_log, "w", encoding="utf-8", errors="replace")
        sys.stdout = redirect
        sys.stderr = redirect
    except OSError:
        redirect = None
    try:
        from coach.executor import run_job_file

        run_job_file(job_path, artifacts_dir)
    except BaseException:  # noqa: BLE001：崩溃信息也写入 err_log 供诊断
        traceback.print_exc()
    finally:
        if redirect is not None:
            try:
                redirect.flush()
                redirect.close()
            except OSError:
                pass


def _tail(path: str, limit: int = 2000) -> str:
    """读取诊断日志末尾若干字符。"""
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            data = f.read()
        return data[-limit:]
    except OSError:
        return ""


def run_engine(engine_id: str, params: dict, artifacts_root: str = None, timeout: int = 600) -> dict:
    """隔离子进程运行指定引擎，返回 result.json 内容。

    参数:
        engine_id: engines.yaml 中引擎 id。
        params: 覆盖引擎默认参数的字典。
        artifacts_root: 产物根目录；缺省用工程 output/artifacts。

    返回:
        统一展示 schema dict；失败时含 "error" 字段。
    """
    artifacts_root = artifacts_root or _DEFAULT_ART_ROOT

    # 引擎白名单校验：engine_id 必须存在于注册表，白名单外直接拒绝
    from .registry import load_registry

    if engine_id not in load_registry():
        raise ValueError(f"engine_id 不在引擎注册表白名单内: {engine_id}")

    os.makedirs(artifacts_root, exist_ok=True)
    run_dir = os.path.join(artifacts_root, _run_id())
    os.makedirs(run_dir, exist_ok=True)

    # 任务定义（engine_id + params）写入 job.json：数据只经文件传给子进程，
    # 不进入任何命令/argv；无 shell 解析，无命令/参数注入面。
    job_path = os.path.join(run_dir, "job.json")
    with open(job_path, "w", encoding="utf-8") as f:
        json.dump({"engine_id": engine_id, "params": params}, f, ensure_ascii=False)

    err_log = os.path.join(run_dir, "stderr.log")
    logger.info("启动引擎隔离进程：%s（%s）", engine_id, run_dir)
    t0 = time.time()
    proc = _SPAWN_CTX.Process(
        target=_executor_child,
        args=(job_path, run_dir, err_log, _REPO_AGENT_DIR),
        name=f"engine-{engine_id}",
    )
    proc.start()
    proc.join(timeout)
    if proc.is_alive():
        proc.terminate()
        proc.join(5)
        if proc.is_alive():
            proc.kill()
            proc.join(5)
        logger.error("引擎 %s 执行超时（%ss）", engine_id, timeout)
        return {
            "engine_id": engine_id,
            "error": f"执行超时（>{timeout}s）",
            "disclaimer": "全部数据为模拟合成，仅供学习演示。",
        }
    proc_rc = proc.exitcode

    result_path = os.path.join(run_dir, "result.json")
    if not os.path.exists(result_path) or proc_rc != 0:
        err_tail = _tail(err_log)
        logger.error("引擎 %s 执行失败(rc=%s)。诊断:\n%s", engine_id, proc_rc, err_tail)
        return {
            "engine_id": engine_id,
            "error": f"执行失败：{err_tail[:400]}",
            "disclaimer": "全部数据为模拟合成，仅供学习演示。",
        }

    with open(result_path, encoding="utf-8") as f:
        result = json.load(f)

    result["run_dir"] = run_dir
    result["elapsed_seconds"] = round(time.time() - t0, 2)
    # 图表与数据 CSV 文件路径转为 artifacts 相对名（后端静态化/下载）
    for chart in result.get("charts", []):
        chart["file"] = os.path.relpath(os.path.join(run_dir, chart["file"]), artifacts_root).replace("\\", "/")
    for csv_item in result.get("data", {}).get("csv_files", []):
        csv_item["file"] = os.path.relpath(os.path.join(run_dir, csv_item["file"]), artifacts_root).replace("\\", "/")
    logger.info("引擎 %s 完成，耗时 %.1fs", engine_id, result["elapsed_seconds"])
    return result
