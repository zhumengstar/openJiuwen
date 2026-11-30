"""分析结果页 workflow 调试风格 UI 测试。

验证：
1. 前端 bundle 含紧凑流程图 + 折叠明细 + 上传步骤 + 篡改/非篡改 文案
2. getStepDetail / isTampered / withUploadStep 逻辑分支正确
"""
import os
import sys
import json
import re

import pytest

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server"))


WEB_DIR = os.path.join(os.path.dirname(__file__), "..", "web")


def _read_bundle():
    """读取 web/index.html 引用的 js bundle 文本。"""
    index_html = os.path.join(WEB_DIR, "index.html")
    if not os.path.isfile(index_html):
        pytest.skip("web/index.html 不存在")
    with open(index_html, "r", encoding="utf-8") as f:
        html = f.read()
    m = re.search(r'/assets/(index-[A-Za-z0-9_-]+\.js)', html)
    if not m:
        pytest.skip("index.html 未引用 js bundle")
    bundle_path = os.path.join(WEB_DIR, "assets", m.group(1))
    with open(bundle_path, "r", encoding="utf-8") as f:
        return f.read()


# ----------------------- 前端 bundle 标签测试 -----------------------

def test_bundle_has_compact_pipeline_flow_labels():
    """bundle 含紧凑流程图标签（含上传图片 + 串行 5 步 + 并行 3 步）。"""
    bundle = _read_bundle()
    assert "上传图片" in bundle, "bundle 缺 '上传图片' 步骤"
    assert "PaddleOCR 裁剪" in bundle
    assert "一次后置处理" in bundle
    assert "二次后置处理" in bundle
    assert "小模型分析" in bundle
    assert "大模型分析" in bundle
    assert "结果总结" in bundle


def test_bundle_has_collapsible_workflow_ui_markers():
    """bundle 含可折叠执行明细 UI 的关键文案。"""
    bundle = _read_bundle()
    assert "执行明细" in bundle
    assert "点击展开查看每步结果" in bundle
    assert "✓" in bundle
    assert "⏳" in bundle


def test_bundle_has_workflow_step_detail_labels():
    """bundle 含各步骤展开后的字段标签。"""
    bundle = _read_bundle()
    assert "field_mean" in bundle
    assert "field_max" in bundle
    assert "vlm_used" in bundle
    assert "vlm_risk" in bundle
    assert "post_filter" in bundle
    assert "aide_decision" in bundle
    assert "final_business_verdict" in bundle


def test_bundle_uses_chevron_icons():
    """bundle 引入了 lucide-react 的 chevron 图标（折叠按钮）。"""
    bundle = _read_bundle()
    assert "chevron-down" in bundle or "chevron-right" in bundle, \
        "bundle 缺 chevron 图标"


def test_bundle_has_tamper_verdict_chinese_labels():
    """bundle 含篡改/非篡改 文案（综合业务结论 + summary 步骤）。"""
    bundle = _read_bundle()
    assert "篡改" in bundle, "bundle 缺 '篡改' 文案"
    assert "非篡改" in bundle, "bundle 缺 '非篡改' 文案"
    assert "综合业务结论" in bundle, "bundle 缺 '综合业务结论' 标题"


def test_bundle_removed_old_sections():
    """bundle 不再含已删除的区块：大模型双轨制诊断报告 + AIGC/Tamper 引擎 tab。"""
    bundle = _read_bundle()
    assert "大模型双轨制诊断报告" not in bundle, "bundle 仍含已删除的 '大模型双轨制诊断报告'"
    assert "AI 生成检测引擎" not in bundle, "bundle 仍含已删除的 'AI 生成检测引擎' tab"
    assert "传统图像篡改引擎" not in bundle, "bundle 仍含已删除的 '传统图像篡改引擎' tab"


def test_bundle_no_old_judgement_tabs_lock_icon():
    """bundle 不再含旧判定模式只读页签 🔒 图标。"""
    bundle = _read_bundle()
    assert bundle.count("🔒") == 0, "bundle 仍含旧判定模式页签 🔒 图标"


