"""MultiFake — Flask API 后端"""
import os
# 设置线程数，防止 PyTorch 和 PaddlePaddle 之间的 OpenMP 冲突导致 Segmentation fault
os.environ["OMP_NUM_THREADS"] = "1"
os.environ["MKL_NUM_THREADS"] = "1"
os.environ["OPENBLAS_NUM_THREADS"] = "1"

import json
import logging
import time
import uuid
import traceback
from datetime import datetime, timezone
from flask import Flask, request, jsonify, send_from_directory, send_file
from werkzeug.utils import secure_filename

from adapters.mvss_adapter import MVSSAdapter
from adapters.doctamper_adapter import DocTamperAdapter
from config_manager import ConfigManager, SCENARIO_OVERRIDABLE_KEYS
from eval_dataset_manager import EvalDatasetManager
from judgement.llm_judge import LLMJudge
from verification.ocr_extractor import OCRExtractor
from verification.official_api_gateway import OfficialAPIGateway
# 双轨判定纯逻辑抽取到独立模块，便于在无 Flask / 检测器依赖下单独做单元测试
from verdicts import (
    _safe_float,
    build_ai_verdict,
    build_tamper_verdict,
    build_final_business_verdict,
    apply_llm_verdict_strategy,
)

# 导入所有检测器适配器
from adapters import BaseDetector, CNNDetectionAdapter, UniversalFakeDetectAdapter, HuggingFaceAdapter, AIDEAdapter

# 项目根目录
ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UPLOAD_DIR = os.path.join(ROOT_DIR, 'uploads')
RESULTS_DIR = os.path.join(ROOT_DIR, 'results')
DATASETS_DIR = os.path.join(ROOT_DIR, 'datasets')

os.makedirs(UPLOAD_DIR, exist_ok=True)
os.makedirs(RESULTS_DIR, exist_ok=True)
os.makedirs(DATASETS_DIR, exist_ok=True)

app = Flask(__name__, static_folder=os.path.join(ROOT_DIR, 'web'))
app.config['UPLOAD_FOLDER'] = UPLOAD_DIR
config_manager = ConfigManager()
dataset_manager = EvalDatasetManager(DATASETS_DIR)

# 根据配置设置日志级别
log_level = config_manager.settings.get('log_level', 'INFO').upper()
log_file = os.path.join(ROOT_DIR, 'logs', 'app.log')
os.makedirs(os.path.dirname(log_file), exist_ok=True)

# 配置同时输出到文件和控制台
logging.basicConfig(
    level=getattr(logging, log_level, logging.INFO),
    format='%(asctime)s - %(name)s - %(levelname)s - %(message)s',
    handlers=[
        logging.FileHandler(log_file, encoding='utf-8'),
        logging.StreamHandler()
    ]
)
logger = logging.getLogger(__name__)
# 模块级别名：检测器注册、EXIF 上传处理等非 serial 路径的历史代码统一用 _log 记录
_log = logger
logger.info(f"日志已配置: 级别={log_level}, 文件={log_file}")

# ── 全局状态 ──
detectors = {}
HISTORY_CACHE_LIMIT = 200  # 内存历史缓存上限（启动时加载 + 新增/删除时维护）
history = []  # 检测历史记录
progress_store = {}  # 任务进度记录


IMAGE_EXTENSIONS = ('.png', '.jpg', '.jpeg', '.webp', '.bmp')


def parse_bool(value, default=False):
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return bool(value)





def get_scenario_name(scenario_id):
    return next(
        (s['name'] for s in config_manager.routing_strategies.get('scenarios', []) if s['id'] == scenario_id),
        scenario_id
    )


# 流程图步骤定义：与前端 AnalysisPanel 渲染的 label 严格一致
PIPELINE_STEPS = {
    "parallel": [
        ("small_model", "小模型分析"),
        ("llm_judge", "大模型分析"),
        ("summary", "结果总结"),
    ],
    "serial": [
        ("paddle_ocr", "PaddleOCR 裁剪"),
        ("small_model", "小模型分析"),
        ("vlm_first", "一次后置处理（大模型）"),
        ("post_filter", "二次后置处理（策略）"),
        ("summary", "结果总结"),
    ],
}


def _init_pipeline(task_id, mode):
    """初始化 progress_store 中流程图状态。mode: 'parallel' | 'serial'"""
    if not task_id:
        return
    steps = [
        {"step_id": sid, "label": lbl, "status": "pending", "elapsed_ms": None}
        for sid, lbl in PIPELINE_STEPS.get(mode, [])
    ]
    progress_store[task_id] = {
        "current": 0,
        "total": len(steps),
        "message": "开始分析...",
        "judgement_mode": mode,
        "pipeline_steps": steps,
    }


def _pipeline_step(task_id, step_id, status, elapsed_ms=None):
    """更新某一步状态。status: 'running' | 'done' | 'skipped'"""
    if not task_id:
        return
    entry = progress_store.get(task_id)
    if not entry:
        return
    steps = entry.get("pipeline_steps", [])
    mode = entry.get("judgement_mode", "parallel")
    for s in steps:
        if s["step_id"] == step_id:
            s["status"] = status
            if elapsed_ms is not None:
                s["elapsed_ms"] = elapsed_ms
            if status == "running":
                entry["message"] = f"{s['label']}中..."
            elif status == "done":
                entry["message"] = f"{s['label']}完成"
            elif status == "skipped":
                entry["message"] = f"{s['label']}已跳过"
            idx = next((i for i, (sid, _) in enumerate(PIPELINE_STEPS.get(mode, [])) if sid == step_id), 0)
            entry["current"] = idx + (1 if status == "done" else 0)
            break


