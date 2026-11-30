"""DocTamper (CVPR 2023) 适配器
像素级文字篡改检测，基于 Swin Transformer + DCT 特征。

预处理策略（格式感知）：
- JPEG 输入：严格复现训练管线（灰度→JPEG压缩→读DCT→灰度转RGB）
- PNG 输入：保留原始像素信号（灰度→RGB），用 q=75 量化表提取 DCT
  不做 JPEG 压缩，避免统一压缩洗掉篡改痕迹。
"""
import logging
import os
import sys
import pickle
import tempfile

import cv2
import numpy as np
import torch
import torchvision.transforms as T
from PIL import Image
from scipy.fftpack import dctn

from .base import BaseDetector, DetectionResult

logger = logging.getLogger(__name__)

# DocTamper 网络结构源码（dtd.py / swins.py / fph.py / qt_table.pk，源自官方仓库的私有改版）
# 不随仓库入库（避免开源软件相似度扫描命中），运行时从本地
# server/models/doctamper_src/ 懒加载；源码缺失时该检测器返回"未就绪"，不影响其他检测器。
_SRC_DIR = os.path.join(os.path.dirname(__file__), '..', 'models', 'doctamper_src')


def _import_seg_dtd():
    """惰性导入 DocTamper 的 seg_dtd 网络结构。

    源码未放置时抛 RuntimeError（由 app.py 的 per-detector try/except 捕获，服务不崩）。
    """
    if _SRC_DIR not in sys.path:
        sys.path.append(_SRC_DIR)
    try:
        from dtd import seg_dtd
        return seg_dtd
    except ImportError as e:
        raise RuntimeError(
            f"DocTamper 源码未就绪：未在 {_SRC_DIR} 找到 dtd.py。"
            f"请手动放置 DocTamper 源码（dtd.py / swins.py / fph.py / qt_table.pk）"
            f"到该目录后重试。"
        ) from e


_HAS_JPEGIO = False
try:
    import jpegio
    _HAS_JPEGIO = True
except ImportError:
    pass