def test_bundle_has_chinese_step_detail_field_labels():
    """bundle 含中文友好的执行明细字段名（取代旧英文标签）。"""
    bundle = _read_bundle()
    assert "字段均值" in bundle, "bundle 缺 '字段均值' 中文标签"
    assert "字段最大值" in bundle
    assert "风险等级" in bundle
    assert "大模型触发" in bundle
    assert "大模型风险" in bundle
    assert "判定解释" in bundle
    assert "后置过滤" in bundle
    assert "AIDE决策" in bundle
    assert "最终决策" in bundle
    assert "最终结论" in bundle
    assert "总耗时" in bundle
    assert "裁剪字段数" in bundle
    assert "原始明细" in bundle
    assert "前5字段概率" in bundle
    assert "篡改结论" in bundle
    assert "AI结论" in bundle
    assert "业务判定" in bundle


def test_bundle_has_history_list_layout_markers():
    """bundle 含检测历史列表形态的列头和分页器文案。"""
    bundle = _read_bundle()
    assert "检测历史" in bundle
    assert "缩略图" in bundle, "bundle 缺 '缩略图' 列头"
    assert "判定模式" in bundle, "bundle 缺 '判定模式' 列头"
    assert "条/页" in bundle, "bundle 缺 '条/页' 分页器文案"
    assert "上一页" in bundle
    assert "下一页" in bundle


def test_bundle_has_renamed_scenario_buttons():
    """bundle 含场景按钮新文案：新建场景 / 删除场景。"""
    bundle = _read_bundle()
    assert "新建场景" in bundle, "bundle 缺 '新建场景' 按钮"
    assert "删除场景" in bundle, "bundle 缺 '删除场景' 按钮"


def test_bundle_removed_old_action_button_emojis():
    """bundle 不再含旧动作按钮 emoji 装饰（✨/🔄/🗑/＋/－/📋）。"""
    bundle = _read_bundle()
    for emoji in ("✨", "🔄", "🗑", "＋", "－", "📋"):
        assert emoji not in bundle, f"bundle 仍含旧 emoji 装饰 {emoji}"


def test_bundle_has_new_action_button_text():
    """bundle 含简化后的纯文本按钮：新建检测/重试/删除此图/全部重试/添加图片。"""
    bundle = _read_bundle()
    assert "新建检测" in bundle
    assert "删除此图" in bundle
    assert "全部重试" in bundle
    assert "添加图片" in bundle, "bundle 缺 '添加图片' 按钮"


def test_bundle_removed_scenario_config_and_llm_icons():
    """bundle 不再含 🎛️ 场景配置 和 🧠 启用大模型综合研判 前的 icon。"""
    bundle = _read_bundle()
    assert "🎛️" not in bundle, "bundle 仍含 🎛️ 场景配置 icon"
    assert "🧠 启用大模型" not in bundle, "bundle 仍含 🧠 启用大模型综合研判 icon"
    assert "场景配置" in bundle
    assert "启用大模型综合研判" in bundle


def test_bundle_has_batch_verdict_format():
    """bundle 含批量任务结论列的 'X篡改 / Y非篡改' 模板字符串。"""
    bundle = _read_bundle()
    assert "篡改 /" in bundle and "非篡改" in bundle, \
        "bundle 缺批量结论 'X篡改 / Y非篡改' 模板"


def test_bundle_has_history_top_tab():
    """bundle 含顶层 '检测历史' 页签，与 '批量取证' 平级。"""
    bundle = _read_bundle()
    assert "检测历史" in bundle, "bundle 缺顶层 '检测历史' 页签"
    assert "批量取证" in bundle, "bundle 缺 '批量取证' 页签"


def test_bundle_has_maas_config_label():
    """bundle 含 'Maas配置' 标签（原 '大模型服务配置' 已改名）。"""
    bundle = _read_bundle()
    assert "Maas配置" in bundle, "bundle 缺 'Maas配置' 标签"
    assert "大模型服务配置" not in bundle, "bundle 仍含旧标签 '大模型服务配置'"


def test_bundle_has_back_to_list_button():
    """bundle 含历史视图 '返回列表' 按钮，用于从分析结果回到历史列表。"""
    bundle = _read_bundle()
    assert "返回列表" in bundle, "bundle 缺 '返回列表' 按钮文案"


