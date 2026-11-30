"""PaddleOCR 字段裁剪模块（方案5 串行模式用）

使用 rapidocr_onnxruntime 对图片做整行 OCR 定位，按字段裁剪存盘返回 crop 列表。
未安装 rapidocr_onnxruntime 时返回空列表并日志告警，串行流程回退到整图检测。
"""
import os
import logging
import tempfile
import shutil
from typing import List, Dict

logger = logging.getLogger(__name__)

PAD_RATIO = 0.15
MIN_CROP_SIZE = 48

_ocr_instance = None


def _get_ocr():
    global _ocr_instance
    if _ocr_instance is not None:
        return _ocr_instance
    try:
        from rapidocr_onnxruntime import RapidOCR
        _ocr_instance = RapidOCR()
        logger.info("[PaddleOCRCrop] RapidOCR 初始化成功")
        return _ocr_instance
    except ImportError:
        logger.warning("[PaddleOCRCrop] rapidocr_onnxruntime 未安装，字段裁剪禁用")
        return None
    except Exception as e:
        logger.warning(f"[PaddleOCRCrop] RapidOCR 初始化失败: {e}")
        return None


def crop_image_fields(image_path: str, crops_dir: str = None) -> List[Dict]:
    """对图片做 OCR 定位 + 字段裁剪。

    返回 [{text, bbox, crop_path, conf}]，无 OCR 或失败时返回空列表。
    crops_dir 不指定时用临时目录（调用方负责清理）。
    """
    ocr = _get_ocr()
    if ocr is None:
        return []

    if not os.path.isfile(image_path):
        logger.warning(f"[PaddleOCRCrop] 图片不存在: {image_path}")
        return []

    from PIL import Image
    try:
        result, _elapse = ocr(image_path)
    except Exception as e:
        logger.warning(f"[PaddleOCRCrop] OCR 调用失败: {e}")
        return []

    if not result:
        return []

    try:
        pil_img = Image.open(image_path).convert("RGB")
    except Exception as e:
        logger.warning(f"[PaddleOCRCrop] 打开图片失败: {e}")
        return []

    img_w, img_h = pil_img.size

    # 准备 crops 目录
    tmp_dir = None
    if crops_dir is None:
        tmp_dir = tempfile.mkdtemp(prefix="paddle_crop_")
        crops_dir = tmp_dir
    else:
        os.makedirs(crops_dir, exist_ok=True)

    crops = []
    try:
        for idx, (box, text, conf) in enumerate(result):
            xs = [p[0] for p in box]
            ys = [p[1] for p in box]
            x1, y1, x2, y2 = min(xs), min(ys), max(xs), max(ys)
            w, h = x2 - x1, y2 - y1
            if w < 10 or h < 8:
                continue
            pad_x = int(w * PAD_RATIO)
            pad_y = int(h * PAD_RATIO)
            x1p = max(0, int(x1 - pad_x))
            y1p = max(0, int(y1 - pad_y))
            x2p = min(img_w, int(x2 + pad_x))
            y2p = min(img_h, int(y2 + pad_y))
            if (y2p - y1p) < MIN_CROP_SIZE or (x2p - x1p) < MIN_CROP_SIZE:
                continue
            crop = pil_img.crop((x1p, y1p, x2p, y2p))
            crop_file = os.path.join(crops_dir, f"crop_{idx:03d}.png")
            try:
                crop.save(crop_file)
            except Exception as e:
                logger.warning(f"[PaddleOCRCrop] crop 保存失败 idx={idx}: {e}")
                continue
            crops.append({
                "text": (text or "")[:100],
                "bbox": [x1p, y1p, x2p, y2p],
                "crop_path": crop_file,
                "conf": round(float(conf), 3) if conf is not None else 0.0,
            })
    except Exception:
        # 异常中断时清理本次创建的临时目录，避免泄漏；
        # 正常路径不在此清理（crop 文件还要给 AIDE 检测，由调用方 cleanup_crops 负责）
        if tmp_dir is not None:
            shutil.rmtree(tmp_dir, ignore_errors=True)
        raise

    return crops


def cleanup_crops(crops: List[Dict]):
    """清理 crop 临时文件及其目录。"""
    if not crops:
        return
    seen_dirs = set()
    for c in crops:
        p = c.get("crop_path")
        if p and os.path.isfile(p):
            try:
                os.remove(p)
                seen_dirs.add(os.path.dirname(p))
            except OSError:
                pass
    # 只清理空的临时目录（不清理用户指定目录）
    for d in seen_dirs:
        if d and d.startswith(tempfile.gettempdir()) and os.path.isdir(d):
            try:
                shutil.rmtree(d, ignore_errors=True)
            except OSError:
                pass
