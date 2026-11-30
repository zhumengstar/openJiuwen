#!/usr/bin/env python3
"""
证券 QA 提示词优化 CLI 总控。

用法：
    python agent/run_pipeline.py --prompt-file dataset/system_prompts.md --mode deep
    python agent/run_pipeline.py --prompt "你是……" --mode quick

结果写入 ``outputs/<run_id>/``：
  - combined_report.html         单 HTML 汇总报告（基线 vs 最终）
  - combined_report_data.json    结构化结果数据
  - new_system_prompts.md        优化后的系统提示词
  - optimization_summary.md      优化点总结
"""

import argparse
import json
import logging
import os
import sys
from datetime import datetime, timezone

_AGENT_DIR = os.path.dirname(os.path.abspath(__file__))
if _AGENT_DIR not in sys.path:
    sys.path.append(_AGENT_DIR)

from engine import run_optimization  # noqa: E402

logger = logging.getLogger(__name__)


def _load_prompt(prompt_file, prompt_text):
    if prompt_text:
        return prompt_text
    if prompt_file and os.path.isfile(prompt_file):
        with open(prompt_file, "r", encoding="utf-8") as f:
            return f.read().strip()
    default_md = os.path.join(os.path.dirname(_AGENT_DIR), "dataset", "system_prompts.md")
    if os.path.isfile(default_md):
        with open(default_md, "r", encoding="utf-8") as f:
            return f.read().strip()
    return ""


def main():
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    parser = argparse.ArgumentParser(description="证券 QA 提示词优化（基于 badcase 回测）")
    parser.add_argument("--prompt-file", default=None, help="优化前提示词 MD 文件路径")
    parser.add_argument("--prompt", default=None, help="直接传入优化前提示词文本")
    parser.add_argument("--mode", choices=["quick", "deep"], default="quick",
                        help="优化深度：quick=单轮，deep=迭代闭环（默认 quick）")
    parser.add_argument("--dataset", default=None, help="badcase CSV 路径（默认 dataset/bad_cases.csv）")
    parser.add_argument("--threshold", type=float, default=0.80, help="四维通过率阈值（默认 0.80）")
    parser.add_argument("--max-iterations", type=int, default=5, help="深度模式最大迭代轮次（默认 5）")
    parser.add_argument("--output-base", default=None, help="结果根目录（默认 <工程根>/outputs）")
    args = parser.parse_args()

    baseline_prompt = _load_prompt(args.prompt_file, args.prompt)
    if not baseline_prompt:
        logger.error("未提供优化前提示词（请用 --prompt 或 --prompt-file），退出。")
        return 1

    project_dir = os.path.dirname(_AGENT_DIR)
    run_id = datetime.now(timezone.utc).astimezone().strftime("%Y%m%d-%H%M%S")
    base = os.path.abspath(args.output_base) if args.output_base else os.path.join(project_dir, "outputs")
    output_dir = os.path.join(base, run_id)
    os.makedirs(output_dir, exist_ok=True)

    dataset_path = args.dataset or os.path.join(project_dir, "dataset", "bad_cases.csv")
    eval_dir = os.path.join(project_dir, "dataset", "evulations")

    logger.info("=" * 60)
    logger.info("证券 QA 提示词优化 - 启动")
    logger.info("模式：%s  阈值：%.0f%%  最大迭代：%s", args.mode, args.threshold * 100, args.max_iterations)
    logger.info("badcase：%s", dataset_path)
    logger.info("输出目录：%s", output_dir)
    logger.info("=" * 60)

    def _progress(pct, stage, msg):
        logger.info("[%3d%%] %s: %s", pct, stage, msg)

    try:
        report_data, summary, report_html = run_optimization(
            baseline_prompt=baseline_prompt,
            mode=args.mode,
            progress_cb=_progress,
            dataset_path=dataset_path,
            eval_dir=eval_dir,
            threshold=args.threshold,
            max_iterations=args.max_iterations,
        )
    except Exception as exc:  # noqa: BLE001
        logger.error("优化失败：%s", exc)
        return 2

    final = report_data.get("final") or {}
    final_prompt = final.get("prompt", "")

    report_html_path = os.path.join(output_dir, "combined_report.html")
    with open(report_html_path, "w", encoding="utf-8") as f:
        f.write(report_html)

    report_json_path = os.path.join(output_dir, "combined_report_data.json")
    with open(report_json_path, "w", encoding="utf-8") as f:
        json.dump(report_data, f, ensure_ascii=False, indent=2)

    prompt_md_path = os.path.join(output_dir, "new_system_prompts.md")
    with open(prompt_md_path, "w", encoding="utf-8") as f:
        f.write(f"# 优化后的系统提示词\n\n生成时间：{report_data.get('generated_at')}\n\n{'=' * 80}\n\n{final_prompt}")

    summary_md_path = os.path.join(output_dir, "optimization_summary.md")
    with open(summary_md_path, "w", encoding="utf-8") as f:
        f.write("# 优化点总结\n\n")
        f.write(summary)
        f.write("\n")

    logger.info("\n" + "=" * 60)
    logger.info("完成")
    logger.info("汇总 HTML：%s", report_html_path)
    logger.info("汇总 JSON：%s", report_json_path)
    logger.info("优化后提示词：%s", prompt_md_path)
    logger.info("优化点总结：%s", summary_md_path)
    logger.info("=" * 60)
    return 0


if __name__ == "__main__":
    sys.exit(main())