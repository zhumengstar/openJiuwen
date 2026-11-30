import logging
import os
import threading
from typing import List, Dict, Any

import cv2
import numpy as np
from PIL import Image, ImageOps

from .base import BaseDetector, DetectionResult

_ocr_lock = threading.Lock()

logger = logging.getLogger(__name__)


class OCRNoiseAdapter(BaseDetector):
    """基于 OCR 区域局部底噪分析的篡改检测适配器"""
    _dimension = 'tampered'
    _ocr = None  # 类变量：PaddleOCR 实例共享，避免多实例导致段错误
    _full_cache = {}  # 类变量：detect 结果缓存，避免两个适配器各跑一次 PaddleOCR 导致段错误

    def __init__(self):
        # 初始化放在类级别，且在用到时懒加载，避免阻塞系统启动
        self._model_storage = os.path.join(
            os.path.dirname(os.path.abspath(__file__)), '..', '..', 'models_backup', 'paddleocr')
        os.makedirs(self._model_storage, exist_ok=True)

    @property
    def name(self) -> str:
        return "OCR+Laplacian (Semantic Text)"

    @property
    def paper(self) -> str:
        return "SOTA Local Noise Print Analysis"

    def is_ready(self) -> bool:
        # 只要能实例化就认为是 ready，具体下载在 detect 时进行
        return True


    def _load_model(self):
        if OCRNoiseAdapter._ocr is None:
            # PaddleOCR PP-OCRv6 medium：检测+识别+方向分类。
            # 早期 paddlepaddle 与 PyTorch 的 OpenMP 冲突在 paddlepaddle 3.x +
            # torch 2.x 上已不复存在（同进程共存验证无段错误），故从 easyocr
            # 换回 PP-OCRv6——中文票据/手写体识别精度显著优于 easyocr。
            # 懒加载：首次 detect 时才实例化，避免阻塞服务启动。
            from paddleocr import PaddleOCR
            OCRNoiseAdapter._ocr = PaddleOCR(use_angle_cls=True, lang='ch')
        self._ocr = OCRNoiseAdapter._ocr

    def detect(self, image_path: str) -> DetectionResult:
        """缓存包装：同一张图只跑一次 PaddleOCR，两个适配器（篡改+AI）共享结果。"""
        import copy
        if image_path in OCRNoiseAdapter._full_cache:
            return copy.deepcopy(OCRNoiseAdapter._full_cache[image_path])
        result = self._detect_impl(image_path)
        OCRNoiseAdapter._full_cache[image_path] = result
        return result

    def release(self):
        """释放 PaddleOCR 实例（类级共享）和结果缓存。

        PaddleOCR PP-OCRv6 的检测+识别+方向分类模型合计数百 MB，
        是 OCR+Laplacian 的主要内存占用。两个适配器（Semantic Text / AI）
        共享同一个实例，释放类变量即可同时释放两者。
        """
        OCRNoiseAdapter._ocr = None
        self._ocr = None
        OCRNoiseAdapter._full_cache.clear()
        import gc
        gc.collect()

    def _run_paddle_ocr(self, image_path):
        """调用 PaddleOCR PP-OCRv6 predict，归一化成 [(bbox_pts, text, conf), ...]。

        返回格式与原 easyocr.readtext 一致，使后续 Laplacian/MAD 分析无需改动：
          - bbox_pts: [[x1,y1],[x2,y2],[x3,y3],[x4,y4]] 四点多边形
          - text:     识别文本
          - conf:     识别置信度 float
        """
        out = self._ocr.predict(image_path)
        if not out:
            return []
        r0 = out[0]
        # OCRResult 支持 dict 取值或属性取值，兼容不同 paddleocr 版本
        polys = r0.get('dt_polys') if isinstance(r0, dict) else getattr(r0, 'dt_polys', None)
        texts = r0.get('rec_texts') if isinstance(r0, dict) else getattr(r0, 'rec_texts', None)
        scores = r0.get('rec_scores') if isinstance(r0, dict) else getattr(r0, 'rec_scores', None)
        if not polys:
            return []
        results = []
        n = len(polys)
        for i in range(n):
            pts = polys[i]
            # 统一成 list[[x,y],...] 四点格式
            bbox_pts = [[float(p[0]), float(p[1])] for p in pts]
            text = texts[i] if texts and i < len(texts) else ''
            conf = float(scores[i]) if scores and i < len(scores) else 0.0
            results.append((bbox_pts, text, conf))
        return results

    def _detect_impl(self, image_path: str) -> DetectionResult:
        try:
            orig_img = cv2.imread(image_path, cv2.IMREAD_UNCHANGED)
            if orig_img is None:
                raise ValueError(f"Cannot read image: {image_path}")

            # 处理 RGBA/灰度图（Laplacian 需要 BGR）
            if len(orig_img.shape) == 2:
                orig_img = cv2.cvtColor(orig_img, cv2.COLOR_GRAY2BGR)
            elif orig_img.shape[2] == 4:
                orig_img = cv2.cvtColor(orig_img, cv2.COLOR_BGRA2BGR)

            # 1. PaddleOCR PP-OCRv6 提取文本框（中文票据/手写体精度优于 easyocr）
            self._load_model()
            results = self._run_paddle_ocr(image_path)

            if not results:
                return DetectionResult(
                    self.name, prob_fake=0.0, verdict="real", detail="未检测到任何文本", dimension=self._dimension)

            # 2. 计算 Laplacian 绝对值作为底噪指标
            gray = cv2.cvtColor(orig_img, cv2.COLOR_BGR2GRAY)
            laplacian = cv2.Laplacian(gray, cv2.CV_64F)
            lap_abs = np.absolute(laplacian)

            # 3. 统计每个 BBox 的区域均值
            bboxes = []
            for (bbox_pts, text, conf) in results:
                conf = float(conf)
                    
                pts = np.array(bbox_pts, dtype=np.int32)
                x, y, w, h = cv2.boundingRect(pts)
                
                # 过滤太小的误检框
                if w < 10 or h < 8:
                    continue
                    
                roi = lap_abs[y:y + h, x:x + w]
                orig_roi = gray[y:y + h, x:x + w]
                if roi.size > 0 and orig_roi.size > 0:
                    mean_val = float(roi.mean())
                    std_val = float(roi.std())
                    
                    # 提取文本前景和背景颜色
                    roi_rgb = cv2.cvtColor(orig_img[y:y + h, x:x + w], cv2.COLOR_BGR2RGB)
                    _, mask = cv2.threshold(orig_roi, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
                    
                    white_pixels = cv2.countNonZero(mask)
                    black_pixels = mask.size - white_pixels
                    
                    if white_pixels > black_pixels:
                        # 白色是背景，黑色是文字
                        bg_mask = mask == 255
                        fg_mask = mask == 0
                    else:
                        # 黑色是背景，白色是文字
                        bg_mask = mask == 0
                        fg_mask = mask == 255
                        
                    fg_color = roi_rgb[fg_mask].mean(axis=0) if np.any(fg_mask) else [0, 0, 0]
                    bg_color = roi_rgb[bg_mask].mean(axis=0) if np.any(bg_mask) else [0, 0, 0]
                    
                    fg_hex = "#{:02x}{:02x}{:02x}".format(int(fg_color[0]), int(fg_color[1]), int(fg_color[2]))
                    bg_hex = "#{:02x}{:02x}{:02x}".format(int(bg_color[0]), int(bg_color[1]), int(bg_color[2]))
                    
                    # 在灰度图上计算纯背景区域的方差，如果是纯色高亮块(如Marker、按钮)，我们标记它
                    bg_std = float(orig_roi[bg_mask].std()) if np.any(bg_mask) else float(orig_roi.std())
                    is_solid_bg = bg_std < 10.0
                    
                    bboxes.append({
                        "bbox": [int(x), int(y), int(x + w), int(y + h)], # x1, y1, x2, y2
                        "text": text,
                        "conf": float(conf),
                        "w": int(w),
                        "h": int(h),
                        "mean_noise": mean_val,
                        "std_noise": std_val,
                        "orig_std": float(orig_roi.std()),
                        "is_solid_bg": is_solid_bg,
                        "fg_color": fg_hex,
                        "bg_color": bg_hex
                    })

            if len(bboxes) < 3:
                return DetectionResult(
                    self.name, prob_fake=0.0, verdict="real",
                    detail="文本数量过少，无法形成统计分布", dimension=self._dimension)

            # 4. 版面与语义畸变检测 (Layout Anomaly) & MAD 噪声分析
            # 计算全局字号中位数
            heights = [b["h"] for b in bboxes]
            median_h = np.median(heights)
            
            # 碰撞检测函数 (Standard IoU)
            def calculate_iou(box1, box2):
                x1_min, y1_min, x1_max, y1_max = box1
                x2_min, y2_min, x2_max, y2_max = box2
                inter_x_min = max(x1_min, x2_min)
                inter_y_min = max(y1_min, y2_min)
                inter_x_max = min(x1_max, x2_max)
                inter_y_max = min(y1_max, y2_max)
                inter_area = max(0, inter_x_max - inter_x_min) * max(0, inter_y_max - inter_y_min)
                if inter_area == 0:
                    return 0
                area1 = (x1_max - x1_min) * (y1_max - y1_min)
                area2 = (x2_max - x2_min) * (y2_max - y2_min)
                # 使用标准的 IoU 算法，避免小字体（如 +1）被大字体碰到边缘就报警
                return inter_area / (area1 + area2 - inter_area)

            # 使用 MAD (中位数绝对偏差) 寻找异常点 (过滤掉高亮块)
            valid_noises = [b["mean_noise"] for b in bboxes if not b["is_solid_bg"]]
            if not valid_noises:
                valid_noises = [b["mean_noise"] for b in bboxes]
                
            median_noise = np.median(valid_noises)
            mad_noise = np.median(np.abs(np.array(valid_noises) - median_noise))
            if mad_noise < 1e-5:
                mad_noise = 1e-5

            tampered_bboxes = []
            max_prob = 0.0
            anomaly_texts = []
            
            for i, b in enumerate(bboxes):

                # 计算底噪异常 Z-Score
                if b["is_solid_bg"]:
                    b["z_score"] = 0.0
                else:
                    b["z_score"] = float((b["mean_noise"] - median_noise) / mad_noise)
                    
                is_anomaly = False
                reason = ""
                prob = 0.0
                
                # 检查字号畸变 (>2.0倍中位数，对于日期、车次等字段如果字号过于夸张则报警)
                if b["h"] > median_h * 2.0 and median_h > 0 and len(b["text"]) > 4:
                    # 我们增加对文本长度的限制，避免单纯的 "15:27" 大字被抓，假日期 "2026.2.26" 长度较长
                    # 如果高度异常，且包含了明显的数字特征
                    if any(char.isdigit() for char in b["text"]):
                        is_anomaly = True
                        reason = f"字号畸变(H={b['h']})"
                        prob = 0.99
                
                # 检查版面碰撞
                if not is_anomaly:
                    for j, other in enumerate(bboxes):
                        if i == j:
                            continue
                        iou = calculate_iou(b["bbox"], other["bbox"])
                        # 标准 IoU > 0.15 意味着非常严重的物理重叠
                        if iou > 0.15: 
                            is_anomaly = True
                            reason = f"版面碰撞(IoU={iou:.2f})"
                            prob = 0.99
                            break
                            
                # 检查底噪异常 (将报警阈值提高到 3.5，避免高亮边缘引发的 Z=2.9 误报)
                if not is_anomaly and abs(b["z_score"]) > 3.5:
                    is_anomaly = True
                    reason = f"底噪断层(Z={b['z_score']:.1f})"
                    prob = min(0.99, 0.5 + abs(b["z_score"]) * 0.1)
                
                if is_anomaly:
                    if prob > max_prob:
                        max_prob = prob
                    
                    x1, y1, x2, y2 = b["bbox"]
                    final_bbox = None
                    
                    # 对"字号畸变"类异常，用连通域分析精确定位大字符的边界
                    if reason.startswith("字号畸变"):
                        try:
                            # 在 OCR bbox 周围扩展搜索区域（大字可能超出 OCR 框）
                            search_pad = 40
                            sy1 = max(0, y1 - search_pad)
                            sy2 = min(gray.shape[0], y2 + search_pad)
                            sx1 = max(0, x1)
                            sx2 = min(gray.shape[1], x2)
                            search_roi = gray[sy1:sy2, sx1:sx2]
                            
                            # 用固定阈值分离深色大字（大字号通常是深色/黑色文字）
                            _, dark_text = cv2.threshold(search_roi, 0, 255, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
                            kern = np.ones((3, 5), np.uint8)
                            dark_dilated = cv2.dilate(dark_text, kern, iterations=2)
                            
                            num_cc, _, cc_stats, _ = cv2.connectedComponentsWithStats(dark_dilated)
                            # 找高度 > 中位字号的大字符集群
                            large_parts = []
                            for ci in range(1, num_cc):
                                ch = cc_stats[ci, cv2.CC_STAT_HEIGHT]
                                ca = cc_stats[ci, cv2.CC_STAT_AREA]
                                if ch > median_h * 0.8 and ca > 200:
                                    cx = cc_stats[ci, cv2.CC_STAT_LEFT]
                                    cy_ = cc_stats[ci, cv2.CC_STAT_TOP]
                                    cw = cc_stats[ci, cv2.CC_STAT_WIDTH]
                                    large_parts.append((cx, cy_, cw, ch))
                            
                            if large_parts:
                                lx1 = min(p[0] for p in large_parts)
                                ly1 = min(p[1] for p in large_parts)
                                lx2 = max(p[0] + p[2] for p in large_parts)
                                ly2 = max(p[1] + p[3] for p in large_parts)
                                pad = 8
                                final_bbox = [
                                    int(max(0, sx1 + lx1 - pad)),
                                    int(max(0, sy1 + ly1 - pad)),
                                    int(min(gray.shape[1], sx1 + lx2 + pad)),
                                    int(min(gray.shape[0], sy1 + ly2 + pad)),
                                ]
                        except Exception as exc:
                            logger.debug("连通域精确定位失败，回退 OCR 原始 bbox: %s", exc)
                    
                    # 如果精确定位失败，回退到 OCR 原始 bbox
                    if final_bbox is None:
                        pad = 4
                        final_bbox = [
                            max(0, x1 - pad), max(0, y1 - pad),
                            min(gray.shape[1], x2 + pad), min(gray.shape[0], y2 + pad),
                        ]
                    
                    tampered_bboxes.append(final_bbox)
                    anomaly_texts.append(f"[{b['text']}]({reason})")
                    
                    # 记录实际特征，用于判断是否强制热力图颜色
                    b["force_heat"] = True

            bboxes_sorted = sorted(bboxes, key=lambda x: abs(x["z_score"]), reverse=True)
            top_scores_str = " ".join([f"[{b['text']}](Z={b['z_score']:.1f})" for b in bboxes_sorted[:5]])

            heatmap_url = None
            if tampered_bboxes:
                # 生成基于 Z-Score 的文本底噪热力图
                h, w = orig_img.shape[:2]
                mask = np.zeros((h, w), dtype=np.float32)
                # 只对精确定位后的异常区域画热力
                for tb in tampered_bboxes:
                    tx1, ty1, tx2, ty2 = tb
                    cv2.rectangle(mask, (tx1, ty1), (tx2, ty2), 1.0, -1)
                
                # 使用适度的平滑，避免中心热度被过度冲淡
                mask_blur = cv2.GaussianBlur(mask, (21, 21), 0)
                heatmap_color = cv2.applyColorMap((mask_blur * 255).astype(np.uint8), cv2.COLORMAP_JET)
                
                # 关键：以 mask_blur 作为 alpha 权重，只在有热度的地方叠加 JET 颜色，背景保留原图
                alpha = np.clip(mask_blur, 0, 1.0)[..., np.newaxis]
                # 0.7 的混合强度
                overlay = (orig_img * (1 - alpha * 0.7) + heatmap_color * (alpha * 0.7)).astype(np.uint8)
                
                # 直接在热力图上画红色 bbox 边框（后端像素级精确，零前端偏移）
                for tb in tampered_bboxes:
                    bx1, by1, bx2, by2 = tb
                    # 半透明红色填充
                    bbox_overlay = overlay.copy()
                    cv2.rectangle(bbox_overlay, (bx1, by1), (bx2, by2), (68, 68, 255), -1)
                    overlay = cv2.addWeighted(bbox_overlay, 0.15, overlay, 0.85, 0)
                    # 红色边框
                    cv2.rectangle(overlay, (bx1, by1), (bx2, by2), (68, 68, 255), 3)

                heatmap_dir = os.path.join(
                    os.path.dirname(os.path.abspath(__file__)), '..', '..', 'uploads', 'heatmaps')
                os.makedirs(heatmap_dir, exist_ok=True)
                filename = f"heatmap_ocrnoise_{os.path.basename(image_path)}"
                out_path = os.path.join(heatmap_dir, filename)
                cv2.imwrite(out_path, overlay)
                heatmap_url = f"/uploads/heatmaps/{filename}"

            ocr_layout = []
            for b in bboxes:
                ocr_layout.append({
                    "text": b["text"],
                    "w": b["w"],
                    "h": b["h"],
                    "bbox": b["bbox"],
                    "fg_color": b.get("fg_color", "#000000"),
                    "bg_color": b.get("bg_color", "#ffffff"),
                    "z_score": round(b.get("z_score", 0), 2)
                })

            if tampered_bboxes:
                return DetectionResult(
                    detector_name=self.name,
                    prob_fake=max_prob,
                    verdict="fake",
                    detail=f"发现 {len(tampered_bboxes)} 处异常文本！异常: {' '.join(anomaly_texts)}。最高Z: {top_scores_str}",
                    dimension=self._dimension,
                    heatmap_url=heatmap_url,
                    tampered_bboxes=tampered_bboxes,
                    region_evidence={"max_prob": max_prob, "tampered_area_ratio": 0.0, "ocr_layout": ocr_layout}
                )
            else:
                return DetectionResult(
                    detector_name=self.name,
                    prob_fake=0.1,
                    verdict="real",
                    detail=f"全文底噪一致，未见明显替换。Top Z: {top_scores_str}",
                    dimension=self._dimension,
                    region_evidence={"max_prob": 0.1, "tampered_area_ratio": 0.0, "ocr_layout": ocr_layout}
                )

        except Exception as e:
            import traceback
            traceback.print_exc()
            raise e