def _analyze_serial(image_path, original_filename, scenario_id, scenario_name,
                    effective_settings, weights, enable_llm_judgement,
                    task_id, file_id, t_start_total):
    """方案5 串行级联流程：PaddleOCR 字段裁剪 → AIDE mean/max → 三区间分流 → VLM 灰区回捞 → 二次后置过滤。

    复用全局 detectors 字典中已加载的 AIDEAdapter（通过 detect_crops 方法）。
    所有阈值从 effective_settings 读取，可在场景配置中覆盖。
    """
    import logging as _lg
    _log = _lg.getLogger("analyze_serial")
    from adapters.paddle_ocr_crop import crop_image_fields, cleanup_crops

    # ---- 步骤 1：PaddleOCR 字段裁剪 ----
    _init_pipeline(task_id, "serial")
    _pipeline_step(task_id, "paddle_ocr", "running")
    yield {"type": "start_detector", "detector": "PaddleOCR 字段裁剪", "step": 1, "total": 5}

    crops_enabled = effective_settings.get('paddleocr_crop_enabled', True)
    crops = []
    t0 = time.time()
    if crops_enabled:
        try:
            crops = crop_image_fields(image_path)
            _log.info(f"[serial] PaddleOCR 裁剪出 {len(crops)} 个字段")
        except Exception as e:
            _log.warning(f"[serial] PaddleOCR 裁剪失败: {e}")
            crops = []
    _pipeline_step(task_id, "paddle_ocr", "done", elapsed_ms=int((time.time() - t0) * 1000))

    # ---- 步骤 2：AIDE 字段级 mean/max ----
    _pipeline_step(task_id, "small_model", "running")
    t0 = time.time()
    yield {"type": "start_detector", "detector": "AIDE (Field-Crop)", "step": 2, "total": 5}

    aide_info = detectors.get("AIDE")
    field_mean = 0.0
    field_max = 0.0
    field_details = []
    aide_decision = "gray_zone"

    # 选阈值：优先 serial_thresholds["aide"]，回退 serial_thresholds["all"]
    serial_th = effective_settings.get('serial_thresholds') or {}
    th_aide = serial_th.get('aide') or serial_th.get('all') or {"fake": 0.60, "real": 0.30}
    fake_th = float(th_aide.get('fake', 0.60))
    real_th = float(th_aide.get('real', 0.30))

    if aide_info and aide_info["ready"] and crops:
        try:
            stats = aide_info["adapter"].detect_crops(
                image_path, [c["crop_path"] for c in crops]
            )
            field_details = stats.get("field_details", [])
            # 把 PaddleOCR 的 text 合并进 field_details，供 scope_rules 过滤使用
            for fd in field_details:
                idx = fd.get("crop_idx")
                if idx is not None and 0 <= idx < len(crops):
                    fd["text"] = crops[idx].get("text", "")
            # 检测范围配置：对 AIDE 字段过滤生效时，剔除广告/赞助商/温馨提示等非关键字段
            if effective_settings.get('scope_rules_apply_to_aide', True):
                from scope_rules import compute_target_stats
                t_mean, t_max, t_count, total_count = compute_target_stats(field_details)
                field_mean = float(t_mean)
                field_max = float(t_max)
                _log.info(f"[serial] AIDE 字段过滤: {t_count}/{total_count} 个目标字段参与统计, "
                          f"mean={field_mean:.3f}, max={field_max:.3f}")
            else:
                field_mean = float(stats.get("mean", 0.0))
                field_max = float(stats.get("max", 0.0))
        except Exception as e:
            _log.error(f"[serial] AIDE detect_crops 失败: {e}")
    elif aide_info and aide_info["ready"]:
        # 无 crop 但 AIDE 可用 → 退化为整图 AIDE
        try:
            r = aide_info["adapter"].detect(image_path)
            field_mean = field_max = float(r.prob_fake or 0.0)
        except Exception as e:
            _log.error(f"[serial] AIDE 整图检测失败: {e}")
    else:
        _log.warning("[serial] AIDE 未就绪，mean/max=0")
    _pipeline_step(task_id, "small_model", "done", elapsed_ms=int((time.time() - t0) * 1000))

    # ---- 步骤 3：三区间分流 ----
    if field_mean >= fake_th:
        aide_decision = "fake"
    elif field_mean < real_th:
        aide_decision = "real"
    else:
        aide_decision = "gray_zone"
    _log.info(f"[serial] AIDE mean={field_mean:.3f} max={field_max:.3f} decision={aide_decision} "
              f"(fake_th={fake_th}, real_th={real_th})")

    # ---- 步骤 4：灰区送 VLM（一次后置处理 / 大模型） ----
    judgement = None
    vlm_risk = "unknown"
    vlm_used = False
    if aide_decision == "gray_zone" and enable_llm_judgement and effective_settings.get('llm_api_key'):
        vlm_used = True
        _pipeline_step(task_id, "vlm_first", "running")
        t0 = time.time()
        yield {"type": "start_detector", "detector": "VLM 灰区回捞", "step": 3, "total": 5}
        try:
            judge = LLMJudge(effective_settings)
            scope_rules = ""
            if effective_settings.get('merge_scope_rules_into_prompt', True):
                # 优先读 scope_rules（新字段），回退 vlm_scope_rules（兼容旧配置）
                raw_scope = (effective_settings.get('scope_rules', '')
                             or effective_settings.get('vlm_scope_rules', '') or '')
                scope_rules = LLMJudge.render_scope_rules(raw_scope, scenario_name)
            judgement = judge.evaluate(
                results=[], ai_score=field_mean, tamper_score=0.0,
                scenario=scenario_name, scope_rules=scope_rules,
                image_path=image_path,
            )
            vlm_risk = judgement.get('risk_level', 'unknown') if judgement else 'unknown'
            _log.info(f"[serial] VLM 风险等级: {vlm_risk}")
        except RuntimeError as e:
            _log.error(f"[serial] VLM 调用失败: {e}")
            vlm_risk = "unknown"
        _pipeline_step(task_id, "vlm_first", "done", elapsed_ms=int((time.time() - t0) * 1000))
    else:
        _pipeline_step(task_id, "vlm_first", "skipped")

    # ---- 步骤 5：二次后置过滤（策略） ----
    _pipeline_step(task_id, "post_filter", "running")
    t0 = time.time()
    post_filter = "n/a"
    final_business_verdict = "real"

    if aide_decision == "fake":
        final_business_verdict = "fake"
    elif aide_decision == "real":
        final_business_verdict = "real"
    else:
        # 灰区
        if vlm_risk in ("high", "medium"):
            if effective_settings.get('post_filter_enabled', True):
                pm = float(effective_settings.get('post_filter_mean_threshold', 0.50))
                px = float(effective_settings.get('post_filter_max_threshold', 0.80))
                if field_mean < pm and field_max < px:
                    final_business_verdict = "real"
                    post_filter = "killed"
                else:
                    final_business_verdict = "fake"
                    post_filter = "kept"
            else:
                final_business_verdict = "fake"
                post_filter = "kept"
        else:
            # VLM 判 low 或 unknown → real
            final_business_verdict = "real"
            post_filter = "n/a"
    _pipeline_step(task_id, "post_filter", "done", elapsed_ms=int((time.time() - t0) * 1000))

    _log.info(f"[serial] 最终判定: {final_business_verdict} (post_filter={post_filter})")

    # ---- 清理 crop 临时文件 ----
    try:
        cleanup_crops(crops)
    except Exception as exc:
        _log.warning("清理 crop 临时文件失败: %s", exc)

    # ---- 构造 results / verdicts / record ----
    elapsed_total = time.time() - t_start_total
    # AIDE 字段级结果
    aide_field_result = {
        "detector": "AIDE (Field-Crop)",
        "dimension": "tampered",
        "status": "ok",
        "prob_fake": field_mean,
        "weight": 1.0,
        "verdict": "fake" if field_mean >= fake_th else ("real" if field_mean < real_th else "uncertain"),
        "detail": f"field_mean={field_mean:.3f}, field_max={field_max:.3f}, "
                  f"crops={len(crops)}, decision={aide_decision}",
        "field_mean": field_mean,
        "field_max": field_max,
        "field_details": field_details,
        "decision": aide_decision,
        "vlm_used": vlm_used,
        "vlm_risk": vlm_risk,
        "post_filter": post_filter,
    }
    results = [aide_field_result]

    # 构造 tamper_verdict / ai_verdict（简化版）
    tamper_verdict = {
        "tamper_score": field_mean,
        "verdict": final_business_verdict,
        "evidence": [],
        "source": "serial_aide_field_crop",
    }
    ai_verdict = {
        "ai_score": 0.0,
        "verdict": "real",
        "evidence": [],
    }
    final_record = {
        "id": file_id,
        "original_filename": original_filename,
        "scenario_id": scenario_id,
        "scenario_name": scenario_name,
        "judgement_mode": "serial",
        "results": results,
        "ai_verdict": ai_verdict,
        "tamper_verdict": tamper_verdict,
        "final_business_verdict": final_business_verdict,
        "confidence_score": field_mean,
        "judgement": judgement,
        "vlm_used": vlm_used,
        "vlm_risk": vlm_risk,
        "post_filter": post_filter,
        "field_mean": field_mean,
        "field_max": field_max,
        "aide_decision": aide_decision,
        "elapsed_ms": int(elapsed_total * 1000),
        "timestamp": time.strftime("%Y-%m-%d %H:%M:%S"),
    }

    if task_id:
        _pipeline_step(task_id, "summary", "done", elapsed_ms=int((time.time() - t_start_total) * 1000))

    yield {"type": "complete", "record": final_record}
    return