# ----------------------- 历史记录 verdict 推断 -----------------------

def _py_history_is_tampered(fbv):
    """Python 镜像 HistoryGrid.tsx 的 isTampered。"""
    if not fbv:
        return False
    if isinstance(fbv, str):
        return fbv in ("fake", "tampered")
    level = fbv.get("risk_level")
    return level in ("high", "medium")


def test_history_is_tampered_fake_string():
    assert _py_history_is_tampered("fake") is True


def test_history_is_tampered_real_string():
    assert _py_history_is_tampered("real") is False


def test_history_is_tampered_object_high():
    assert _py_history_is_tampered({"risk_level": "high"}) is True


def test_history_is_tampered_object_low():
    assert _py_history_is_tampered({"risk_level": "low"}) is False


def test_history_is_tampered_none():
    assert _py_history_is_tampered(None) is False


def _py_history_batch_verdict(group):
    """Python 镜像 HistoryGrid.tsx 批量任务结论列：返回 'X篡改 / Y非篡改'。"""
    tampered = sum(1 for r in group if _py_history_is_tampered(r.get("final_business_verdict")))
    safe = len(group) - tampered
    return f"{tampered}篡改 / {safe}非篡改", tampered


def test_history_batch_verdict_mixed():
    group = [
        {"final_business_verdict": "fake"},
        {"final_business_verdict": "real"},
        {"final_business_verdict": {"risk_level": "high"}},
        {"final_business_verdict": {"risk_level": "low"}},
    ]
    label, tampered = _py_history_batch_verdict(group)
    assert tampered == 2
    assert label == "2篡改 / 2非篡改"


def test_history_batch_verdict_all_safe():
    group = [
        {"final_business_verdict": "real"},
        {"final_business_verdict": {"risk_level": "low"}},
    ]
    label, tampered = _py_history_batch_verdict(group)
    assert tampered == 0
    assert label == "0篡改 / 2非篡改"


def test_history_batch_verdict_all_tampered():
    group = [
        {"final_business_verdict": "fake"},
        {"final_business_verdict": {"risk_level": "high"}},
    ]
    label, tampered = _py_history_batch_verdict(group)
    assert tampered == 2
    assert label == "2篡改 / 0非篡改"


# ----------------------- isTampered 逻辑测试 -----------------------

def _py_is_tampered(fbv):
    """Python 镜像 AnalysisPanel.tsx 的 isTampered。"""
    if not fbv:
        return False
    if isinstance(fbv, str):
        return fbv in ("fake", "tampered")
    level = fbv.get("risk_level")
    return level in ("high", "medium")


def test_is_tampered_serial_fake_string():
    """串行 record: final_business_verdict='fake' → 篡改。"""
    assert _py_is_tampered("fake") is True


def test_is_tampered_serial_real_string():
    """串行 record: final_business_verdict='real' → 非篡改。"""
    assert _py_is_tampered("real") is False


def test_is_tampered_parallel_high():
    """并行 record: risk_level='high' → 篡改。"""
    assert _py_is_tampered({"risk_level": "high"}) is True


def test_is_tampered_parallel_medium():
    """并行 record: risk_level='medium' → 篡改（需复核视为可疑）。"""
    assert _py_is_tampered({"risk_level": "medium"}) is True


def test_is_tampered_parallel_low():
    """并行 record: risk_level='low' → 非篡改。"""
    assert _py_is_tampered({"risk_level": "low"}) is False


def test_is_tampered_none():
    """final_business_verdict=None → 非篡改（兜底）。"""
    assert _py_is_tampered(None) is False
    assert _py_is_tampered("") is False


# ----------------------- withUploadStep 逻辑测试 -----------------------

