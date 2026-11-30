"""一键验证脚本：运行 mock 样例并生成评估报告。"""

import json
import logging
import sys
import traceback
from pathlib import Path

# 使用本模块专用日志器与显式处理器，不修改全局 root logger 配置
logger = logging.getLogger("post_loan_risk_eval_agent.dryrun")
logger.setLevel(logging.INFO)
logger.propagate = False
_handler = logging.StreamHandler(sys.stderr)
_handler.setFormatter(
    logging.Formatter(
        "%(asctime)s [%(levelname)s] %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )
)
logger.addHandler(_handler)

# 在 Windows 非 UTF-8 终端上保证中文和 emoji 正常输出
try:
    if sys.platform == "win32" and sys.stdout.encoding.lower() != "utf-8":
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
except (AttributeError, OSError) as exc:
    logger.warning("无法重配终端编码: %s", exc)


def _setup_import_path() -> None:
    """确保 agent 代码目录可导入（agent/ -> core/, mcp/）。"""
    agent_dir = str(Path(__file__).resolve().parent.parent / "agent")
    if agent_dir not in sys.path:
        sys.path.append(agent_dir)


def _check_yaml() -> None:
    try:
        import yaml  # noqa: F401
    except ImportError as import_err:
        logger.error("pyyaml 未安装，请运行: pip install pyyaml (%s)", import_err)
        raise


def main() -> int:
    """运行全部 mock 样例并生成评估报告。"""
    _setup_import_path()
    _check_yaml()

    from core.engine import RiskEngine

    engine = RiskEngine()
    dataset_dir = Path(__file__).resolve().parent.parent / "dataset"
    files = sorted(dataset_dir.glob("demo_*.json"))
    logger.info("找到 %d 个 mock 文件\n", len(files))

    for fp in files:
        data = json.loads(fp.read_text(encoding="utf-8"))
        result = engine.evaluate(data)
        cls = result["classification"]
        risk_text = "有 ❌" if cls["has_risk"] else "无 ✅"
        logger.info("=" * 72)
        logger.info("文件: %s", fp.name)
        logger.info("企业: %s", data.get("name"))
        logger.info("最终评分: %s  五级分类: %s  违约风险: %s", result["final_score"], cls["level"], risk_text)
        if result.get("veto_hit"):
            logger.info("触发: Layer1 一票否决（硬止损）")
        else:
            logger.info("基础分: %s  专家修正: +%s", result["base_score"], result["expert_total"])
        logger.info("=" * 72)

        out = dataset_dir / (fp.stem + ".report.md")
        out.write_text(result["report"], encoding="utf-8")
        logger.info("报告已生成: %s\n", out.relative_to(Path(__file__).resolve().parent.parent))

    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        logger.error("运行失败: %s", exc)
        logger.debug(traceback.format_exc())
        sys.exit(1)