def analyze_image_stream(
    image_path,
    original_filename,
    scenario_id,
    image_url=None,
    enable_official_verify=False,
    enable_llm_judgement=True,
    task_id=None,
    record_id=None,
):
    """Generator that yields progress events and finally the complete record."""
    t_start_total = time.time()
    file_id = record_id or str(uuid.uuid4())[:8]

    weights = config_manager.get_strategy_weights(scenario_id)
    scenario_name = get_scenario_name(scenario_id)
    # 解析当前场景的有效配置（inherit 模式 → 主设置；custom 模式 → 主设置被场景配置覆盖）
    effective_settings = config_manager.get_effective_settings(scenario_id)

    # 方案2 串行判定（方案5 级联流程）：PaddleOCR 字段裁剪 → AIDE 字段级 mean/max → 三区间分流 → VLM 灰区回捞 → 二次后置过滤
    if effective_settings.get('judgement_mode') == 'serial':
        yield from _analyze_serial(
            image_path, original_filename, scenario_id, scenario_name,
            effective_settings, weights, enable_llm_judgement,
            task_id, file_id, t_start_total,
        )
        return

    ai_ensemble_score = 0.0
    ai_total_weight = 0.0
    tamper_ensemble_score = 0.0
    tamper_total_weight = 0.0

    enabled_detectors = effective_settings.get('enabled_detectors')

    active_detectors = _select_active_detectors(detectors, weights, enabled_detectors)
    total_steps = len(active_detectors) + 1
    current_step_idx = 0

    _init_pipeline(task_id, "parallel")
    _pipeline_step(task_id, "small_model", "running")
    t_small_start = time.time()

    results = []
    for name, info in detectors.items():
        if not info["ready"]:
            continue

        weight = weights.get(name, 0.0)
        if weight <= 0:
            results.append({
                "detector": name,
                "status": "bypassed",
                "error": "因场景路由策略权重为 0 被旁路",
                "weight": weight,
                "dimension": info.get("dimension", "ai_generated")
            })
            continue

        if enabled_detectors is not None and name not in enabled_detectors:
            results.append({
                "detector": name,
                "status": "bypassed",
                "error": "用户在全局设置中手动禁用",
                "weight": weight,
                "dimension": info.get("dimension", "ai_generated")
            })
            continue

        if task_id:
            current_step_idx += 1
            entry = progress_store.get(task_id)
            if entry is not None:
                entry["current"] = current_step_idx
                entry["total"] = total_steps
                entry["message"] = f"正在运行: {name}..."

        yield {"type": "start_detector", "detector": name, "timestamp": time.time() * 1000}

        try:
            t0 = time.time()
            result = info["adapter"].detect(image_path)
            elapsed = time.time() - t0

            if (result.prob_fake is not None
                    and not isinstance(result.prob_fake, str)
                    and str(result.prob_fake).lower() != 'nan'):
                if result.dimension == "tampered":
                    tamper_ensemble_score += result.prob_fake * weight
                    tamper_total_weight += weight
                else:
                    ai_ensemble_score += result.prob_fake * weight
                    ai_total_weight += weight

            res_obj = {
                "detector": result.detector_name,
                "status": "ok",
                "prob_fake": result.prob_fake,
                "verdict": result.verdict,
                "detail": result.detail,
                "dimension": result.dimension,
                "heatmap_url": getattr(result, 'heatmap_url', None),
                "tampered_bboxes": getattr(result, 'tampered_bboxes', None),
                "region_evidence": getattr(result, 'region_evidence', {}) or {},
                "elapsed_ms": round(elapsed * 1000),
                "weight": weight
            }
            results.append(res_obj)
            yield {"type": "end_detector", "detector": name, "result": res_obj, "timestamp": time.time() * 1000}

        except Exception as e:
            traceback.print_exc()
            err_obj = {
                "detector": name,
                "status": "error",
                "error": str(e),
                "weight": weight,
                "dimension": info.get("dimension", "ai_generated")
            }
            results.append(err_obj)
            yield {"type": "end_detector", "detector": name, "result": err_obj, "timestamp": time.time() * 1000}
            
        finally:
            import gc
            import ctypes
            gc.collect()
            try:
                libc = ctypes.CDLL("libc.so.6")
                libc.malloc_trim(0)
            except Exception as exc:
                _log.debug("malloc_trim 不可用（非 Linux/glibc 环境）: %s", exc)

    final_ai_score = (ai_ensemble_score / ai_total_weight) if ai_total_weight > 0 else 0
    final_tamper_score = (tamper_ensemble_score / tamper_total_weight) if tamper_total_weight > 0 else 0
    ai_verdict = build_ai_verdict(results, final_ai_score, effective_settings)
    tamper_verdict = build_tamper_verdict(results, final_tamper_score, effective_settings)
    final_business_verdict = build_final_business_verdict(ai_verdict, tamper_verdict)
    _pipeline_step(task_id, "small_model", "done", elapsed_ms=int((time.time() - t_small_start) * 1000))

    if task_id:
        current_step_idx += 1
        entry = progress_store.get(task_id)
        if entry is not None:
            entry["current"] = current_step_idx
            entry["total"] = total_steps
            entry["message"] = "分析完成，正在生成研判结论..."

    judgement = None
    if enable_llm_judgement and effective_settings.get('llm_api_key'):
        _pipeline_step(task_id, "llm_judge", "running")
        yield {"type": "start_detector", "detector": "AI 综合研判", "timestamp": time.time() * 1000}
        t0_llm = time.time()
        judge = LLMJudge(effective_settings)

        ocr_layout = []
        ocr_result = next((r for r in results if r["detector"] == "OCR+Laplacian (Semantic Text)"), None)
        if ocr_result and "region_evidence" in ocr_result:
            ocr_layout = ocr_result["region_evidence"].get("ocr_layout", [])

        try:
            # 检测范围配置：对 VLM 提示词生效时，把规则文本插入 {vlm_scope_rules} 占位符
            scope_rules = ""
            if effective_settings.get('merge_scope_rules_into_prompt', True):
                raw_scope = (effective_settings.get('scope_rules', '')
                             or effective_settings.get('vlm_scope_rules', '') or '')
                scope_rules = LLMJudge.render_scope_rules(raw_scope, scenario_name)
            judgement = judge.evaluate(
                results, final_ai_score, final_tamper_score, scenario_name,
                tamper_verdict=tamper_verdict, ocr_layout=ocr_layout,
                image_path=image_path, scope_rules=scope_rules,
            )
            llm_error = None
        except RuntimeError as e:
            logger.error(f"[LLM] 大模型研判已终止: {e}")
            llm_error = str(e)
            judgement = {"risk_level": "unknown", "explanation": f"大模型研判已终止（超时重试耗尽）: {e}"}
        elapsed_llm = round((time.time() - t0_llm) * 1000)
        _pipeline_step(task_id, "llm_judge", "done", elapsed_ms=elapsed_llm)
        # 按判定策略用大模型结论调整综合业务结论（LLM 失败时 judgement 为 unknown，不会影响综合结论）
        _strategy = effective_settings.get('verdict_strategy', 'strict')
        apply_llm_verdict_strategy(final_business_verdict, judgement, _strategy)
        # 构造汇总结果记录，使其包含完整的判定信息
        llm_res_obj = {
            "detector": "AI 综合研判",
            "status": "error" if llm_error else "ok",
            "prob_fake": ai_verdict["confidence_score"],
            "verdict": ("fake" if ai_verdict["verdict"] == "ai_suspected"
                        else "real" if ai_verdict["verdict"] == "human_likely"
                        else "uncertain"),
            "dimension": "ai_generated",
            "weight": "Ensemble",
            "detail": f"LLM 研判失败: {llm_error}" if llm_error else ai_verdict["reason"],
            "elapsed_ms": elapsed_llm
        }
        results.append(llm_res_obj)
        yield {"type": "end_detector", "detector": "AI 综合研判", "result": llm_res_obj, "timestamp": time.time() * 1000}
    else:
        _pipeline_step(task_id, "llm_judge", "skipped")

    verification_result = None
    if enable_official_verify and "发票" in scenario_name:
        yield {"type": "start_detector", "detector": "官方接口核验", "timestamp": time.time() * 1000}
        t0_verify = time.time()
        if effective_settings.get('llm_api_key'):
            extractor = OCRExtractor(
                api_key=effective_settings.get('llm_api_key'),
                base_url=effective_settings.get('llm_base_url'),
                model=effective_settings.get('llm_model')
            )
            gateway = OfficialAPIGateway()
            ticket_info = extractor.extract_ticket_info(image_path)
            verification_result = gateway.verify(ticket_info)
        else:
            verification_result = {"status": "skipped", "message": "OCR 提取需要配置大模型 API Key", "details": {}}
        elapsed_verify = round((time.time() - t0_verify) * 1000)
        verify_res_obj = {
            "detector": "官方接口核验",
            "status": "ok",
            "elapsed_ms": elapsed_verify
        }
        results.append(verify_res_obj)
        yield {"type": "end_detector", "detector": "官方接口核验", "result": verify_res_obj, "timestamp": time.time() * 1000}

    record = {
        "id": file_id,
        "filename": original_filename,
        "image_url": image_url,
        "source_path": image_path,
        "scenario": scenario_name,
        "judgement_mode": "parallel",
        "timestamp": time.time() * 1000,
        "elapsed_ms": round((time.time() - t_start_total) * 1000),
        "ai_ensemble_score": round(final_ai_score * 100, 1),
        "tamper_ensemble_score": round(final_tamper_score * 100, 1),
        "ai_verdict": ai_verdict,
        "tamper_verdict": tamper_verdict,
        "field_evidence": [],
        "final_business_verdict": final_business_verdict,
        "results": results,
        "judgement": judgement,
        "verification": verification_result
    }
    _pipeline_step(task_id, "summary", "done", elapsed_ms=int((time.time() - t_start_total) * 1000))
    yield {"type": "complete", "record": record}


def analyze_image_path(
    image_path,
    original_filename,
    scenario_id,
    image_url=None,
    enable_official_verify=False,
    enable_llm_judgement=True,
    task_id=None,
    record_id=None,
):
    """Run configured detectors synchronously and return the API record."""
    final_record = None
    for chunk in analyze_image_stream(
        image_path, original_filename, scenario_id, image_url, 
        enable_official_verify, enable_llm_judgement, task_id, record_id
    ):
        if chunk.get("type") == "complete":
            final_record = chunk.get("record")
    return final_record


def load_dataset_cases(dataset_dir):
    dataset_json_path = os.path.join(dataset_dir, 'dataset.json')
    manifest_path = os.path.join(dataset_dir, 'manifest.json')

    if os.path.exists(manifest_path):
        with open(manifest_path, 'r', encoding='utf-8') as f:
            data = json.load(f)
    elif os.path.exists(dataset_json_path):
        with open(dataset_json_path, 'r', encoding='utf-8') as f:
            data = json.load(f)
    else:
        data = []
        for root, dirs, files in os.walk(dataset_dir):
            for file in files:
                if file.lower().endswith(IMAGE_EXTENSIONS):
                    label = 1 if '1_fake' in root else 0
                    data.append({
                        "id": os.path.splitext(file)[0],
                        "path": os.path.join(root, file),
                        "is_ai_generated": bool(label),
                        "is_tampered": bool(label),
                    })

    cases = data.get("cases", data) if isinstance(data, dict) else data
    if not cases:
        raise ValueError("数据集中未找到任何图片。")
    return cases


