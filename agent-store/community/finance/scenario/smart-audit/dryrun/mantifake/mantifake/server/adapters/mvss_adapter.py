import logging
import os
import time

import cv2
import numpy as np
import torch

from detectors.mvss.models import MVSSNet, MVSSNetSimplified, TamperingResult
from .base import BaseDetector, DetectionResult

logger = logging.getLogger(__name__)


class MVSSAdapter(BaseDetector):
    def __init__(self, model_path=None, device="auto", confidence_threshold=0.5, resize=320, settings=None):
        if device == "auto":
            self.device = torch.device(
                "cuda" if torch.cuda.is_available() else "mps" if torch.backends.mps.is_available() else "cpu")
        else:
            self.device = torch.device(device)

        logger.info(f"MVSS-Net 使用设备: {self.device}")

        self.confidence_threshold = confidence_threshold
        self.resize = resize
        # 接收 effective_settings dict（由调用方传入），避免直接读盘 settings.json
        self._settings = settings if isinstance(settings, dict) else {}

        if model_path is None:
            model_path = os.path.join(
                os.path.dirname(os.path.dirname(__file__)), "..", "models_backup", "mvss", "mvssnet.pth")
            
        self.model_path = model_path
        self.model = None
        self._load_model()
        
    @property
    def name(self):
        return "MVSS-Net (Tampering)"
        
    @property
    def paper(self):
        return "MVSS-Net: Multi-View Multi-Scale Supervised Networks for Image Manipulation Detection"
        
    def is_ready(self):
        return self.model is not None
        
    def _load_model(self):
        if not os.path.exists(self.model_path):
            logger.warning(f"MVSS-Net 权重未找到: {self.model_path}，将加载随机权重的简化版模型")
            self.model = MVSSNetSimplified(pretrained=False)
            self.model.to(self.device)
            self.model.eval()
            return
            
        try:
            logger.info("加载 MVSS-Net 完整双 Backbone 模型...")
            self.model = MVSSNet(pretrained=False)
            checkpoint = torch.load(self.model_path, map_location=self.device)
            self.model.load_state_dict(checkpoint, strict=False)
            self.model.to(self.device)
            self.model.eval()
            logger.info("MVSS-Net 完整模型加载成功")
        except Exception as e:
            logger.error(f"加载 MVSS-Net 失败: {e}，将回退到简化版")
            self.model = MVSSNetSimplified(pretrained=False)
            self.model.to(self.device)
            self.model.eval()
            
    def _preprocess(self, image_path):
        img = cv2.imread(image_path)
        if img is None:
            raise ValueError(f"无法读取图片: {image_path}")
            
        img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
        h, w = img.shape[:2]
        scale = self.resize / max(h, w)
        new_h, new_w = int(h * scale), int(w * scale)
        img = cv2.resize(img, (new_w, new_h))
        
        img = img.astype(np.float32) / 255.0
        img = (img - np.array([0.485, 0.456, 0.406])) / np.array([0.229, 0.224, 0.225])
        img = img.transpose(2, 0, 1)
        tensor = torch.from_numpy(img).unsqueeze(0).float().to(self.device)
        return tensor, (h, w)

    def _extract_bboxes(self, mask, image_width, image_height):
        peak_score = float(np.max(mask)) if mask is not None else 0.0
        if mask is None or peak_score <= 0:
            return []

        threshold = max(0.18, min(0.55, peak_score * 0.72))
        binary_mask = (mask >= threshold).astype(np.uint8) * 255
        kernel = np.ones((13, 29), np.uint8)
        closed_mask = cv2.morphologyEx(binary_mask, cv2.MORPH_CLOSE, kernel)
        contours, _ = cv2.findContours(closed_mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

        candidates = []
        image_area = max(1, image_width * image_height)
        for cnt in contours:
            x, y, w, h = cv2.boundingRect(cnt)
            area_ratio = (w * h) / image_area
            if w < 14 or h < 8:
                continue
            if area_ratio < 0.00012 or area_ratio > 0.16:
                continue

            roi_mask = np.zeros_like(mask, dtype=np.uint8)
            cv2.drawContours(roi_mask, [cnt], -1, 255, -1)
            roi_values = mask[roi_mask == 255]
            if roi_values.size == 0:
                continue
            roi_peak = float(np.max(roi_values))
            roi_mean = float(np.mean(roi_values))
            if roi_peak < max(0.24, peak_score * 0.82):
                continue

            pad = 6
            candidates.append({
                "bbox": [
                    max(0, int(x - pad)),
                    max(0, int(y - pad)),
                    min(image_width, int(x + w + pad)),
                    min(image_height, int(y + h + pad)),
                ],
                "score": round(roi_peak, 4),
                "mean_score": round(roi_mean, 4),
                "area_ratio": round(area_ratio, 6),
            })

        candidates.sort(key=lambda c: (c["score"], c["area_ratio"]), reverse=True)
        return candidates[:5]
        
    def detect(self, image_path: str) -> DetectionResult:
        if self.model is None:
            return DetectionResult(
                detector_name="MVSS-Net (Tampering)",
                prob_fake=0.0,
                verdict="error",
                detail="模型权重未加载",
                dimension="tampered"
            )
            
        try:
            tensor, original_size = self._preprocess(image_path)
            
            with torch.no_grad():
                mask, _ = self.model(tensor)
                
            mask_np = mask.squeeze().cpu().numpy()
            mask_resized = cv2.resize(mask_np, (original_size[1], original_size[0]))
            
            # 判断逻辑：提取 Heatmap 中最高区域作为嫌疑度，而不是算平均
            # 因为篡改通常是局部的
            peak_confidence = float(np.percentile(mask_np, 99)) # 取 99% 分位数作为最高嫌疑
            local_peak_score = float(np.max(mask_np))
            
            # 计算篡改区域占比
            mask_binary = (mask_np > self.confidence_threshold).astype(np.uint8)
            tampered_ratio = float(mask_binary.sum() / mask_binary.size)
            region_candidates = self._extract_bboxes(mask_resized, original_size[1], original_size[0])
            has_region_evidence = bool(region_candidates) and local_peak_score >= 0.28
            
            # 综合嫌疑度
            final_prob = min(peak_confidence, 1.0)
            
            # 读取可配置的假阳性阈值（从构造函数注入的 effective_settings 取，不读盘）
            max_ratio = 0.15
            try:
                if self._settings:
                    max_ratio = float(self._settings.get('mvss_max_tampered_ratio', 0.15))
            except (TypeError, ValueError) as exc:
                logger.warning("mvss_max_tampered_ratio 配置无效，使用默认值 0.15: %s", exc)

            # 过滤全局假阳性 (PDF转JPG带来的全图高频噪点)
            # 真实的局部篡改（改金额、改名字）占全图面积极小（通常 < 5%）。
            # 如果异常面积占比过大（例如 > max_ratio），说明是全局性的压缩伪影或底纹被破坏。
            if tampered_ratio > max_ratio and not has_region_evidence:
                verdict = "real"
                final_prob = min(final_prob, 0.1)  # 压低嫌疑度
                detail = (f"大面积噪声异常 (占比 {tampered_ratio*100:.1f}%)，超过当前设定的全局假阳性阈值({max_ratio*100:.1f}%)，"
                          f"符合全图压缩/格式转换特征，排除局部篡改嫌疑")
            elif has_region_evidence:
                verdict = "fake"
                final_prob = max(final_prob, min(local_peak_score, 1.0))
                detail = (f"检测到局部高响应区域，峰值篡改嫌疑 {local_peak_score*100:.1f}%，定位 {len(region_candidates)} 个候选区域，"
                          f"异常区域占比 {tampered_ratio*100:.2f}%")
            elif final_prob > 0.6 and tampered_ratio > 0.001:
                verdict = "fake"
                detail = f"检测到局部异常，峰值篡改嫌疑 {final_prob*100:.1f}%，异常区域占比 {tampered_ratio*100:.2f}%"
            elif final_prob > 0.3:
                verdict = "uncertain"
                detail = f"局部边缘或噪声存在轻微异常 ({final_prob*100:.1f}%)，建议人工核验"
            else:
                verdict = "real"
                detail = "未发现明显的 PS 或拼接痕迹"
                
            heatmap_url = None
            if final_prob > 0.05: # 只有异常概率稍高时才生成热力图，避免全是蓝色的图占用空间
                try:
                    # Resize mask back to original_size (W, H)
                    # Normalize to 0-255
                    mask_norm = np.clip(mask_resized * 255, 0, 255).astype(np.uint8)
                    # Apply color map
                    heatmap = cv2.applyColorMap(mask_norm, cv2.COLORMAP_JET)
                    
                    # Load original image
                    orig_img = cv2.imread(image_path)
                    if orig_img is not None:
                        # Blend original with heatmap
                        blended = cv2.addWeighted(orig_img, 0.6, heatmap, 0.4, 0)
                        
                        # Save to uploads directory
                        heatmap_dir = os.path.join(
                            os.path.dirname(os.path.dirname(os.path.dirname(
                                os.path.abspath(__file__)))), 'uploads', 'heatmaps')
                        os.makedirs(heatmap_dir, exist_ok=True)
                        heatmap_filename = f"heatmap_mvss_{os.path.basename(image_path)}"
                        heatmap_path = os.path.join(heatmap_dir, heatmap_filename)
                        cv2.imwrite(heatmap_path, blended)
                        heatmap_url = f"/uploads/heatmaps/{heatmap_filename}"
                except Exception as ex:
                    logger.warning(f"生成热力图失败: {ex}")

            return DetectionResult(
                detector_name="MVSS-Net (Tampering)",
                prob_fake=final_prob,
                verdict=verdict,
                detail=detail,
                dimension="tampered",
                heatmap_url=heatmap_url,
                tampered_bboxes=[c["bbox"] for c in region_candidates] if region_candidates else None,
                region_evidence={
                    "max_prob": round(peak_confidence, 4),
                    "local_peak_score": round(local_peak_score, 4),
                    "tampered_area_ratio": round(tampered_ratio, 6),
                    "bbox_count": len(region_candidates),
                    "top_bboxes": region_candidates,
                    "evidence_type": "mvss_local_heatmap",
                    "global_noise_filtered": tampered_ratio > max_ratio and not has_region_evidence,
                }
            )
            
        except Exception as e:
            logger.error(f"MVSS-Net 检测异常: {e}")
            raise e
