"""
证券 QA 提示词优化引擎（自包含，供 CLI 与 Web 后端复用）。

核心流程（对标 badcase_analysis 的迭代回测总控）：

  基线评估（老提示词）→ 逐条生成优化建议 → 综合生成新提示词
      → 回测（新提示词）→ 四维通过率达标闭环（可选深度迭代）→ 汇总报告

两种优化深度：
  ``quick``：单轮优化（基线 → 新提示词 → 回测一次 → 报告）
  ``deep`` ：迭代闭环（反复回测优化，直到四维通过率达标或达到最大轮次）
"""

import logging
import os
import re
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone

import pandas as pd
from openai import OpenAI, BadRequestError, APIError

from llm_env import config_error_hint, get_openai_config, project_root
from report_html import FOUR_DIM_FIELDS, build_combined_iterative_report_html, classify_eval_pass_fail

logger = logging.getLogger(__name__)

PASS_RATE_THRESHOLD = 0.80
MAX_ITERATIONS = 5


# ---------------------------------------------------------------------------
# 大模型调用函数
# ---------------------------------------------------------------------------
def call_api(prompt, model_type="standard"):
    """调用 OpenAI 兼容大模型。

    ``standard`` 非流式（优化建议/综合提示词），``reasoning`` 流式（生成 + 四维评估，可返回 reasoning_content）。
    """
    try:
        api_key, api_url, model_name, model_desc = get_openai_config(model_type)

        if not api_key or not str(api_key).strip():
            raise RuntimeError(f"未读取到 API Key（{config_error_hint(model_type)}，.env 在 {project_root()}）")
        if not api_url or not str(api_url).strip():
            raise RuntimeError("未读取到 API URL，请在项目根 .env 中设置 API_URL")
        if not model_name or not str(model_name).strip():
            raise RuntimeError(f"未读取到模型 ID（{config_error_hint(model_type)}）")

        client = OpenAI(api_key=api_key, base_url=api_url)

        if model_type == "reasoning":
            request_params = {
                "model": model_name,
                "messages": [{"role": "user", "content": prompt}],
                "temperature": 0.3,
                "max_tokens": 4000,
                "stream": True,
            }
            stream = client.chat.completions.create(**request_params)

            reasoning_parts = []
            content_parts = []
            for chunk in stream:
                if chunk.choices and chunk.choices[0].delta:
                    delta = chunk.choices[0].delta
                    if getattr(delta, "reasoning_content", None):
                        reasoning_parts.append(delta.reasoning_content)
                    if getattr(delta, "content", None):
                        content_parts.append(delta.content)

            reasoning_text = "".join(reasoning_parts)
            content_text = "".join(content_parts)

            # 兼容把思考过程也塞进 content 的接口
            if not reasoning_text and content_text:
                for marker in ("### ", "## ", "综上", "最终", "结论", "回答："):
                    if marker in content_text:
                        head, tail = content_text.split(marker, 1)
                        reasoning_text = head.strip()
                        content_text = (marker + tail).strip()
                        break

            return {"reasoning": reasoning_text, "content": content_text}

        request_params = {
            "model": model_name,
            "messages": [{"role": "user", "content": prompt}],
            "temperature": 0.3,
            "max_tokens": 4000,
            "stream": False,
        }
        response = client.chat.completions.create(**request_params)
        result = response.choices[0].message.content.strip()
        return {"reasoning": "", "content": result}

    except (BadRequestError, APIError) as exc:
        logger.warning("[call_api] %s 调用错误：%s - %s", model_desc, type(exc).__name__, exc)
        return None
    except Exception as exc:  # noqa: BLE001
        logger.warning("[call_api] 未知错误：%s - %s", type(exc).__name__, exc)
        return None


# ---------------------------------------------------------------------------
# 数据加载
# ---------------------------------------------------------------------------
def load_bad_cases(data_path):
    try:
        df = pd.read_csv(data_path, encoding="utf-8")
        required_cols = ["id", "用户输入", "输出", "审核意见"]
        missing_cols = [c for c in required_cols if c not in df.columns]
        if missing_cols:
            raise ValueError(f"CSV 缺少必要列：{missing_cols}")

        if "正确的回答备注" not in df.columns:
            df["正确的回答备注"] = ""
        else:
            df["正确的回答备注"] = df["正确的回答备注"].fillna("")

        df = df[df["用户输入"].notna() & (df["用户输入"].str.strip() != "")]
        df["输出"] = df["输出"].fillna("").astype(str)
        df = df[df["输出"] != "nan"]
        df = df.reset_index(drop=True)
        return df
    except Exception as exc:  # noqa: BLE001
        logger.warning("读取数据失败：%s", exc)
        return pd.DataFrame()