def test_with_upload_step_prepends_for_loading_state():
    """loading 态：在 pipeline_steps 前补一个 upload 步骤。"""
    # 模拟 fileState: status='analyzing', pipelineSteps=[small_model, summary]
    # 期望: [upload(done), small_model, summary]
    file_state = {"status": "analyzing"}
    steps = [
        {"step_id": "small_model", "label": "小模型分析", "status": "done"},
        {"step_id": "summary", "label": "结果总结", "status": "pending"},
    ]
    result = _py_with_upload_step(file_state, steps)
    assert result[0]["step_id"] == "upload"
    assert result[0]["status"] == "done"  # analyzing → done
    assert len(result) == 3


def test_with_upload_step_running_during_uploading():
    """uploading 态：upload 步骤应为 running。"""
    file_state = {"status": "uploading"}
    steps = []
    result = _py_with_upload_step(file_state, steps)
    assert result[0]["step_id"] == "upload"
    assert result[0]["status"] == "running"


def test_with_upload_step_pending_during_pending():
    """pending 态：upload 步骤应为 pending。"""
    file_state = {"status": "pending"}
    steps = []
    result = _py_with_upload_step(file_state, steps)
    assert result[0]["step_id"] == "upload"
    assert result[0]["status"] == "pending"


def test_with_upload_step_no_duplicate():
    """若 steps 已含 upload 步骤，不重复添加。"""
    file_state = {"status": "completed"}
    steps = [{"step_id": "upload", "label": "上传图片", "status": "done"}]
    result = _py_with_upload_step(file_state, steps)
    assert len(result) == 1


def _py_with_upload_step(file_state, steps):
    """Python 镜像 AnalysisPanel.tsx 的 withUploadStep。"""
    status = file_state.get("status")
    upload_status = (
        "pending" if status == "pending"
        else "running" if status == "uploading"
        else "done"
    )
    upload_step = {"step_id": "upload", "label": "上传图片", "status": upload_status, "elapsed_ms": None}
    if any(s.get("step_id") == "upload" for s in steps):
        return steps
    return [upload_step] + steps


# ----------------------- getStepDetail 逻辑测试 -----------------------