def resolve_dataset_path(dataset_dir, item_path):
    if os.path.isabs(item_path):
        return item_path
    return os.path.normpath(os.path.join(dataset_dir, item_path))


def _select_active_detectors(detector_map, weights, enabled_detectors):
    """筛选本次实际需要运行的检测器：已就绪、权重>0、未被场景禁用。

    原先用多条件列表推导式表达（CodeCheck G.EXP.04 认为逻辑过复杂），改为普通循环。
    """
    active = []
    for name, info in detector_map.items():
        if not info["ready"]:
            continue
        if weights.get(name, 0.0) <= 0:
            continue
        if enabled_detectors is not None and name not in enabled_detectors:
            continue
        active.append(name)
    return active


def capture_baseline(dataset_dir, scenario_id, baseline_name=None):
    if not dataset_dir or not os.path.isdir(dataset_dir):
        raise ValueError("无效的数据集目录")

    cases = load_dataset_cases(dataset_dir)
    timestamp = datetime.now(timezone.utc).astimezone().strftime('%Y%m%d_%H%M%S')
    safe_name = secure_filename(baseline_name or f"baseline_{timestamp}").replace(".", "_")
    if not safe_name:
        safe_name = f"baseline_{timestamp}"
    if not safe_name.startswith(timestamp):
        safe_name = f"{timestamp}_{safe_name}"

    baseline_root = os.path.join(RESULTS_DIR, "baselines", safe_name)
    os.makedirs(baseline_root, exist_ok=False)

    summary_cases = []
    for idx, case in enumerate(cases, start=1):
        case_id = secure_filename(str(case.get("id") or f"case_{idx}")).replace(".", "_") or f"case_{idx}"
        image_path = resolve_dataset_path(dataset_dir, case["path"])
        if not os.path.isfile(image_path):
            raise FileNotFoundError(f"样本图片不存在: {image_path}")

        record = analyze_image_path(
            image_path=image_path,
            original_filename=os.path.basename(image_path),
            scenario_id=scenario_id,
            image_url=None,
            enable_official_verify=False,
            enable_llm_judgement=False,
            record_id=case_id[:48],
        )
        record["baseline_case"] = case

        output_name = f"{case_id}.json"
        output_path = os.path.join(baseline_root, output_name)
        with open(output_path, "w", encoding="utf-8") as f:
            json.dump(record, f, ensure_ascii=False, indent=2)

        summary_cases.append({
            "id": case_id,
            "file": output_name,
            "source_path": image_path,
            "expected": {
                "is_ai_generated": bool(case.get("is_ai_generated", case.get("label", False))),
                "is_tampered": bool(case.get("is_tampered", case.get("label", False))),
                "expected_business_verdict": case.get("expected_business_verdict"),
            },
            "predicted": {
                "ai_verdict": record["ai_verdict"]["verdict"],
                "tamper_verdict": record["tamper_verdict"]["verdict"],
                "final_business_verdict": record["final_business_verdict"]["verdict"],
                "risk_level": record["final_business_verdict"]["risk_level"],
            },
            "elapsed_ms": record["elapsed_ms"],
        })

    summary = {
        "name": safe_name,
        "dataset_dir": os.path.abspath(dataset_dir),
        "scenario_id": scenario_id,
        "scenario": get_scenario_name(scenario_id),
        "created_at": datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds"),
        "total_cases": len(summary_cases),
        "output_dir": baseline_root,
        "summary_file": os.path.join(baseline_root, "summary.json"),
        "cases": summary_cases,
    }
    with open(summary["summary_file"], "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)
    return summary


def _parse_record_timestamp(record):
    """解析记录的时间戳，兼容数值与 ISO 字符串两种格式"""
    ts = record.get('timestamp', 0)
    if isinstance(ts, str):
        try:
            return datetime.fromisoformat(ts).timestamp()
        except Exception:
            return 0.0
    return float(ts or 0.0)


def read_records_from_disk(limit=None):
    """直接从 results 目录读取历史记录（按时间戳倒序）。

    与内存中的 ``history`` 缓存不同，本函数每次实时扫描磁盘，因此能够
    突破内存仅保留 50 条的限制，返回磁盘上的全部记录。
    ``limit=None`` 返回全部；传入整数则只返回最新的前 N 条。
    只读取 RESULTS_DIR 顶层的 .json 文件，跳过 baselines 等子目录。
    """
    if not os.path.isdir(RESULTS_DIR):
        return []
    records = []
    for fname in os.listdir(RESULTS_DIR):
        if not fname.endswith('.json'):
            continue
        full_path = os.path.join(RESULTS_DIR, fname)
        if not os.path.isfile(full_path):
            continue  # 跳过子目录
        try:
            with open(full_path, 'r', encoding='utf-8') as f:
                records.append(json.load(f))
        except Exception:
            pass  # 损坏的 JSON 跳过，不影响其他记录
    records.sort(key=_parse_record_timestamp, reverse=True)
    if limit is not None:
        records = records[:limit]
    return records


def load_history_from_disk():
    """启动时从 results 目录恢复历史记录到内存缓存（仅保留最近 50 条）"""
    global history
    history = read_records_from_disk(limit=HISTORY_CACHE_LIMIT)



def init_detectors():
    """初始化所有可用的检测器"""
    from adapters import (OCRNoiseAdapter, SAFEAdapter, MIRRORAdapter,
                          NFAViTAdapter, DocTamperAIAdapter, OCRNoiseAIAdapter)

    adapters = [
        CNNDetectionAdapter(),
        UniversalFakeDetectAdapter(),
        AIDEAdapter(),
    ]
    # 可选 HuggingFace 鉴伪模型从 settings 读取（model_id 不入库，仅留占位符）
    for hf_model in config_manager.get_settings().get("hf_detector_models", []):
        adapters.append(HuggingFaceAdapter(model_id=hf_model["id"], name=hf_model["name"]))
    adapters += [
        DocTamperAdapter(),
        OCRNoiseAdapter(),
        SAFEAdapter(),
        MIRRORAdapter(),
        NFAViTAdapter(),
        DocTamperAIAdapter(),
        OCRNoiseAIAdapter(),
    ]
    for adapter in adapters:
        ready = adapter.is_ready()
        detectors[adapter.name] = {
            "adapter": adapter,
            "ready": ready,
            "paper": adapter.paper,
            "dimension": getattr(adapter, '_dimension', 'ai_generated'),
        }

    mvss = MVSSAdapter()
    detectors["MVSS-Net (Tampering)"] = {
        "adapter": mvss,
        "ready": mvss.model is not None,
        "paper": "MVSS-Net: Multi-View Multi-Scale Supervised Networks for Image Manipulation Detection",
        "dimension": "tampered"
    }
    
    _log.info("========================================")
    for name, info in detectors.items():
        status = "✅ 就绪" if info["ready"] else "❌ 缺少权重"
        _log.info(f"  [{name}] {status}")


# ── API 路由 ──

@app.route('/')
def index():
    return send_file(os.path.join(ROOT_DIR, 'web', 'index.html'))


@app.route('/assets/<path:filename>')
def static_assets(filename):
    return send_from_directory(os.path.join(ROOT_DIR, 'web', 'assets'), filename)


@app.route('/api/detectors', methods=['GET'])
def list_detectors():
    """列出所有检测器及其状态"""
    result = []
    for name, info in detectors.items():
        result.append({
            "name": name,
            "ready": info["ready"],
            "paper": info.get("paper", "N/A"),
            "dimension": info.get("dimension", "ai_generated"),
        })
    return jsonify(result)


@app.route('/api/default_prompt', methods=['GET'])
def api_default_prompt():
    """返回默认的 LLM 诊断提示词模板"""
    from judgement.llm_judge import DEFAULT_PROMPT_TEMPLATE
    return jsonify({"prompt": DEFAULT_PROMPT_TEMPLATE})


@app.route('/api/settings', methods=['GET', 'POST'])
def api_settings():
    """读取或更新大模型配置"""
    if request.method == 'GET':
        return jsonify(config_manager.get_settings())
    else:
        new_settings = request.json
        config_manager.save_settings(new_settings)
        return jsonify({"status": "ok", "message": "设置已保存"})


@app.route('/api/test_llm', methods=['POST'])
def test_llm():
    """测试 LLM 连通性"""
    data = request.json
    api_key = data.get('api_key', '')
    base_url = data.get('base_url', '__YOUR_BASE_URL__')
    model = data.get('model', '__YOUR_MODEL_ID__')
    
    if not api_key:
        return jsonify({"status": "error", "message": "请输入 API Key"}), 400
        
    try:
        from openai import OpenAI
        client = OpenAI(api_key=api_key, base_url=base_url)
        # 仅测试简单的连通性
        response = client.chat.completions.create(
            model=model,
            messages=[{"role": "user", "content": "Hi"}],
            max_tokens=5
        )
        if response.choices:
            return jsonify({"status": "ok", "message": "连接成功，模型响应正常！"})
        else:
            return jsonify({"status": "error", "message": "连接成功，但模型未返回预期结果。"})
    except Exception as e:
        return jsonify({"status": "error", "message": f"连接失败: {str(e)}"}), 400


@app.route('/api/routing_strategies', methods=['GET', 'POST'])
def api_routing_strategies():
    """读取或更新路由场景配置"""
    if request.method == 'GET':
        return jsonify(config_manager.get_routing_strategies())
    else:
        strategies = request.json
        config_manager.save_routing_strategies(strategies)
        return jsonify({"status": "ok", "message": "路由策略已保存"})


@app.route('/api/scenarios', methods=['POST'])
def api_add_scenario():
    """新增场景：{name, description?}。ID 后端自动生成。"""
    data = request.json or {}
    scenario_id = (data.get('id') or '').strip()
    name = (data.get('name') or '').strip()
    if not name:
        return jsonify({"status": "error", "message": "场景名称不能为空"}), 400
    try:
        new_sc = config_manager.add_scenario(scenario_id, name, data.get('description', ''))
        return jsonify({"status": "ok", "scenario": new_sc})
    except ValueError as e:
        return jsonify({"status": "error", "message": str(e)}), 400


@app.route('/api/scenarios/<scenario_id>', methods=['DELETE'])
def api_delete_scenario(scenario_id):
    """删除场景"""
    try:
        config_manager.delete_scenario(scenario_id)
        return jsonify({"status": "ok"})
    except ValueError as e:
        return jsonify({"status": "error", "message": str(e)}), 404


@app.route('/api/scenarios/<scenario_id>/config', methods=['GET', 'PUT'])
def api_scenario_config(scenario_id):
    """读取或保存场景独立配置"""
    if request.method == 'GET':
        sc = config_manager.get_scenario_config(scenario_id)
        return jsonify({
            "mode": sc.get("mode", "inherit"),
            "config": sc.get("config", {}) or {},
            "main_settings": config_manager.settings,
            "overridable_keys": list(SCENARIO_OVERRIDABLE_KEYS),
        })
    else:
        data = request.json or {}
        mode = data.get('mode', 'inherit')
        config = data.get('config', {}) or {}
        saved = config_manager.set_scenario_config(scenario_id, mode, config)
        return jsonify({"status": "ok", "data": saved})


@app.route('/api/progress', methods=['GET'])
def get_progress():
    """获取检测任务进度"""
    task_id = request.args.get('task_id')
    return jsonify(progress_store.get(task_id, {"current": 0, "total": 0, "message": "准备中..."}))


@app.route('/api/detect', methods=['POST'])
def api_detect():
    t_start_total = time.time()
    if 'image' not in request.files:
        return jsonify({"error": "没有找到图片文件"}), 400
        
    file = request.files['image']
    scenario_id = request.form.get('scenario_id', 'default')
    enable_official_verify = request.form.get('enable_official_verify', 'false').lower() == 'true'
    enable_llm_judgement = request.form.get('enable_llm_judgement', 'true').lower() == 'true'
    task_id = request.form.get('task_id')
    batch_id = request.form.get('batch_id')
    
    if file.filename == '':
        return jsonify({"error": "没有选择图片"}), 400
        
    if file:
        file_id = str(uuid.uuid4())[:8]
        original_filename = file.filename
        
        # Werkzeug secure_filename 会过滤掉所有的中文字符
        # 为了防止不同文件覆盖，以及中文名导致文件系统错误，这里直接用 file_id + 扩展名保存
        ext = os.path.splitext(original_filename)[1]
        filename = f"{file_id}{ext}"
        
        save_path = os.path.join(app.config['UPLOAD_FOLDER'], filename)
        file.save(save_path)
        
        # 统一处理 EXIF 旋转：
        # 很多手机截图/拍照带有 EXIF 旋转标记，浏览器会自动应用该标记（竖屏展示）。
        # 但大多数 CV 库（OpenCV, PaddleOCR）默认忽略 EXIF，导致底层坐标系与前端视觉完全错位。
        # 我们在这里统一剥离 EXIF 并物理旋转像素，确保后续所有检测器的坐标绝对一致。
        #
        # 关键：仅在确实存在 EXIF 旋转标记时才重新编码；否则保留原始字节，
        # 避免 PIL 默认 quality=75 的二次 JPEG 压缩破坏文字边缘/字号一致性等微观篡改证据
        # （曾导致足球票场景的 VLM 无法识别AI 生成工具等的局部文字字段篡改）。
        try:
            from PIL import Image, ImageOps
            pil_img = Image.open(save_path)
            exif = pil_img.getexif() if hasattr(pil_img, "getexif") else None
            orientation = exif.get(0x0112) if exif else None
            if orientation is not None and orientation != 1:
                # 仅在确实存在非默认 EXIF 旋转标记时才重新保存，使用高质量 4:4:4 色度采样保留细节
                ImageOps.exif_transpose(pil_img).convert('RGB').save(save_path, quality=95, subsampling=0)
                _log.info(f"[upload] EXIF 旋转(orient={orientation})已应用并高质量重保存: {filename}")
            else:
                # 无 EXIF 旋转：完全保留原始字节，不做任何重编码
                _log.info(f"[upload] 无 EXIF 旋转，保留原始字节: {filename} ({os.path.getsize(save_path)} bytes)")
            pil_img.close()
        except Exception as e:
            _log.warning(f"EXIF normalization failed: {e}")
            return jsonify({"error": f"图片文件无效或已损坏 (可能是由于浏览器临时文件过期导致): {e}"}), 400
        
        # 获取路由权重
        weights = config_manager.get_strategy_weights(scenario_id)
        scenario_name = next(
            (s['name'] for s in config_manager.routing_strategies.get('scenarios', []) if s['id'] == scenario_id),
            scenario_id)
        # 解析当前场景的有效配置（inherit 模式 → 主设置；custom 模式 → 主设置被场景配置覆盖）
        effective_settings = config_manager.get_effective_settings(scenario_id)

        # 串行级联流程：委托给 analyze_image_path（内部走 _analyze_serial，已发 pipeline_step 事件）
        if effective_settings.get('judgement_mode') == 'serial':
            record = analyze_image_path(
                save_path, original_filename, scenario_id,
                image_url=f"/api/uploads/{filename}",
                enable_official_verify=enable_official_verify,
                enable_llm_judgement=enable_llm_judgement,
                task_id=task_id, record_id=file_id,
            )
            if record is None:
                return jsonify({"error": "串行分析失败：未生成结果记录"}), 500
            record["task_id"] = task_id
            record["batch_id"] = batch_id
            history.insert(0, record)
            if len(history) > HISTORY_CACHE_LIMIT:
                history.pop()
            with open(os.path.join(RESULTS_DIR, f"{file_id}.json"), 'w') as f:
                json.dump(record, f, ensure_ascii=False, indent=2)
            if task_id and task_id in progress_store:
                progress_store.pop(task_id, None)
            return jsonify(record), 200

        ai_ensemble_score = 0.0
        ai_total_weight = 0.0
        tamper_ensemble_score = 0.0
        tamper_total_weight = 0.0

        enabled_detectors = effective_settings.get('enabled_detectors')
        
        # 计算需要运行的步骤总数 (模型数 + 1个最后结论生成步)
        active_detectors = _select_active_detectors(detectors, weights, enabled_detectors)
        total_steps = len(active_detectors) + 1
        current_step_idx = 0

        _init_pipeline(task_id, "parallel")
        _pipeline_step(task_id, "small_model", "running")
        t_small_start = time.time()

        # 运行所有就绪的检测器
        results = []
        for name, info in detectors.items():
            if not info["ready"]:
                continue

            weight = weights.get(name, 0.0)
            if weight <= 0:
                results.append({
                    "detector": name,
                    "status": "bypassed",
                    "error": "因场景路由策略权重为 0 被旁路",
                    "weight": weight,
                    "dimension": info.get("dimension", "ai_generated")
                })
                continue
                
            if enabled_detectors is not None and name not in enabled_detectors:
                results.append({
                    "detector": name,
                    "status": "bypassed",
                    "error": "用户在全局设置中手动禁用",
                    "weight": weight,
                    "dimension": info.get("dimension", "ai_generated")
                })
                continue

            if task_id:
                current_step_idx += 1
                entry = progress_store.get(task_id)
                if entry is not None:
                    entry["current"] = current_step_idx
                    entry["total"] = total_steps
                    entry["message"] = f"正在运行: {name}..."

            try:
                t0 = time.time()
                result = info["adapter"].detect(save_path)
                elapsed = time.time() - t0
                
                # 计算加权平均分
                if (result.prob_fake is not None
                        and not isinstance(result.prob_fake, str)
                        and str(result.prob_fake).lower() != 'nan'):
                    if result.dimension == "tampered":
                        tamper_ensemble_score += result.prob_fake * weight
                        tamper_total_weight += weight
                    else:
                        ai_ensemble_score += result.prob_fake * weight
                        ai_total_weight += weight
                    
                results.append({
                    "detector": result.detector_name,
                    "status": "ok",
                    "prob_fake": result.prob_fake,
                    "verdict": result.verdict,
                    "detail": result.detail,
                    "dimension": result.dimension,
                    "heatmap_url": getattr(result, 'heatmap_url', None),
                    "tampered_bboxes": getattr(result, 'tampered_bboxes', None),
                    "region_evidence": getattr(result, 'region_evidence', {}) or {},
                    "elapsed_ms": round(elapsed * 1000),
                    "weight": weight
                })

            except Exception as e:
                traceback.print_exc()
                results.append({
                    "detector": name,
                    "status": "error",
                    "prob_fake": 0.0,
                    "verdict": "uncertain",
                    "detail": str(e),
                    "dimension": info.get("dimension", "unknown"),
                    "elapsed_ms": 0,
                })
            finally:
                # 释放该检测器的模型权重，确保同一时刻只有一个重模型驻留内存。
                # 之前所有适配器把模型缓存在 self._model 里永不释放，多检测器
                # 叠加后 RSS 超过 Docker VM 7.75GB 限制 → OOM kill → 前端
                # fetch 中断报 "Failed to fetch"。release() 把模型引用置 None，
                # gc.collect + malloc_trim 才能真正把内存还给操作系统。
                try:
                    info["adapter"].release()
                except Exception as exc:
                    _log.warning("释放检测器模型权重失败: %s", exc)
                import gc
                import ctypes
                gc.collect()
                try:
                    ctypes.CDLL('libc.so.6').malloc_trim(0)
                except Exception as exc:
                    _log.debug("malloc_trim 不可用（非 Linux/glibc 环境）: %s", exc)

        final_ai_score = (ai_ensemble_score / ai_total_weight) if ai_total_weight > 0 else 0
        final_tamper_score = (tamper_ensemble_score / tamper_total_weight) if tamper_total_weight > 0 else 0
        ai_verdict = build_ai_verdict(results, final_ai_score, effective_settings)
        tamper_verdict = build_tamper_verdict(results, final_tamper_score, effective_settings)
        final_business_verdict = build_final_business_verdict(ai_verdict, tamper_verdict)
        _pipeline_step(task_id, "small_model", "done", elapsed_ms=int((time.time() - t_small_start) * 1000))

        if task_id:
            current_step_idx += 1
            entry = progress_store.get(task_id)
            if entry is not None:
                entry["current"] = current_step_idx
                entry["total"] = total_steps
                entry["message"] = "分析完成，正在生成研判结论..."

        judgement = None
        if enable_llm_judgement and effective_settings.get('llm_api_key'):
            _pipeline_step(task_id, "llm_judge", "running")
            t0_llm = time.time()
            judge = LLMJudge(effective_settings)
            
            ocr_layout = []
            ocr_result = next((r for r in results if r["detector"] == "OCR+Laplacian (Semantic Text)"), None)
            if ocr_result and "region_evidence" in ocr_result:
                ocr_layout = ocr_result["region_evidence"].get("ocr_layout", [])
                
            try:
                scope_rules = ""
                if effective_settings.get('merge_scope_rules_into_prompt', True):
                    raw_scope = (effective_settings.get('scope_rules', '')
                                 or effective_settings.get('vlm_scope_rules', '') or '')
                    scope_rules = LLMJudge.render_scope_rules(raw_scope, scenario_name)
                judgement = judge.evaluate(
                    results, final_ai_score, final_tamper_score, scenario_name,
                    tamper_verdict=tamper_verdict, ocr_layout=ocr_layout,
                    image_path=save_path, scope_rules=scope_rules,
                )
            except RuntimeError as e:
                logger.error(f"[LLM] 大模型研判已终止: {e}")
                judgement = {"risk_level": "unknown", "explanation": f"大模型研判已终止（超时重试耗尽）: {e}"}
            _pipeline_step(task_id, "llm_judge", "done", elapsed_ms=int((time.time() - t0_llm) * 1000))
        else:
            _pipeline_step(task_id, "llm_judge", "skipped")

        # 按判定策略用大模型结论调整综合业务结论
        _strategy = effective_settings.get('verdict_strategy', 'strict')
        apply_llm_verdict_strategy(final_business_verdict, judgement, _strategy)

        verification_result = None
        if enable_official_verify and "发票" in scenario_name:
            if effective_settings.get('llm_api_key'):
                extractor = OCRExtractor(
                    api_key=effective_settings.get('llm_api_key'),
                    base_url=effective_settings.get('llm_base_url'),
                    model=effective_settings.get('llm_model')
                )
                gateway = OfficialAPIGateway()
                ticket_info = extractor.extract_ticket_info(save_path)
                verification_result = gateway.verify(ticket_info)
            else:
                verification_result = {"status": "skipped", "message": "OCR 提取需要配置大模型 API Key", "details": {}}
                
        # 记录历史
        total_elapsed_ms = round((time.time() - t_start_total) * 1000)
        record = {
            "id": file_id,
            "filename": original_filename,
            "image_url": f"/api/uploads/{filename}",
            "scenario": scenario_name,
            "judgement_mode": "parallel",
            "timestamp": time.time() * 1000,
            "elapsed_ms": total_elapsed_ms,
            "ai_ensemble_score": round(final_ai_score * 100, 1),
            "tamper_ensemble_score": round(final_tamper_score * 100, 1),
            "ai_verdict": ai_verdict,
            "tamper_verdict": tamper_verdict,
            "field_evidence": [],
            "final_business_verdict": final_business_verdict,
            "results": results,
            "judgement": judgement,
            "verification": verification_result,
            "task_id": task_id,
            "batch_id": batch_id
        }
        _pipeline_step(task_id, "summary", "done", elapsed_ms=total_elapsed_ms)
        history.insert(0, record)
        if len(history) > HISTORY_CACHE_LIMIT:
            history.pop()
            
        # 持久化到 results 目录
        with open(os.path.join(RESULTS_DIR, f"{file_id}.json"), 'w') as f:
            json.dump(record, f, ensure_ascii=False, indent=2)
            
        if task_id and task_id in progress_store:
            progress_store.pop(task_id, None)
            
        return jsonify(record), 200

    # file 为空/无效时的兜底返回：保证函数所有分支显式返回（G.CTL.01 返回一致性，
    # 避免 if file 分支落空产生隐式 return None）
    return jsonify({"error": "无效的图片文件"}), 400


@app.route('/api/detect_by_path', methods=['POST'])
def api_detect_by_path():
    """通过服务器上已保存的文件名重新执行检测（用于重试场景）"""
    data = request.json or {}
    saved_filename = data.get('saved_filename')
    if not saved_filename:
        return jsonify({"error": "缺少 saved_filename 参数"}), 400

    # 安全校验：saved_filename 必须经过 secure_filename，防止 ../ 路径穿越
    secure_saved = secure_filename(saved_filename)
    if not secure_saved or secure_saved != saved_filename:
        return jsonify({"error": "无效的 saved_filename"}), 400

    save_path = os.path.join(UPLOAD_DIR, secure_saved)
    # 路径边界校验：确保解析后不逃出 UPLOAD_DIR
    if os.path.realpath(save_path) != os.path.realpath(UPLOAD_DIR) \
            and not os.path.realpath(save_path).startswith(os.path.realpath(UPLOAD_DIR) + os.sep):
        return jsonify({"error": "saved_filename 越界"}), 400
    if not os.path.isfile(save_path):
        return jsonify({"error": f"服务器上找不到该文件: {saved_filename}，请重新上传"}), 404

    scenario_id = data.get('scenario_id', 'invoice')
    enable_official_verify = parse_bool(data.get('enable_official_verify'), False)
    enable_llm_judgement = parse_bool(data.get('enable_llm_judgement'), True)
    task_id = data.get('task_id')
    batch_id = data.get('batch_id')
    original_filename = data.get('original_filename', saved_filename)

    try:
        record = analyze_image_path(
            image_path=save_path,
            original_filename=original_filename,
            scenario_id=scenario_id,
            image_url=f"/uploads/{saved_filename}",
            enable_official_verify=enable_official_verify,
            enable_llm_judgement=enable_llm_judgement,
            task_id=task_id,
        )
        record['task_id'] = task_id
        record['batch_id'] = batch_id
        history.insert(0, record)
        if len(history) > HISTORY_CACHE_LIMIT:
            history.pop()
        with open(os.path.join(RESULTS_DIR, f"{record['id']}.json"), 'w') as f:
            json.dump(record, f, ensure_ascii=False, indent=2)
        if task_id and task_id in progress_store:
            progress_store.pop(task_id, None)
        return jsonify(record)
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 500


@app.route('/api/smoke_testcases', methods=['GET'])
def api_smoke_testcases():
    """列出 test_images 目录下所有可用的测试集"""
    test_images_dir = os.path.join(ROOT_DIR, 'test_images')
    if not os.path.isdir(test_images_dir):
        return jsonify([])
    testcases = []
    for name in sorted(os.listdir(test_images_dir)):
        full = os.path.join(test_images_dir, name)
        if not os.path.isdir(full):
            continue
        images = [f for f in os.listdir(full) if f.lower().endswith(IMAGE_EXTENSIONS)]
        if not images:
            continue
        has_expected = os.path.isfile(os.path.join(full, 'expected.json'))
        testcases.append({
            "id": name,
            "name": name,
            "image_count": len(images),
            "has_expected": has_expected,
        })
    return jsonify(testcases)


@app.route('/api/smoke_testcases/<name>', methods=['GET'])
def api_smoke_testcase_detail(name):
    """返回某测试集的所有图片信息和预期结果"""
    test_images_dir = os.path.join(ROOT_DIR, 'test_images')
    case_dir = os.path.join(test_images_dir, name)
    if not os.path.isdir(case_dir):
        return jsonify({"error": "测试集不存在"}), 404

    # 读取 expected.json
    expected = {}
    expected_path = os.path.join(case_dir, 'expected.json')
    if os.path.isfile(expected_path):
        with open(expected_path, 'r', encoding='utf-8') as f:
            expected = json.load(f)

    images = []
    for fname in sorted(os.listdir(case_dir)):
        if not fname.lower().endswith(IMAGE_EXTENSIONS):
            continue
        full_path = os.path.join(case_dir, fname)
        images.append({
            "filename": fname,
            "local_path": full_path,
            "expected": expected.get(fname, {}),
        })

    return jsonify({
        "id": name,
        "image_dir": case_dir,
        "images": images,
        "expected": expected,
    })


@app.route('/api/smoke_testcases/<name>/expected', methods=['POST'])
def api_smoke_update_expected(name):
    """更新某个测试集下某张图片的预期结果并持久化到 expected.json"""
    test_images_dir = os.path.join(ROOT_DIR, 'test_images')
    case_dir = os.path.join(test_images_dir, name)
    if not os.path.isdir(case_dir):
        return jsonify({"error": "测试集不存在"}), 404

    data = request.json or {}
    filename = data.get("filename")
    expected_data = data.get("expected")

    if not filename or expected_data is None:
        return jsonify({"error": "缺少 filename 或 expected 参数"}), 400

    expected_path = os.path.join(case_dir, 'expected.json')
    expected = {}
    if os.path.isfile(expected_path):
        with open(expected_path, 'r', encoding='utf-8') as f:
            try:
                expected = json.load(f)
            except json.JSONDecodeError:
                pass

    expected[filename] = expected_data

    with open(expected_path, 'w', encoding='utf-8') as f:
        json.dump(expected, f, ensure_ascii=False, indent=2)

    return jsonify({"status": "ok", "message": "预期结果已更新"})


def get_unique_filename(directory, filename):
    base, ext = os.path.splitext(filename)
    counter = 1
    new_filename = filename
    while os.path.exists(os.path.join(directory, new_filename)):
        new_filename = f"{base}_{counter}{ext}"
        counter += 1
    return new_filename


@app.route('/api/smoke_testcases/<name>/upload', methods=['POST'])
def api_smoke_upload(name):
    """上传图片到测试集"""
    test_images_dir = os.path.join(ROOT_DIR, 'test_images')
    case_dir = os.path.join(test_images_dir, name)
    if not os.path.isdir(case_dir):
        return jsonify({"error": "测试集不存在"}), 404

    if 'file' not in request.files:
        return jsonify({"error": "没有文件部分"}), 400
    
    files = request.files.getlist('file')
    if not files:
        return jsonify({"error": "没有选择文件"}), 400

    uploaded_files = []
    for file in files:
        if file.filename == '':
            continue
        ext = file.filename.rsplit('.', 1)[1].lower() if '.' in file.filename else ''
        if file and ext in {'png', 'jpg', 'jpeg', 'webp', 'bmp', 'tiff'}:
            filename = secure_filename(file.filename)
            unique_filename = get_unique_filename(case_dir, filename)
            file.save(os.path.join(case_dir, unique_filename))
            uploaded_files.append(unique_filename)

    return jsonify({"status": "ok", "uploaded": uploaded_files})


@app.route('/api/smoke_testcases/<name>/rename', methods=['POST'])
def api_smoke_rename(name):
    """重命名测试集中的图片并同步更新 expected.json"""
    test_images_dir = os.path.join(ROOT_DIR, 'test_images')
    case_dir = os.path.join(test_images_dir, name)
    if not os.path.isdir(case_dir):
        return jsonify({"error": "测试集不存在"}), 404

    data = request.json or {}
    old_filename = data.get("old_filename")
    new_filename = data.get("new_filename")

    if not old_filename or not new_filename:
        return jsonify({"error": "缺少 old_filename 或 new_filename"}), 400

    # 安全校验：old_filename 也必须经过 secure_filename，防止 ../ 路径穿越
    secure_old_name = secure_filename(old_filename)
    if not secure_old_name or secure_old_name != old_filename:
        return jsonify({"error": "无效的原文件名"}), 400

    secure_new_name = secure_filename(new_filename)
    if not secure_new_name:
        return jsonify({"error": "无效的新文件名"}), 400

    # 自动重命名防止覆盖
    unique_new_name = get_unique_filename(case_dir, secure_new_name)

    old_path = os.path.join(case_dir, secure_old_name)
    new_path = os.path.join(case_dir, unique_new_name)

    # 路径边界校验：确保重命名前后均不逃出 case_dir
    case_real = os.path.realpath(case_dir)
    if os.path.realpath(old_path) != case_real and not os.path.realpath(old_path).startswith(case_real + os.sep):
        return jsonify({"error": "非法路径"}), 400
    if os.path.realpath(new_path) != case_real and not os.path.realpath(new_path).startswith(case_real + os.sep):
        return jsonify({"error": "非法路径"}), 400

    if not os.path.isfile(old_path):
        return jsonify({"error": f"原文件不存在: {old_filename}"}), 404

    # 重命名物理文件
    os.rename(old_path, new_path)

    # 更新 expected.json
    expected_path = os.path.join(case_dir, 'expected.json')
    if os.path.isfile(expected_path):
        with open(expected_path, 'r', encoding='utf-8') as f:
            try:
                expected = json.load(f)
            except json.JSONDecodeError:
                expected = {}

        if secure_old_name in expected:
            expected[unique_new_name] = expected.pop(secure_old_name)
            with open(expected_path, 'w', encoding='utf-8') as f:
                json.dump(expected, f, ensure_ascii=False, indent=2)

    return jsonify({"status": "ok", "new_filename": unique_new_name})



@app.route('/api/smoke_run_single', methods=['POST'])
def api_smoke_run_single():
    """测试集评测专用接口：接受服务器本地绝对路径，直接调用 analyze_image_path，无需上传文件。

    仅允许访问 test_images/ 目录下的文件（安全限制）。
    """
    data = request.json or {}
    local_path = data.get('local_path')
    filename = data.get('filename', os.path.basename(local_path or ''))
    scenario_id = data.get('scenario_id', 'invoice')
    enable_llm_judgement = parse_bool(data.get('enable_llm_judgement'), False)
    task_id = data.get('task_id')

    if not local_path:
        return jsonify({"error": "缺少 local_path 参数"}), 400

    # 安全检查：路径必须严格在 test_images 目录下（防目录穿越）
    test_images_dir = os.path.realpath(os.path.join(ROOT_DIR, 'test_images'))
    real_path = os.path.realpath(local_path)
    try:
        common = os.path.commonpath([real_path, test_images_dir])
    except ValueError:
        # 跨盘符等无法比较的情况
        common = None
    if common != test_images_dir:
        return jsonify({"error": "路径不在允许范围内"}), 403

    if not os.path.isfile(real_path):
        return jsonify({"error": f"文件不存在: {local_path}"}), 404

    try:
        def generate():
            for chunk in analyze_image_stream(
                image_path=real_path,
                original_filename=filename,
                scenario_id=scenario_id,
                image_url=None,
                enable_official_verify=False,
                enable_llm_judgement=enable_llm_judgement,
                task_id=task_id,
            ):
                if chunk.get("type") == "complete":
                    record = chunk.get("record")
                    if record:
                        # Append smoke test to global history
                        record["task_id"] = task_id
                        # Give it a proper image URL
                        rel_path = os.path.relpath(real_path, test_images_dir)
                        record["image_url"] = f"/test_images/{rel_path}"
                        
                        history.insert(0, record)
                        if len(history) > HISTORY_CACHE_LIMIT:
                            history.pop()
                            
                        # Save to results
                        with open(os.path.join(RESULTS_DIR, f"{record['id']}.json"), 'w', encoding='utf-8') as f:
                            json.dump(record, f, ensure_ascii=False, indent=2)

                yield f"data: {json.dumps(chunk)}\n\n"

        from flask import Response
        return Response(generate(), mimetype='text/event-stream')
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 500


@app.route('/api/evaluate', methods=['POST'])
def api_evaluate():
    """运行自动基准测试"""
    data = request.json
    dataset_dir = data.get("dataset_dir")
    scenario_id = data.get("scenario_id")
    
    if not dataset_dir or not os.path.isdir(dataset_dir):
        return jsonify({"error": "无效的数据集目录"}), 400
        
    try:
        from evaluate_benchmark import run_evaluation
        report = run_evaluation(dataset_dir, scenario_id, config_manager.get_routing_strategies())
        return jsonify(report)
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 500


@app.route('/api/baselines', methods=['POST'])
def api_capture_baseline():
    """Capture a fixed baseline snapshot for every case in a dataset."""
    data = request.json or {}
    try:
        summary = capture_baseline(
            dataset_dir=data.get("dataset_dir"),
            scenario_id=data.get("scenario_id"),
            baseline_name=data.get("name") or data.get("baseline_name"),
        )
        return jsonify({"status": "ok", "baseline": summary})
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 400


@app.route('/api/eval_datasets', methods=['GET', 'POST'])
def api_eval_datasets():
    """List or create evaluation datasets."""
    try:
        if request.method == 'GET':
            return jsonify({"datasets": dataset_manager.list_datasets()})

        data = request.json or {}
        manifest = dataset_manager.create_dataset(
            dataset_id=data.get("id"),
            name=data.get("name"),
            description=data.get("description", "")
        )
        return jsonify({"status": "ok", "dataset": manifest})
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 400


@app.route('/api/eval_datasets/<dataset_id>', methods=['GET', 'PUT', 'DELETE'])
def api_eval_dataset_detail(dataset_id):
    """Read, update, or delete one evaluation dataset manifest."""
    try:
        if request.method == 'GET':
            return jsonify(dataset_manager.read_manifest(dataset_id))
        if request.method == 'DELETE':
            dataset_manager.delete_dataset(dataset_id)
            return jsonify({"status": "ok"})

        manifest = dataset_manager.update_dataset(dataset_id, request.json or {})
        return jsonify({"status": "ok", "dataset": manifest})
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 400


@app.route('/api/eval_datasets/<dataset_id>/cases', methods=['POST'])
def api_eval_dataset_cases(dataset_id):
    """Append uploaded images to an evaluation dataset."""
    try:
        files = request.files.getlist("images")
        if not files:
            file = request.files.get("image")
            files = [file] if file else []
        if not files:
            return jsonify({"error": "请上传至少一张图片"}), 400

        labels_raw = request.form.get("labels", "{}")
        try:
            labels = json.loads(labels_raw)
        except Exception:
            labels = {}
        synthesize = parse_bool(request.form.get("synthesize"), False)
        added = dataset_manager.add_images(dataset_id, files, labels=labels, synthesize=synthesize)
        return jsonify({
            "status": "ok",
            "added_count": len(added),
            "added": added,
            "dataset": dataset_manager.read_manifest(dataset_id)
        })
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 400


@app.route('/api/eval_datasets/<dataset_id>/cases/<case_id>', methods=['GET', 'PUT', 'DELETE'])
def api_eval_dataset_case_detail(dataset_id, case_id):
    """Read, update, or delete one evaluation sample."""
    try:
        if request.method == 'GET':
            return jsonify(dataset_manager.get_case(dataset_id, case_id))
        if request.method == 'DELETE':
            delete_file = parse_bool(request.args.get("delete_file"), False)
            removed = dataset_manager.delete_case(dataset_id, case_id, delete_file=delete_file)
            return jsonify({"status": "ok", "removed": removed})

        updated = dataset_manager.update_case(dataset_id, case_id, request.json or {})
        return jsonify({"status": "ok", "case": updated})
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 400


@app.route('/api/generate_eval_dataset', methods=['POST'])
def api_generate_eval_dataset():
    """Generate an evaluation dataset from a local source directory."""
    data = request.json or {}
    try:
        dataset_id = data.get("id") or data.get("dataset_id") or data.get("name")
        source_dir = data.get("source_dir")
        if not source_dir:
            return jsonify({"error": "缺少 source_dir"}), 400
        result = dataset_manager.generate_from_directory(
            dataset_id=dataset_id,
            source_dir=source_dir,
            name=data.get("name"),
            description=data.get("description", ""),
            synthesize=parse_bool(data.get("synthesize"), True)
        )
        result["dataset_path"] = os.path.join(DATASETS_DIR, result["dataset"]["id"])
        return jsonify({"status": "ok", **result})
    except Exception as e:
        traceback.print_exc()
        return jsonify({"error": str(e)}), 400


@app.route('/api/history', methods=['GET'])
def get_history():
    """获取检测历史。

    默认返回内存缓存（启动时已加载最近 50 条，新增/删除记录会同步更新），
    响应毫秒级。传 ``?limit=N`` 截断条数；传 ``?all=1`` 强制全盘扫描。
    """
    if request.args.get('all', type=int) == 1:
        return jsonify(read_records_from_disk())

    limit = request.args.get('limit', type=int)
    if limit is not None and limit >= 0:
        return jsonify(history[:limit])
    return jsonify(history)


@app.route('/api/history/<group_id>', methods=['DELETE'])
def delete_history(group_id):
    """删除检测历史记录（支持按照 batch_id 或单条 id 删除）。

    基于磁盘扫描匹配，因此即使记录不在内存 50 条缓存内（较早期的记录）
    也能被正确删除。删除后同步清理内存缓存。
    """
    global history
    # 直接从磁盘扫描全部记录，找出匹配项（突破内存 50 条限制）
    all_records = read_records_from_disk()
    to_delete = [
        r for r in all_records
        if str(r.get('batch_id', '')) == group_id or str(r.get('id', '')) == group_id
    ]
    if not to_delete:
        return jsonify({"status": "not_found"}), 404

    deleted_ids = set()
    for r in to_delete:
        record_id = r.get('id')
        if not record_id:
            continue
        deleted_ids.add(record_id)
        filepath = os.path.join(RESULTS_DIR, f"{record_id}.json")
        if os.path.exists(filepath):
            try:
                os.remove(filepath)
            except Exception as e:
                _log.warning(f"Failed to delete {filepath}: {e}")

    # 同步更新内存缓存（按 id 比较，因为磁盘重读出的对象引用与内存中不同）
    history = [r for r in history if r.get('id') not in deleted_ids]
    return jsonify({"status": "ok"})


@app.route('/api/uploads/<path:filename>')
def serve_uploads(filename):
    return send_from_directory(UPLOAD_DIR, filename)


@app.route('/api/datasets/<path:filename>')
def serve_datasets(filename):
    dataset_dir = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "datasets"))
    return send_from_directory(dataset_dir, filename)