def load_evaluation_prompts(evulations_dir):
    prompt_files = {
        "准确性": "准确性提示词.txt",
        "合规性": "合规提示词.txt",
        "完整性": "完整性提示词.txt",
        "逻辑性": "逻辑性提示词.txt",
    }
    prompts = {}
    for dimension, filename in prompt_files.items():
        file_path = os.path.join(evulations_dir, filename)
        if not os.path.exists(file_path):
            logger.warning("警告：%s 不存在", filename)
            continue
        with open(file_path, encoding="utf-8") as f:
            prompts[dimension] = f.read()
    return prompts


def extract_parameters(user_input, output):
    params = {"startTime": "", "question": "", "answer": output, "history": "", "referList": ""}
    try:
        m = re.search(r"# \*当前时间\*[:：]\s*(.+?)(?=\n# \*|$)", user_input, re.DOTALL)
        if m:
            params["startTime"] = m.group(1).strip()
        m = re.search(r"# \*用户问题\*[:：]\s*(.+?)(?=\n# \*|$)", user_input, re.DOTALL)
        if m:
            params["question"] = m.group(1).strip()
        m = re.search(r"# \*对话历史\*[:：]\s*(.+?)(?=\n# \*数据配图\*|$)", user_input, re.DOTALL)
        if m:
            params["history"] = m.group(1).strip()
        m = re.search(r"# \*参考数据\*[:：]\s*(.+?)(?=\n# \*|$)", user_input, re.DOTALL)
        if m:
            params["referList"] = m.group(1).strip()
    except Exception as exc:  # noqa: BLE001
        logger.warning("提取参数出错：%s", exc)
    return params


# ---------------------------------------------------------------------------
# 优化 / 评估提示词构造
# ---------------------------------------------------------------------------
def generate_optimization_suggestion(user_input, output, audit_opinion, correct_answer_note, system_prompt):
    prompt = f"""你是一个证券行业智能问答系统优化专家。请分析以下 badcase，并提供系统提示词的优化建议。

【用户输入】
{user_input}

【当前输出】
{output}

【审核意见】
{audit_opinion}

【正确的回答备注】
{correct_answer_note}

【当前系统提示词】
{system_prompt}

请分析：
1. 当前系统提示词存在什么问题？
2. 如何优化系统提示词以避免类似问题？

请提供具体的优化后的系统提示词。"""
    resp = call_api(prompt, model_type="standard")
    return resp.get("content", "") if resp else ""


def generate_comprehensive_system_prompt(all_optimization_suggestions, current_system_prompt):
    prompt = f"""你是一个证券行业智能问答系统优化专家。请综合分析以下所有 badcase 的优化建议，生成一个新的、改进后的系统提示词。

【当前系统提示词】
{current_system_prompt}

【所有 Badcase 的优化建议】
{all_optimization_suggestions}

请分析：
1. 从所有优化建议中提取共同的问题和改进点
2. 综合所有建议，生成一个新的、更完善的系统提示词
3. 新的提示词应该能够解决所有 badcase 中发现的问题

请直接输出优化后的系统提示词，不需要额外的解释说明。"""
    resp = call_api(prompt, model_type="standard")
    return resp.get("content", "") if resp else ""


def generate_optimized_output(user_input, system_prompt):
    prompt = f"{system_prompt}\n\n请回答以下问题：\n\n{user_input}"
    resp = call_api(prompt, model_type="reasoning")
    if resp:
        return {"reasoning": resp.get("reasoning", ""), "content": resp.get("content", "")}
    return {"reasoning": "", "content": "生成失败"}


