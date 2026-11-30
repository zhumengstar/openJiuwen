"""Example: optimize a skill with the example scenario.

Usage:
  python examples/optimize_example.py
"""

from __future__ import annotations

import asyncio
import logging
from pathlib import Path

from evo_agent.config import EvolveConfig
from evo_agent.optimizer_runner import run_optimization
from evo_agent.types import OptimizeRequest

logger = logging.getLogger(__name__)


def _ensure_example_logging() -> None:
    if logger.handlers:
        return
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False


async def main() -> None:
    _ensure_example_logging()
    config = EvolveConfig.get()

    request = OptimizeRequest(
        dataset_manifest_path=Path("./datasets/example/dataset.yaml"),
        adapter_url="http://localhost:9090",
        skills=["example_skill"],
        scenario="example",
        num_epochs=3,
        batch_size=4,
    )

    report = await run_optimization(request, config)
    logger.info("Optimization completed: %s", report.skills)
    logger.info(
        "  Score: %s -> %s (%s)",
        report.score_before,
        report.score_after,
        report.improvement,
    )
    logger.info("  Edits: %s", report.edits_applied)
    logger.info("  Artifacts: %s", report.artifact_dir)


if __name__ == "__main__":
    asyncio.run(main())