@app.route('/api/test_images/file/<path:filename>')
def serve_test_images(filename):
    return send_from_directory(os.path.join(ROOT_DIR, 'test_images'), filename)


@app.route('/api/test_images', methods=['GET'])
def list_test_images():
    """列出 test_images 目录下的所有图片"""
    test_dir = os.path.join(ROOT_DIR, 'test_images')
    result = []
    for category in sorted(os.listdir(test_dir)):
        cat_dir = os.path.join(test_dir, category)
        if not os.path.isdir(cat_dir) or category.startswith('.'):
            continue
        images = []
        for f in sorted(os.listdir(cat_dir)):
            if f.lower().endswith(('.jpg', '.jpeg', '.png', '.bmp', '.webp')):
                images.append({
                    "name": f,
                    "url": f"/test_images/{category}/{f}",
                    "category": category,
                })
        if images:
            result.append({"category": category, "images": images})
    return jsonify(result)


# 初始化检测器和历史记录，确保在 Gunicorn 等 WSGI 容器中也能被执行
_log.info("\n🔍 MAntiFake — AI 照片鉴别操练场")
_log.info("=" * 40)
_log.info("正在初始化检测器...\n")
init_detectors()
load_history_from_disk()
_log.info(f"\n已注册 {len(detectors)} 个检测器")
ready_count = sum(1 for d in detectors.values() if d["ready"])
_log.info(f"就绪: {ready_count}/{len(detectors)}")
_log.info(f"已恢复 {len(history)} 条历史记录")
_log.info("=" * 40)

if __name__ == '__main__':
    # 端口配置化：部署时通过环境变量 APP_PORT 注入，默认 8080。
    app_port = int(os.environ.get('APP_PORT', '8080'))
    app_host = os.environ.get('APP_HOST', '0.0.0.0')
    _log.info(f"启动服务: http://{app_host}:{app_port}\n")
    app.run(host=app_host, port=app_port, debug=True, use_reloader=False)