def evaluate_output(eval_prompts, params, optimized_output):
    important_note = """【重要评估说明】
1. 以下是审核标准，标准中可能包含示例，这些示例仅用于说明标准，不是实际评估内容。
2. 请严格根据下方【实际评估内容】部分的答案进行评估，不要将审核标准中的示例误认为实际答案。
3. 评估时只需检查【实际评估内容】中的答案是否符合审核标准。

"""
    evaluations = {}
    evaluation_prompts = {}
    for dimension, template in eval_prompts.items():
        try:
            prompt = template
            prompt = prompt.replace("startTime", params["startTime"])
            prompt = prompt.replace("question", params["question"])
            prompt = prompt.replace("answer", optimized_output)
            prompt = prompt.replace("history", params["history"])
            prompt = prompt.replace("referList", params["referList"])
            prompt = important_note + "\n【实际评估内容】\n" + prompt
            evaluation_prompts[dimension] = prompt

            max_retries = 3 if dimension == "合规性" else 1
            response = None
            for attempt in range(max_retries):
                response = call_api(prompt, model_type="reasoning")
                if response:
                    break
                if attempt < max_retries - 1:
                    time.sleep(3)
            evaluations[dimension] = response.get("content", "评估失败") if response else "评估失败"
        except Exception as exc:  # noqa: BLE001
            evaluations[dimension] = f"评估出错：{exc}"
    return evaluations, evaluation_prompts


def generate_optimization_summary(old_prompt, new_prompt, baseline_stats, final_stats):
    """简要总结优化点：优先大模型提炼，失败则基于四维通过率变化回退生成。"""
    def _pct(s):
        return f"{float(s) * 100:.1f}%" if s is not None else "—"

    lines = []
    for dim, _ in FOUR_DIM_FIELDS:
        b = baseline_stats.get(dim, {}).get("rate")
        f = final_stats.get(dim, {}).get("rate")
        if b is not None and f is not None:
            delta = float(f) - float(b)
            arrow = "↑" if delta > 0 else ("↓" if delta < 0 else "→")
            lines.append(f"{dim}：{_pct(b)} → {_pct(f)}（{arrow}{abs(delta) * 100:.1f}%）")
    fallback = "\n".join(lines)

    prompt = f"""你是证券行业智能问答系统提示词优化专家。请对比「优化前」与「优化后」两份系统提示词，
结合四维评估通过率变化，简要总结本次优化最关键的改进点（3~6 条，每条一行，精炼、可执行）。

【优化前系统提示词】
{old_prompt[:4000]}

【优化后系统提示词】
{new_prompt[:4000]}

【四维评估通过率变化】
{fallback}

请直接输出 Markdown 无序列表（每条以「- 」开头），不要输出标题或额外说明。"""
    resp = call_api(prompt, model_type="standard")
    if resp and resp.get("content", "").strip():
        return resp["content"].strip()
    return "优化点总结生成失败，四维通过率变化如下：\n" + fallback


# ---------------------------------------------------------------------------
# 单条 case 处理
# ---------------------------------------------------------------------------
def _format_params_text(params):
    return "\n".join(
        f"{k}: {(v[:50] if v else '空')}" for k, v in params.items()
    )


def _process_baseline_case(idx, row, system_prompt, eval_prompts):
    user_input = row["用户输入"]
    output = row["输出"]
    audit_opinion = row["审核意见"] if pd.notna(row["审核意见"]) else ""
    correct_answer_note = row["正确的回答备注"] if pd.notna(row["正确的回答备注"]) else ""

    params = extract_parameters(user_input, output)
    suggestion = generate_optimization_suggestion(
        user_input, output, audit_opinion, correct_answer_note, system_prompt
    )
    optimized_output_result = generate_optimized_output(user_input, system_prompt)
    optimized_output = optimized_output_result["content"]
    evaluations, evaluation_prompts = evaluate_output(eval_prompts, params, optimized_output)

    return {
        "序号": row.get("id", idx + 1),
        "用户输入": user_input,
        "原始输出": output,
        "审核意见": audit_opinion or "无",
        "正确的回答备注": correct_answer_note or "无",
        "完整参数": params,
        "提取的参数": _format_params_text(params),
        "优化建议": suggestion,
        "优化后的输出": optimized_output,
        "优化后的思考过程": optimized_output_result["reasoning"],
        "准确性评估": evaluations.get("准确性", "评估失败"),
        "合规性评估": evaluations.get("合规性", "评估失败"),
        "完整性评估": evaluations.get("完整性", "评估失败"),
        "逻辑性评估": evaluations.get("逻辑性", "评估失败"),
        "准确性评估提示词": evaluation_prompts.get("准确性", ""),
        "合规性评估提示词": evaluation_prompts.get("合规性", ""),
        "完整性评估提示词": evaluation_prompts.get("完整性", ""),
        "逻辑性评估提示词": evaluation_prompts.get("逻辑性", ""),
    }


