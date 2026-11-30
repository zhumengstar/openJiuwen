#!/bin/bash
# app-risk-suite 完整工作流演示脚本
# 用法：bash examples/demo_workflow.sh

set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SUITE_DIR="$(dirname "$SCRIPT_DIR")"
cd "$SUITE_DIR"

echo "============================================================"
echo "  app-risk-suite 完整工作流演示"
echo "============================================================"

echo ""
echo "[1/9] 五维评估指引 — 根据描述推荐等级"
echo "------------------------------------------------------------"
python app-risk-dimension-guide/scripts/dimension_guide.py \
  --description "面向客户的智能投顾系统，管理千万级用户资产，大模型自动执行交易"

echo ""
echo "[2/9] 案例查询 — 查找相似案例"
echo "------------------------------------------------------------"
python app-risk-case-lookup/scripts/case_lookup.py --keyword "投顾"

echo ""
echo "[3/9] 单应用定级 — 五维输入风险判定"
echo "------------------------------------------------------------"
python app-risk-classify/scripts/classify.py \
  --name "智能投顾系统" --scenario L3 --scale L2 --impact L3 --dependency L3 --complexity L3

echo ""
echo "[4/9] 管控查询 — 获取高风险管控要求"
echo "------------------------------------------------------------"
python app-risk-control-query/scripts/query_control.py --level 高风险

echo ""
echo "[5/9] 批量评估 — 导入10条应用"
echo "------------------------------------------------------------"
python app-risk-batch-assess/scripts/batch_assess.py --file examples/batch_input.csv

echo ""
echo "[6/9] 热力矩阵 — 生成风险分布"
echo "------------------------------------------------------------"
python app-risk-heatmap/scripts/generate_heatmap.py --apps examples/apps_list.json

echo ""
echo "[7/9] 差异分析 — 检查定级一致性"
echo "------------------------------------------------------------"
python app-risk-gap-analysis/scripts/gap_analysis.py

echo ""
echo "[8/9] 报表导出 — 生成监管报送 Excel"
echo "------------------------------------------------------------"
python app-risk-report-export/scripts/export_report.py \
  --apps examples/apps_list.json --cover examples/cover_info.json --output examples/demo_report.xlsx

echo ""
echo "[9/9] 全部管控矩阵 — 查询四级管控要求"
echo "------------------------------------------------------------"
python app-risk-control-query/scripts/query_control.py

echo ""
echo "============================================================"
echo "  演示完成！生成的报表：examples/demo_report.xlsx"
echo "============================================================"
