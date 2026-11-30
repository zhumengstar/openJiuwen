"""Evaluation Result/Report 产出（FEAT-003 T003）。

Result 写入 ``evaluations/{run_id}/``（JSONL：逐样本结果 + 汇总段），
Report 写入 ``reports/{run_id}/``（Markdown + 附属 JSON 摘要）；自然语言
最终结论由 ``build_final_text`` 组装。多次 Run 写入独立子目录；产物脱敏，
不含完整 Query、用户原文、Prompt、模型推理或服务端绝对路径。
"""

from evaluation_agent.report.text import (
    CONCLUSION_LABELS,
    build_final_text,
    format_metric_value,
)
from evaluation_agent.report.writer import (
    REPORT_RELATIVE_PATH,
    REPORT_SUMMARY_RELATIVE_PATH,
    RESULT_RELATIVE_PATH,
    ReportArtifacts,
    write_report,
    write_result,
    write_run_reports,
)

__all__ = [
    "CONCLUSION_LABELS",
    "REPORT_RELATIVE_PATH",
    "REPORT_SUMMARY_RELATIVE_PATH",
    "RESULT_RELATIVE_PATH",
    "ReportArtifacts",
    "build_final_text",
    "format_metric_value",
    "write_report",
    "write_result",
    "write_run_reports",
]