def _process_final_case(idx, row, system_prompt, eval_prompts):
    user_input = row["用户输入"]
    output = row["输出"]
    audit_opinion = row["审核意见"] if pd.notna(row["审核意见"]) else ""
    correct_answer_note = row["正确的回答备注"] if pd.notna(row["正确的回答备注"]) else ""

    params = extract_parameters(user_input, output)
    optimized_output_result = generate_optimized_output(user_input, system_prompt)
    optimized_output = optimized_output_result["content"]
    evaluations, evaluation_prompts = evaluate_output(eval_prompts, params, optimized_output)

    return {
        "序号": row.get("id", idx + 1),
        "用户输入": user_input,
        "原始输出": output,
        "审核意见": audit_opinion or "无",
        "正确的回答备注": correct_answer_note or "无",
        "完整参数": params,
        "提取的参数": _format_params_text(params),
        "优化后的输出": optimized_output,
        "准确性评估": evaluations.get("准确性", "评估失败"),
        "合规性评估": evaluations.get("合规性", "评估失败"),
        "完整性评估": evaluations.get("完整性", "评估失败"),
        "逻辑性评估": evaluations.get("逻辑性", "评估失败"),
        "准确性评估提示词": evaluation_prompts.get("准确性", ""),
        "合规性评估提示词": evaluation_prompts.get("合规性", ""),
        "完整性评估提示词": evaluation_prompts.get("完整性", ""),
        "逻辑性评估提示词": evaluation_prompts.get("逻辑性", ""),
    }


# ---------------------------------------------------------------------------
# 统计与编排
# ---------------------------------------------------------------------------
def _collect_dim_stats(results):
    total = len(results)
    out = {}
    for dim_label, key in FOUR_DIM_FIELDS:
        p = f = u = 0
        for r in results:
            cat = classify_eval_pass_fail(r.get(key))
            if cat == "pass":
                p += 1
            elif cat == "fail":
                f += 1
            else:
                u += 1
        out[dim_label] = {"pass": p, "fail": f, "unknown": u, "rate": (p / total) if total else 0.0}
    return out


def _is_accepted(dim_stats, threshold):
    return all(v["rate"] >= threshold for v in dim_stats.values())


def _run_cases(df, worker_fn, worker_args, max_workers, progress_cb=None, pct_start=0, pct_end=100, label=""):
    results = []
    total = len(df)
    done = 0

    def _emit():
        if progress_cb:
            pct = pct_start + int((pct_end - pct_start) * (done / total if total else 1))
            progress_cb(pct, label, f"{label}：{done}/{total} 条")

    with ThreadPoolExecutor(max_workers=max_workers) as executor:
        future_to_idx = {executor.submit(worker_fn, idx, row, *worker_args): idx for idx, row in df.iterrows()}
        for future in as_completed(future_to_idx):
            idx = future_to_idx[future]
            try:
                results.append(future.result())
            except Exception as exc:  # noqa: BLE001
                logger.warning("第 %s 条 badcase 处理失败：%s", idx + 1, exc)
            done += 1
            _emit()

    results.sort(key=lambda x: x.get("序号", 0))
    return results