def _py_get_step_detail(step_id, data, mode):
    """Python 镜像 AnalysisPanel.tsx 的 getStepDetail。"""
    if not data:
        return {"summary": "暂无数据", "fields": []}
    results = data.get("results") or []
    judgement = data.get("judgement")
    final_verdict = data.get("final_business_verdict")

    if step_id == "upload":
        filename = data.get("original_filename") or data.get("filename") or "—"
        return {
            "summary": f"图片已上传：{filename}",
            "fields": [
                {"label": "文件名", "value": filename},
                {"label": "场景",
                 "value": data.get("scenario") or data.get("scenario_name") or data.get("scenario_id") or "—"},
            ],
        }
    if step_id == "paddle_ocr":
        aide = next((r for r in results if r.get("detector", "").find("AIDE") >= 0), None)
        crops = len(aide.get("field_details") or []) if aide else 0
        detail = aide.get("detail", "") if aide else ""
        m = re.search(r"crops=(\d+)", detail)
        crops_num = crops or (int(m.group(1)) if m else 0)
        return {
            "summary": f"PaddleOCR 共裁剪出 {crops_num} 个文字字段",
            "fields": [
                {"label": "裁剪字段数", "value": str(crops_num)},
                {"label": "原始明细", "value": detail or "—"},
            ],
        }
    if step_id == "small_model":
        if mode == "serial":
            aide = next((r for r in results if r.get("detector", "").find("AIDE") >= 0), None)
            field_mean = aide.get("field_mean") if aide else None
            field_max = aide.get("field_max") if aide else None
            decision = (aide.get("decision") or aide.get("verdict") or "—") if aide else "—"
            return {
                "summary": f"AIDE 字段级检测：均值 {field_mean*100:.1f}%、最大值 {field_max*100:.1f}%、决策 {decision}",
                "fields": [
                    {"label": "检测器", "value": aide.get("detector", "AIDE") if aide else "AIDE"},
                    {"label": "field_mean", "value": f"{field_mean:.4f}" if field_mean is not None else "—"},
                    {"label": "field_max", "value": f"{field_max:.4f}" if field_max is not None else "—"},
                    {"label": "决策", "value": decision},
                ],
            }
        lines = []
        for r in results:
            if r.get("status") in ("bypassed", "error", "not_ready"):
                lines.append(f"{r.get('detector')}: {r.get('status')}")
            else:
                lines.append(f"{r.get('detector')}: prob_fake={r.get('prob_fake', 0)*100:.1f}%, "
                             f"verdict={r.get('verdict')}")
        return {
            "summary": f"{len(results)} 个检测器并行执行",
            "fields": [{"label": f"#{i+1}", "value": line} for i, line in enumerate(lines)],
        }
    if step_id in ("vlm_first", "llm_judge"):
        if not judgement:
            return {
                "summary": "未触发大模型" if data.get("vlm_used") is False else "大模型未返回结构化结论",
                "fields": [
                    {"label": "vlm_used", "value": str(data.get("vlm_used", False))},
                    {"label": "vlm_risk", "value": data.get("vlm_risk") or "—"},
                ],
            }
        return {
            "summary": f"大模型判定：{judgement.get('risk_level', 'unknown')}",
            "fields": [
                {"label": "risk_level", "value": judgement.get("risk_level") or "—"},
                {"label": "vlm_used", "value": str(data.get("vlm_used", False))},
                {"label": "vlm_risk", "value": data.get("vlm_risk") or "—"},
                {"label": "explanation", "value": judgement.get("explanation") or "—"},
            ],
        }
    if step_id == "post_filter":
        return {
            "summary": f"后置过滤：{data.get('post_filter', 'n/a')}",
            "fields": [
                {"label": "post_filter", "value": data.get("post_filter") or "n/a"},
                {"label": "aide_decision", "value": data.get("aide_decision") or "—"},
                {"label": "field_mean",
                 "value": f"{data['field_mean']:.4f}" if data.get("field_mean") is not None else "—"},
                {"label": "field_max",
                 "value": f"{data['field_max']:.4f}" if data.get("field_max") is not None else "—"},
                {"label": "最终决策", "value": "篡改" if _py_is_tampered(data.get("final_business_verdict")) else "非篡改"},
            ],
        }
    if step_id == "summary":
        verdict_label = "篡改" if _py_is_tampered(final_verdict) else "非篡改"
        return {
            "summary": f"业务结论：{verdict_label}",
            "fields": [
                {"label": "最终结论", "value": verdict_label},
                {"label": "final_business_verdict",
                 "value": final_verdict if isinstance(final_verdict, str)
                 else (final_verdict.get("risk_level") if final_verdict else "—")},
                {"label": "elapsed_ms", "value": f"{data.get('elapsed_ms', 0)} ms"},
            ],
        }
    return {"summary": "未知步骤", "fields": []}


def test_get_step_detail_upload():
    """upload 步骤：返回文件名 + 场景。"""
    data = {"original_filename": "test.jpg", "scenario_name": "足球票_最佳实践"}
    detail = _py_get_step_detail("upload", data, "serial")
    assert "test.jpg" in detail["summary"]
    fields_dict = {f["label"]: f["value"] for f in detail["fields"]}
    assert fields_dict["文件名"] == "test.jpg"
    assert fields_dict["场景"] == "足球票_最佳实践"


def test_get_step_detail_paddle_ocr_with_crops():
    """paddle_ocr 步骤：从 AIDE 结果提取裁剪字段数。"""
    data = {
        "results": [{
            "detector": "AIDE (Field-Crop)",
            "detail": "field_mean=0.599, field_max=0.955, crops=20, decision=gray_zone",
            "field_details": [{"crop_idx": i, "prob": 0.5} for i in range(20)],
        }],
    }
    detail = _py_get_step_detail("paddle_ocr", data, "serial")
    assert "20" in detail["summary"]


def test_get_step_detail_paddle_ocr_no_crops():
    """paddle_ocr 步骤：crops=0 时正确显示 0。"""
    data = {
        "results": [{
            "detector": "AIDE (Field-Crop)",
            "detail": "field_mean=0.006, field_max=0.006, crops=0, decision=real",
            "field_details": [],
        }],
    }
    detail = _py_get_step_detail("paddle_ocr", data, "serial")
    assert "0" in detail["summary"]


