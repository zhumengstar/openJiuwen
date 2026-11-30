"""ConsoleProgressCallback — 把 Trainer 生命周期事件输出到控制台日志。

为 CLI 路径（现场部署、无 Job/SSE）提供长任务可观测性：每轮 epoch 在终端
实时可见进度，避免几十分钟零反馈。不依赖 ``Job`` / SSE buffer。

继承 agent-core ``Callbacks``，签名严格对齐基类，确保 ``ComposedCallbacks``
按正确顺序调用（``SkillDocumentCallbacks`` → 本 callback）。
"""

from __future__ import annotations

import logging
from typing import TYPE_CHECKING

from openjiuwen.agent_evolving.trainer.progress import Callbacks

from evo_agent.stdio_utf8 import ensure_utf8_stdio

if TYPE_CHECKING:
    from openjiuwen.agent_evolving.dataset import EvaluatedCase
    from openjiuwen.agent_evolving.trainer.progress import Progress
    from openjiuwen.core.single_agent import BaseAgent

logger = logging.getLogger(__name__)


def _mean_score(eval_info: list[EvaluatedCase]) -> float:
    """从 eval_info 算验证集平均分；空集返回 0.0。"""
    scores = [ec.score for ec in eval_info if hasattr(ec, "score")]
    return sum(scores) / len(scores) if scores else 0.0


def _ensure_console_logging() -> None:
    """CLI 无 logging 配置时，把本 logger 接到 stdout，保证进度可见。"""
    if logger.handlers:
        return
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False


class ConsoleProgressCallback(Callbacks):  # type: ignore[misc]
    """将 Trainer 生命周期事件实时输出到控制台（CLI 专用）。

    与 ``ProgressCallback``（API 路径，写 Job + SSE）对应，本类无任何外部
    状态依赖，适合本地同步运行的 CLI。输出与 ``run_optimize.py`` 的日志
    风格一致。
    """

    def __init__(self) -> None:
        ensure_utf8_stdio()
        _ensure_console_logging()
        # optimizer_runner 汇总报告时读取（与 ProgressCallback 字段对齐）
        self.candidate_per_epoch_scores: list[float] = []
        self.val_per_epoch_scores: list[float] = []
        self.val_per_epoch_case_scores: list[list[float]] = []
        self.val_score_before: float = 0.0

    def on_train_begin(
        self,
        agent: BaseAgent,
        progress: Progress,
        eval_info: list[EvaluatedCase],
    ) -> None:
        baseline = _mean_score(eval_info)
        self.val_score_before = baseline
        n_val = len(eval_info) if eval_info else 0
        logger.info(
            "训练开始：共 %s 轮，%s 个验证 case，基线分数 %.3f",
            progress.max_epoch,
            n_val,
            baseline,
        )

    def on_train_epoch_begin(
        self,
        agent: BaseAgent,
        progress: Progress,
    ) -> None:
        logger.info("  第 %s/%s 轮开始", progress.current_epoch, progress.max_epoch)

    def on_train_epoch_end(
        self,
        agent: BaseAgent,
        progress: Progress,
        eval_info: list[EvaluatedCase],
    ) -> None:
        val_score = _mean_score(eval_info)
        self.candidate_per_epoch_scores.append(val_score)
        self.val_per_epoch_scores.append(float(progress.best_score))
        self.val_per_epoch_case_scores.append(
            [float(ec.score) for ec in eval_info if hasattr(ec, "score")]
        )
        logger.info(
            "  第 %s/%s 轮完成：验证 %.3f，最佳 %.3f，训练 %.3f",
            progress.current_epoch,
            progress.max_epoch,
            val_score,
            progress.best_score,
            progress.current_epoch_score,
        )

    def on_train_end(
        self,
        agent: BaseAgent,
        progress: Progress,
        eval_info: list[EvaluatedCase],
    ) -> None:
        logger.info("训练结束：最佳验证分数 %.3f", progress.best_score)