def run_optimization(
    baseline_prompt,
    mode="quick",
    progress_cb=None,
    dataset_path=None,
    eval_dir=None,
    threshold=PASS_RATE_THRESHOLD,
    max_iterations=MAX_ITERATIONS,
):
    """执行提示词优化，返回 ``(report_data, optimization_summary)``。

    ``progress_cb(percent, stage, message)`` 可选，用于前端进度条。
    """
    agent_dir = os.path.dirname(os.path.abspath(__file__))
    project_dir = os.path.dirname(agent_dir)

    if not dataset_path:
        dataset_path = os.path.join(project_dir, "dataset", "bad_cases.csv")
    if not eval_dir:
        eval_dir = os.path.join(project_dir, "dataset", "evulations")

    max_workers = int(os.getenv("BAD_CASE_COUNT", "1"))

    def _p(pct, stage, msg):
        if progress_cb:
            progress_cb(int(pct), stage, msg)

    _p(2, "加载数据", "加载 badcase 与评估提示词…")
    df = load_bad_cases(dataset_path)
    if df.empty:
        raise RuntimeError(f"badcase 数据为空或读取失败：{dataset_path}")
    eval_prompts = load_evaluation_prompts(eval_dir)
    if not eval_prompts:
        raise RuntimeError(f"评估提示词加载失败：{eval_dir}")

    _p(6, "基线评估", "用优化前提示词对 badcase 逐条评估…")
    baseline_results = _run_cases(
        df, _process_baseline_case, (baseline_prompt, eval_prompts),
        max_workers, _p, 6, 32, "基线评估",
    )
    baseline_stats = _collect_dim_stats(baseline_results)

    _p(34, "生成优化建议", "综合 badcase 优化建议，生成新提示词…")
    all_sug = "\n".join(r.get("优化建议", "") for r in baseline_results if r.get("优化建议"))
    if not all_sug.strip():
        raise RuntimeError("未生成任何优化建议，无法继续优化。")
    current_prompt = generate_comprehensive_system_prompt(all_sug, baseline_prompt)
    if not current_prompt:
        current_prompt = baseline_prompt

    iterations = []
    accepted_iteration = None

    if mode == "deep":
        iter_pct = (45, 90)
        for i in range(1, max_iterations + 1):
            _p(iter_pct[0] + int((iter_pct[1] - iter_pct[0]) * (i - 1) / max_iterations),
               f"迭代 {i}", f"第 {i} 轮回测（新提示词）…")
            iter_results = _run_cases(
                df, _process_final_case, (current_prompt, eval_prompts),
                max_workers, _p, iter_pct[0], iter_pct[1], f"迭代 {i}",
            )
            iter_stats = _collect_dim_stats(iter_results)
            accepted = _is_accepted(iter_stats, threshold)
            iterations.append({
                "index": i,
                "prompt": current_prompt,
                "results": iter_results,
                "stats": iter_stats,
                "accepted": accepted,
            })
            if accepted:
                accepted_iteration = i
                break
            if i < max_iterations:
                refine_sug = _build_refine_suggestions(iter_results, current_prompt)
                new_prompt = (
                    generate_comprehensive_system_prompt(refine_sug, current_prompt)
                    if refine_sug.strip()
                    else ""
                )
                if new_prompt:
                    current_prompt = new_prompt
    else:
        _p(45, "回测", "用新提示词回测一次…")
        iter_results = _run_cases(
            df, _process_final_case, (current_prompt, eval_prompts),
            max_workers, _p, 45, 80, "回测（新提示词）",
        )
        iter_stats = _collect_dim_stats(iter_results)
        accepted = _is_accepted(iter_stats, threshold)
        iterations.append({
            "index": 1,
            "prompt": current_prompt,
            "results": iter_results,
            "stats": iter_stats,
            "accepted": accepted,
        })
        if accepted:
            accepted_iteration = 1

    final_iteration = None
    if accepted_iteration is not None:
        final_iteration = next((x for x in iterations if x["index"] == accepted_iteration), None)
    elif iterations:
        final_iteration = iterations[-1]

    _p(92, "生成总结", "生成优化点总结…")
    final_stats = final_iteration.get("stats") if final_iteration else baseline_stats
    final_prompt = final_iteration.get("prompt") if final_iteration else current_prompt
    optimization_summary = generate_optimization_summary(
        baseline_prompt, final_prompt, baseline_stats, final_stats
    )

    report_data = {
        "generated_at": datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S"),
        "threshold": threshold,
        "max_iterations": max_iterations,
        "accepted_iteration": accepted_iteration,
        "terminated_reason": "accepted" if accepted_iteration is not None else "max_iterations_reached",
        "baseline": {
            "name": "优化前提示词（基线）",
            "prompt": baseline_prompt,
            "results": baseline_results,
            "stats": baseline_stats,
        },
        "final": final_iteration,
        "iterations": iterations,
    }

    _p(98, "生成报告", "生成汇总 HTML 报告…")
    report_html = build_combined_iterative_report_html(report_data)
    _p(100, "完成", "优化完成")

    return report_data, optimization_summary, report_html


def _build_refine_suggestions(results, current_prompt):
    chunks = []
    for i, r in enumerate(results, 1):
        failed = any(classify_eval_pass_fail(r.get(key)) != "pass" for _, key in FOUR_DIM_FIELDS)
        if not failed:
            continue
        sug = generate_optimization_suggestion(
            r.get("用户输入", ""),
            r.get("优化后的输出", ""),
            r.get("审核意见", ""),
            r.get("正确的回答备注", ""),
            current_prompt,
        )
        if sug:
            chunks.append(f"\n{'=' * 80}\n【迭代失败样本 {i} 的修复建议】\n{'=' * 80}\n{sug}\n")
    return "\n".join(chunks)