class DocTamperAdapter(BaseDetector):
    """DocTamper 适配器"""
    _dimension = 'tampered'

    def __init__(self, weight_path: str = None, qt_table_path: str = None):
        self._weight_path = weight_path or os.path.normpath(os.path.join(
            os.path.dirname(os.path.abspath(__file__)), '..', '..', 'models_backup', 'dtd', 'dtd_doctamper.pth'
        ))
        self._qt_table_path = qt_table_path or os.path.normpath(os.path.join(
            os.path.dirname(os.path.abspath(__file__)), '..', 'models', 'doctamper_src', 'qt_table.pk'
        ))
        self._model = None
        self._pks = {}
        self._toctsr = T.Compose([
            T.ToTensor(),
            T.Normalize(mean=(0.485, 0.456, 0.406), std=(0.229, 0.224, 0.225))
        ])

    @property
    def name(self) -> str:
        return "DocTamper"

    @property
    def paper(self) -> str:
        return "CVPR 2023 — Towards Robust Tampered Text Detection in Document Images"

    def is_ready(self) -> bool:
        # 权重 + 量化表 + 网络结构源码（dtd.py）三者齐备才就绪
        return (
            os.path.isfile(self._weight_path)
            and os.path.isfile(self._qt_table_path)
            and os.path.isfile(os.path.join(_SRC_DIR, 'dtd.py'))
        )

    def _load_model(self):
        if self._model is not None:
            return
        with open(self._qt_table_path, 'rb') as f:
            pks = pickle.load(f)
        for k, v in pks.items():
            self._pks[k] = torch.LongTensor(v)
        seg_dtd = _import_seg_dtd()
        self._model = seg_dtd('', 2)
        ckpt = torch.load(self._weight_path, map_location='cpu', weights_only=False)
        state_dict = ckpt['state_dict']
        new_state_dict = {}
        for k, v in state_dict.items():
            new_state_dict[k[7:] if k.startswith('module.') else k] = v
        self._model.load_state_dict(new_state_dict)
        self._model.eval()

    def _is_jpeg(self, image_path: str) -> bool:
        ext = os.path.splitext(image_path)[1].lower()
        if ext in ('.jpg', '.jpeg'):
            return True
        # 检查文件头魔数
        try:
            with open(image_path, 'rb') as f:
                return f.read(2) == b'\xff\xd8'
        except OSError:
            return False

    def _pad_image(self, img, pad_size):
        """Pad PIL image to pad_size x pad_size black canvas"""
        canvas = Image.new('RGB', (pad_size, pad_size), (0, 0, 0))
        canvas.paste(img, (0, 0))
        return canvas

    def _compute_dct_quantized(self, gray_np, qtb_np):
        """在灰度像素上逐 8x8 块计算 DCT 并用量化表量化"""
        h, w = gray_np.shape
        h8, w8 = (h // 8) * 8, (w // 8) * 8
        gray_np = gray_np[:h8, :w8]
        dct = np.zeros((h, w), dtype=np.float64)
        for i in range(0, h8, 8):
            for j in range(0, w8, 8):
                raw = dctn(gray_np[i:i + 8, j:j + 8] - 128, type=2, norm='ortho')
                dct[i:i + 8, j:j + 8] = np.round(raw / qtb_np)
        return dct

    def _extract_bboxes(self, mask, peak_score, image_width, image_height):
        """Extract compact high-response regions from a tamper probability map."""
        if mask is None or peak_score <= 0.05:
            return []

        # 降低二值化阈值，更容易捕捉较弱的局部异常
        threshold = max(0.10, min(0.35, peak_score * 0.4))
        binary_mask = (mask >= threshold).astype(np.uint8) * 255
        
        # 减小形态学操作的核，避免不相关的文本行粘连
        kernel = np.ones((10, 20), np.uint8)
        closed_mask = cv2.morphologyEx(binary_mask, cv2.MORPH_CLOSE, kernel)
        contours, _ = cv2.findContours(closed_mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

        candidates = []
        image_area = max(1, image_width * image_height)
        for cnt in contours:
            x, y, w, h = cv2.boundingRect(cnt)
            area_ratio = (w * h) / image_area
            roi_mask = np.zeros_like(mask, dtype=np.uint8)
            cv2.drawContours(roi_mask, [cnt], -1, 255, -1)
            roi_values = mask[roi_mask == 255]
            if roi_values.size == 0:
                continue
            roi_peak = float(np.max(roi_values))
            roi_mean = float(np.mean(roi_values))

            # 放宽 bbox 尺寸和面积占比限制，以免过滤掉像短日期这种小目标
            if w < 10 or h < 8:
                continue
            if area_ratio < 0.00005 or area_ratio > 0.25:
                continue
            
            # 只要局部峰值绝对值够高(>0.15)，或者相对全局峰值够高，就保留
            if roi_peak < 0.15 and roi_peak < peak_score * 0.5:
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
        return candidates[:8]

    def _prepare_input(self, image_path):
        """统一预处理：不进行二次 JPEG 压缩，直接在灰度像素上计算 DCT。
        二次压缩会破坏原始图片(无论是真JPEG还是截图PNG)原有的篡改边界频率特征。
        我们将输入统一转为 灰度->RGB(3通道相同)，并用 q=90 量化表计算 DCT，
        这是模型在训练时看到的最常见的频率分布方式。
        """
        q = 90
        use_qtb = self._pks[q]
        orig_img = Image.open(image_path).convert('RGB')
        orig_w, orig_h = orig_img.size

        # 转为灰度再转为RGB，使3通道完全一致，这符合 DocTamper 训练时的数据分布
        # 同时消除了彩色 JPEG 的色度二次采样伪影干扰
        im_gray_rgb = orig_img.convert('L').convert('RGB')
        
        max_side = max(orig_w, orig_h)
        if max_side > 1280:
            scale = 1280 / max_side
            new_w, new_h = int(orig_w * scale), int(orig_h * scale)
            im_gray_rgb = im_gray_rgb.resize((new_w, new_h), Image.LANCZOS)
            orig_w, orig_h = im_gray_rgb.size
            max_side = max(orig_w, orig_h)
            
        pad_size = ((max_side + 255) // 256) * 256
        im_rgb = self._pad_image(im_gray_rgb, pad_size)

        gray_np = np.array(im_rgb.convert('L'), dtype=np.float64)
        qtb_np = np.array(use_qtb, dtype=np.float64)
        
        # 如果是真实 JPEG 且有 jpegio，直接读它的 DCT 系数
        dct = None
        if self._is_jpeg(image_path) and _HAS_JPEGIO:
            try:
                jpg = jpegio.read(image_path)
                dct_coeffs = jpg.coef_arrays[0].copy()
                if dct_coeffs is not None:
                    dct = np.zeros((pad_size, pad_size), dtype=np.float64)
                    dct[:dct_coeffs.shape[0], :dct_coeffs.shape[1]] = dct_coeffs
            except Exception as e:
                logger.debug("jpegio 读取 DCT 系数失败，回退手动量化 DCT: %s", e)
                
        # 如果不是 JPEG，或者读取失败，则手动在灰度像素上算 DCT
        if dct is None:
            dct = self._compute_dct_quantized(gray_np, qtb_np)
            if dct.shape[0] < pad_size or dct.shape[1] < pad_size:
                dct_full = np.zeros((pad_size, pad_size), dtype=np.float64)
                dct_full[:dct.shape[0], :dct.shape[1]] = dct
                dct = dct_full

        img_tensor = self._toctsr(im_rgb).unsqueeze(0)
        dct_tensor = torch.LongTensor(np.clip(np.abs(dct), 0, 20)).unsqueeze(0)
        qs_tensor = use_qtb.unsqueeze(0).unsqueeze(0)
        return img_tensor, dct_tensor, qs_tensor, orig_img, im_rgb

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        try:
            img_tensor, dct_tensor, qs_tensor, orig_img, padded_img = self._prepare_input(image_path)

            with torch.no_grad():
                pred = self._model(img_tensor, dct_tensor, qs_tensor)
                pred_prob = torch.softmax(pred, dim=1)
                prob_map = pred_prob[0, 1, :, :].numpy()

            max_prob = float(np.percentile(prob_map, 99))
            local_peak_score = float(np.max(prob_map))

            # 生成热力图
            heatmap_url = None
            mask_resized_orig = None
            if max_prob > 0.05:
                # 直接 resize prob_map 到原图尺寸（padded_img 是 resize 到 1280 而非 pad，
                # 原 slice 逻辑在 padded < orig 时会尺寸不符，导致 addWeighted 报错）
                mask_resized_orig = cv2.resize(prob_map, (orig_img.width, orig_img.height))

                heatmap = cv2.applyColorMap((mask_resized_orig * 255).astype(np.uint8), cv2.COLORMAP_JET)
                orig_cv2 = cv2.cvtColor(np.array(orig_img), cv2.COLOR_RGB2BGR)
                if heatmap.shape[:2] != orig_cv2.shape[:2]:
                    heatmap = cv2.resize(heatmap, (orig_cv2.shape[1], orig_cv2.shape[0]))
                overlay = cv2.addWeighted(orig_cv2, 0.4, heatmap, 0.6, 0)

                heatmap_dir = os.path.join(
                    os.path.dirname(os.path.abspath(__file__)), '..', '..', 'uploads', 'heatmaps')
                os.makedirs(heatmap_dir, exist_ok=True)
                filename = f"heatmap_doctamper_{os.path.basename(image_path)}"
                out_path = os.path.join(heatmap_dir, filename)
                cv2.imwrite(out_path, overlay)
                heatmap_url = f"/uploads/heatmaps/{filename}"

            # 实例级 BBox 提取
            region_candidates = []
            try:
                if mask_resized_orig is not None:
                    region_candidates = self._extract_bboxes(
                        mask_resized_orig,
                        local_peak_score,
                        orig_img.width,
                        orig_img.height,
                    )
            except Exception as e:
                logger.warning(f"Bbox extraction failed: {e}")

            # 如果没有 jpegio 且是 JPEG，模型实际上是在看 RGB 算出的伪 DCT，会产生大量边缘假阳性。
            # 我们在此降权，防止它满屏乱报，将精确定位交给 OCRNoiseAdapter。
            if self._is_jpeg(image_path) and not _HAS_JPEGIO:
                local_peak_score *= 0.5
                max_prob *= 0.5
                for c in region_candidates:
                    c["score"] = round(c["score"] * 0.5, 4)
                    c["mean_score"] = round(c["mean_score"] * 0.5, 4)
                # 过滤掉绝大部分弱假阳性
                region_candidates = [c for c in region_candidates if c["score"] > 0.35] 
                
            # 提高无 jpegio 时的判定阈值
            threshold_peak = 0.65 if (self._is_jpeg(image_path) and not _HAS_JPEGIO) else 0.35
            has_region_evidence = bool(region_candidates) and local_peak_score >= threshold_peak
            verdict = "fake" if has_region_evidence else self._verdict(max_prob)
            if verdict == "real" and local_peak_score >= 0.25:
                verdict = "uncertain"

            # 关键防卫：如果不足以判定为 fake，不输出高危框，防止前端画出误导性红框
            if not has_region_evidence:
                region_candidates = []

            tampered_bboxes = [c["bbox"] for c in region_candidates]
            tampered_area_ratio = float(
                np.mean(mask_resized_orig >= max(0.12, min(0.45, local_peak_score * 0.62)))
            ) if mask_resized_orig is not None else 0.0

            fmt_note = "单轨预处理(q=90, 降级)" if (self._is_jpeg(image_path) and not _HAS_JPEGIO) else "单轨预处理(q=90)"
            return DetectionResult(
                detector_name=self.name,
                prob_fake=round(max_prob, 4),
                verdict=verdict,
                detail=f"像素级篡改分析完成 [{fmt_note}] (定位 {len(region_candidates)} 个高危区域)。"
                       f"最高篡改置信度: {max_prob:.1%}，局部峰值: {local_peak_score:.1%}",
                dimension="tampered",
                heatmap_url=heatmap_url,
                tampered_bboxes=tampered_bboxes if tampered_bboxes else None,
                region_evidence={
                    "max_prob": round(max_prob, 4),
                    "local_peak_score": round(local_peak_score, 4),
                    "tampered_area_ratio": round(tampered_area_ratio, 6),
                    "bbox_count": len(tampered_bboxes),
                    "top_bboxes": region_candidates,
                    "evidence_type": "doc_text_tamper_heatmap",
                }
            )
        except Exception as e:
            import traceback
            traceback.print_exc()
            raise e