def test_get_step_detail_small_model_serial():
    """small_model 串行模式：从 AIDE 提取 field_mean/max/decision。"""
    data = {
        "results": [{
            "detector": "AIDE (Field-Crop)",
            "field_mean": 0.5989,
            "field_max": 0.9547,
            "decision": "gray_zone",
            "verdict": "uncertain",
        }],
    }
    detail = _py_get_step_detail("small_model", data, "serial")
    assert "59.9%" in detail["summary"]
    assert "gray_zone" in detail["summary"]


def test_get_step_detail_small_model_parallel():
    """small_model 并行模式：列出所有检测器结果。"""
    data = {
        "results": [
            {"detector": "UniversalFakeDetect", "status": "bypassed", "error": "权重为 0"},
            {"detector": "AIDE", "status": "ok", "prob_fake": 0.1234, "verdict": "real"},
        ],
    }
    detail = _py_get_step_detail("small_model", data, "parallel")
    assert "2 个检测器" in detail["summary"]


def test_get_step_detail_vlm_first_with_judgement():
    """vlm_first 步骤：有 judgement 时返回 risk_level + explanation。"""
    data = {
        "judgement": {"risk_level": "high", "explanation": "赛区字段存在不一致"},
        "vlm_used": True,
        "vlm_risk": "high",
    }
    detail = _py_get_step_detail("vlm_first", data, "serial")
    assert "high" in detail["summary"]


def test_get_step_detail_vlm_first_skipped():
    """vlm_first 步骤：vlm_used=False 时显示跳过。"""
    data = {"vlm_used": False, "vlm_risk": "unknown"}
    detail = _py_get_step_detail("vlm_first", data, "serial")
    assert "未触发" in detail["summary"]


def test_get_step_detail_post_filter_kept():
    """post_filter 步骤：kept 状态。"""
    data = {
        "post_filter": "kept",
        "aide_decision": "gray_zone",
        "field_mean": 0.5989,
        "field_max": 0.9547,
        "final_business_verdict": "fake",
    }
    detail = _py_get_step_detail("post_filter", data, "serial")
    assert "kept" in detail["summary"]
    fields_dict = {f["label"]: f["value"] for f in detail["fields"]}
    assert fields_dict["最终决策"] == "篡改"


def test_get_step_detail_summary_serial_fake_string():
    """summary 步骤：serial 模式 final_business_verdict='fake' → 业务结论：篡改。"""
    data = {
        "final_business_verdict": "fake",
        "elapsed_ms": 19744,
    }
    detail = _py_get_step_detail("summary", data, "serial")
    assert "业务结论：篡改" in detail["summary"]
    fields_dict = {f["label"]: f["value"] for f in detail["fields"]}
    assert fields_dict["最终结论"] == "篡改"


def test_get_step_detail_summary_serial_real_string():
    """summary 步骤：serial 模式 final_business_verdict='real' → 业务结论：非篡改。"""
    data = {
        "final_business_verdict": "real",
        "elapsed_ms": 19744,
    }
    detail = _py_get_step_detail("summary", data, "serial")
    assert "业务结论：非篡改" in detail["summary"]


def test_get_step_detail_summary_parallel_high():
    """summary 步骤：parallel 模式 risk_level=high → 业务结论：篡改。"""
    data = {
        "final_business_verdict": {"risk_level": "high", "summary": "发现篡改"},
        "elapsed_ms": 34937,
    }
    detail = _py_get_step_detail("summary", data, "parallel")
    assert "业务结论：篡改" in detail["summary"]


def test_get_step_detail_summary_parallel_low():
    """summary 步骤：parallel 模式 risk_level=low → 业务结论：非篡改。"""
    data = {
        "final_business_verdict": {"risk_level": "low", "summary": "未发现伪造"},
        "elapsed_ms": 34937,
    }
    detail = _py_get_step_detail("summary", data, "parallel")
    assert "业务结论：非篡改" in detail["summary"]


def test_get_step_detail_no_data():
    """空 data 返回 '暂无数据'。"""
    detail = _py_get_step_detail("paddle_ocr", None, "serial")
    assert detail["summary"] == "暂无数据"
    assert detail["fields"] == []
