"""
图像字段边界框定位器

在凭证/文档图像中精确定位指定字段区域的边界框。
支持单字段定位、批量定位、多页分页定位和长图切片定位。
"""

import asyncio
import base64
import io
import json
import logging
import re
from dataclasses import dataclass, field

from vl_client import VLClient

logger = logging.getLogger(__name__)


@dataclass
class LocateResult:
    """定位结果"""

    success: bool
    bbox: list[int] | None = None  # 单字段: [x1, y1, x2, y2]
    bboxes: dict[str, list[int]] = field(default_factory=dict)  # 批量: {field_name: [page, x1, y1, x2, y2]}
    error: str | None = None
    processing_time_ms: float = 0.0


def _format_field_value(val_str: str) -> str:
    """将字段值展平为搜索字符串，去除 JSON 嵌套"""
    try:
        parsed = json.loads(val_str)
        if isinstance(parsed, dict):
            return ", ".join([str(v) for v in parsed.values() if v])
        elif isinstance(parsed, list):
            return ", ".join([str(v) for v in parsed if v])
    except Exception:  # noqa: TRY302
        pass  # noqa: TRY301
    return val_str


def _build_batch_prompt(fields: dict[str, str]) -> str:
    """构造批量定位 Prompt"""
    fields_str = "\n".join([f"- {k}: {_format_field_value(v)}" for k, v in fields.items()])
    return (
        f"请在图像中精确定位以下所有字段区域的边界框。\n"
        f"待定位的字段名称与值如下：\n"
        f"{fields_str}\n\n"
        f"定位与坐标要求：\n"
        f"1. 框选范围应紧凑包围各个目标。\n"
        f"2. 使用千分制绝对坐标（像素坐标/图像尺寸×1000），范围0-1000。\n"
        f"3. 请输出这些字段的坐标，格式严格遵循 JSON，无需其他标记符或解释说明。\n"
        f"键必须为字段名称，值为坐标数组：\n"
        f'{{\n  "字段1": [x1, y1, x2, y2],\n  "字段2": [x1, y1, x2, y2]\n}}'
    )


def _build_single_prompt(field_name: str, field_value: str) -> str:
    """构造单字段定位 Prompt"""
    formatted_val = _format_field_value(field_value)
    return (
        f"请在图像中精确定位以下字段区域：\n"
        f"字段名称: {field_name}\n"
        f"字段内容: {formatted_val}\n\n"
        f"定位与坐标要求：\n"
        f"1. 框选范围应紧凑包围目标文字内容。\n"
        f"2. 使用千分制绝对坐标（像素坐标/图像尺寸×1000），范围0-1000。\n"
        f"3. 请输出该区域的坐标，格式严格遵循 JSON，无需其他多余字符：\n"
        f'{{"bbox": [x1, y1, x2, y2]}}'
    )


def parse_bbox_dict(text: str, expected_keys: set | None = None) -> dict[str, list[int]]:
    """
    从模型响应文本中解析 bbox 字典。

    兼容多种格式：
    - {"字段名": [x1, y1, x2, y2]}
    - {"字段名": {"bbox": [x1, y1, x2, y2]}}
    - {"字段名": {"bbox_2d": [x1, y1, x2, y2]}}
    """
    clean_text = text.replace("```json", "").replace("```", "").strip()
    data = None
    try:
        data = json.loads(clean_text)
    except Exception:
        match = re.search(r"\{.*\}", clean_text, re.DOTALL)
        if match:
            try:
                data = json.loads(match.group(0))
            except Exception:  # noqa: TRY302
                pass  # noqa: TRY301

    result = {}
    if not data or not isinstance(data, dict):
        return result

    for k, v in data.items():
        matched_key = k
        if expected_keys:
            for req_k in expected_keys:
                if k.startswith(req_k):
                    matched_key = req_k
                    break

        if isinstance(v, list) and len(v) == 4:
            result[matched_key] = [int(i) for i in v]
        elif isinstance(v, dict) and "bbox_2d" in v and len(v["bbox_2d"]) == 4:
            result[matched_key] = [int(i) for i in v["bbox_2d"]]
        elif isinstance(v, dict) and "bbox" in v and len(v["bbox"]) == 4:
            result[matched_key] = [int(i) for i in v["bbox"]]

    return result


def parse_single_bbox(text: str) -> list[int] | None:
    """从单字段模型响应中解析 bbox"""
    clean_text = text.replace("```json", "").replace("```", "").strip()

    # 尝试 JSON 解析
    try:
        data = json.loads(clean_text)
        if "bbox" in data and isinstance(data["bbox"], list) and len(data["bbox"]) == 4:
            return [int(i) for i in data["bbox"]]
        if "bbox_2d" in data and isinstance(data["bbox_2d"], list) and len(data["bbox_2d"]) == 4:
            return [int(i) for i in data["bbox_2d"]]
        # 也可能是直接返回 [x1, y1, x2, y2]
        if isinstance(data, list) and len(data) == 4:
            return [int(i) for i in data]
    except Exception:  # noqa: TRY302
        pass  # noqa: TRY301

    # 正则回退
    match = re.search(r'"(?:bbox|bbox_2d)"\s*:\s*\[\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*\]', text)
    if match:
        return [int(match.group(i)) for i in range(1, 5)]

    return None


class FieldLocator:
    """图像字段边界框定位器"""

    def __init__(
        self,
        api_key: str,
        base_url: str = "__YOUR_BASE_URL__",
        model: str = "__YOUR_MODEL_NAME__",
        timeout: int = 180,
        max_retries: int = 3,
        max_concurrent: int = 2,
    ):
        self.client = VLClient(api_key=api_key, base_url=base_url, timeout=timeout, max_retries=max_retries)
        self.model = model
        self.max_concurrent = max_concurrent

    # ========== 单字段定位 ==========

    async def locate_field(self, image_base64: str, field_name: str, field_value: str) -> LocateResult:
        """
        定位单个字段在图像中的 bbox。

        Args:
            image_base64: base64 编码的图片（可含 data:image 前缀）
            field_name: 字段名称
            field_value: 字段值

        Returns:
            LocateResult，包含 bbox [x1, y1, x2, y2]（千分制）
        """
        import time

        start_time = time.time()

        try:
            prompt = _build_single_prompt(field_name, field_value)

            # 清洗 base64
            b64_data = image_base64
            if "," in b64_data:
                b64_data = b64_data.split(",", 1)[1]

            response = await self.client.call_vision_model(
                model=self.model, image_base64=b64_data, prompt=prompt, max_tokens=256, temperature=0.1
            )

            response_text = self.client.parse_model_response(response)
            bbox = parse_single_bbox(response_text)

            if not bbox:
                return LocateResult(
                    success=False,
                    error=f"未能在模型响应中解析出坐标: {response_text}",
                    processing_time_ms=(time.time() - start_time) * 1000,
                )

            return LocateResult(success=True, bbox=bbox, processing_time_ms=(time.time() - start_time) * 1000)

        except Exception as e:
            return LocateResult(success=False, error=str(e), processing_time_ms=(time.time() - start_time) * 1000)

    # ========== 批量字段定位 ==========

    async def locate_all_fields(self, images: list[str], fields: dict[str, str]) -> LocateResult:
        """
        批量定位所有字段的 bbox。

        支持多页凭证：每页独立调用 VL 模型，自动分页定位 + 多候选验证去重。
        支持长图切片：超高/超宽图像自动切片后映射回全局坐标。

        Args:
            images: base64 编码的图片列表（单页或多页）
            fields: 字段名到字段值的映射

        Returns:
            LocateResult，bboxes 格式为 {field_name: [page_index, x1, y1, x2, y2]}
        """
        import time

        start_time = time.time()

        try:
            if not images:
                return LocateResult(success=False, error="无图片数据")
            if not fields:
                return LocateResult(success=False, error="无字段数据")

            # 清洗所有 base64
            clean_images = []
            for img in images:
                b64 = img
                if "," in b64:
                    b64 = b64.split(",", 1)[1]
                clean_images.append(b64)

            # 第一轮：逐页定位，收集候选
            pages_results = await asyncio.gather(
                *[self._process_single_page(idx, img, fields) for idx, img in enumerate(clean_images)],
                return_exceptions=True,
            )

            # 收集每个字段的候选
            field_page_candidates: dict[str, list[dict]] = {}
            for page_idx, res in enumerate(pages_results):
                if isinstance(res, Exception):
                    logger.error(f"第 {page_idx} 页处理失败: {res}")
                    continue
                for fld, bbox in res.items():
                    if fld not in field_page_candidates:
                        field_page_candidates[fld] = []
                    if len(bbox) == 4:
                        field_page_candidates[fld].append(
                            {"page_idx": page_idx, "bbox": bbox, "img_b64": clean_images[page_idx]}
                        )

            # 第二轮：多候选验证 & 合并
            merged_bboxes = {}
            for field_name, candidates in field_page_candidates.items():
                if len(candidates) == 1:
                    c = candidates[0]
                    merged_bboxes[field_name] = [c["page_idx"]] + c["bbox"]
                elif len(candidates) > 1:
                    field_value = fields.get(field_name, "")
                    best_candidate = None
                    best_score = -1

                    for c in candidates:
                        score = await self.validate_field_location(c["img_b64"], field_name, field_value, c["bbox"])
                        if score > best_score:
                            best_score = score
                            best_candidate = c

                    if best_candidate and best_score > 0:
                        merged_bboxes[field_name] = [best_candidate["page_idx"]] + best_candidate["bbox"]
                    elif candidates:
                        merged_bboxes[field_name] = [candidates[0]["page_idx"]] + candidates[0]["bbox"]

            return LocateResult(
                success=True, bboxes=merged_bboxes, processing_time_ms=(time.time() - start_time) * 1000
            )

        except Exception as e:
            return LocateResult(success=False, error=str(e), processing_time_ms=(time.time() - start_time) * 1000)

    # ========== 内部方法 ==========

    async def _process_single_page(
        self, page_idx: int, img_b64: str, search_fields: dict[str, str]
    ) -> dict[str, list[int]]:
        """处理单个页面，定位指定字段子集的 bbox"""
        if not search_fields:
            return {}

        page_prompt = (
            f"请在当前页面图像中精确定位以下字段区域的边界框。\n"
            f"注意：这些字段应该存在于当前页面中。如果某个字段确实不在当前页面，请返回空坐标或省略该字段。\n"
            f"待定位的字段名称与值如下：\n"
            f"{chr(10).join([f'- {k}: {_format_field_value(v)}' for k, v in search_fields.items()])}\n\n"
            f"定位与坐标要求：\n"
            f"1. 框选范围应紧凑包围各个目标。\n"
            f"2. 使用千分制绝对坐标（像素坐标/图像尺寸×1000），范围0-1000。\n"
            f"3. 请输出这些字段的坐标，格式严格遵循 JSON，无需其他标记符或解释说明。\n"
            f'{{\n  "字段1": [x1, y1, x2, y2],\n  "字段2": [x1, y1, x2, y2]\n}}'
        )

        # 读取图像尺寸判断是否需要切片
        try:
            from PIL import Image

            img_bytes = base64.b64decode(img_b64)
            img = Image.open(io.BytesIO(img_bytes))
            width, height = img.size
            aspect_ratio = height / width
        except Exception:
            # 无法读取尺寸时走正常流式提取
            width, height = 1000, 1000
            aspect_ratio = 1.0
            img = None

        final_bboxes = {}

        # 判断是否需要切片（宽高比 > 3.0 或 > 1.3 时切片）
        if img and (aspect_ratio > 3.0 or width / height > 3.0):
            num_slices = max(2, int(aspect_ratio / 1.5)) if aspect_ratio > 1.3 else 1
            if num_slices > 1:
                slice_height = height // num_slices
                slices = []
                for i in range(num_slices):
                    top = i * slice_height
                    bottom = (i + 1) * slice_height if i < num_slices - 1 else height
                    slice_img = img.crop((0, top, width, bottom))
                    if slice_img.mode in ("RGBA", "P"):
                        slice_img = slice_img.convert("RGB")
                    buf = io.BytesIO()
                    slice_img.save(buf, format="JPEG")
                    slice_b64 = base64.b64encode(buf.getvalue()).decode()
                    slices.append({"b64": slice_b64, "top": top, "height": bottom - top})

                sem = asyncio.Semaphore(self.max_concurrent)

                async def _fetch_slice(s):
                    async with sem:
                        response_text = ""
                        async for chunk in self.client.call_vision_model_stream(
                            model=self.model,
                            image_base64=s["b64"],
                            prompt=page_prompt,
                            max_tokens=2048,
                            temperature=0.1,
                        ):
                            response_text += chunk
                        return self.client.parse_model_response({"choices": [{"message": {"content": response_text}}]})

                slice_tasks = [_fetch_slice(s) for s in slices]
                results = await asyncio.gather(*slice_tasks, return_exceptions=True)

                for idx, res in enumerate(results):
                    if isinstance(res, Exception):
                        continue
                    slice_text = res
                    slice_bboxes = parse_bbox_dict(slice_text, set(search_fields.keys()))

                    s_top = slices[idx]["top"]
                    s_h = slices[idx]["height"]
                    for fld_name, bbox in slice_bboxes.items():
                        if len(bbox) != 4 or bbox == [0, 0, 0, 0]:
                            continue
                        # 将切片坐标映射回全局坐标
                        abs_y1 = bbox[1] / 1000.0 * s_h + s_top
                        abs_y2 = bbox[3] / 1000.0 * s_h + s_top
                        global_y1 = max(0, min(1000, int((abs_y1 / height) * 1000)))
                        global_y2 = max(0, min(1000, int((abs_y2 / height) * 1000)))
                        mapped_bbox = [bbox[0], global_y1, bbox[2], global_y2]

                        if fld_name in final_bboxes:
                            old_bbox = final_bboxes[fld_name]
                            if (mapped_bbox[3] - mapped_bbox[1]) > (old_bbox[3] - old_bbox[1]):
                                final_bboxes[fld_name] = mapped_bbox
                        else:
                            final_bboxes[fld_name] = mapped_bbox
        else:
            # 正常比例图像，流式提取
            response_text = ""
            async for chunk in self.client.call_vision_model_stream(
                model=self.model, image_base64=img_b64, prompt=page_prompt, max_tokens=2048, temperature=0.1
            ):
                response_text += chunk
            final_bboxes = parse_bbox_dict(response_text, set(search_fields.keys()))

        if img is not None:
            img.close()
        return final_bboxes

    async def validate_field_location(self, img_b64: str, field_name: str, field_value: str, bbox: list[int]) -> float:
        """
        验证指定 bbox 区域是否包含预期的字段值。

        裁剪 bbox 区域调用 VLM 二次验证，返回置信度 (0 或 1)。
        """
        try:
            from PIL import Image

            img_bytes = base64.b64decode(img_b64)
            with Image.open(io.BytesIO(img_bytes)) as img:
                width, height = img.size

                x1 = int(bbox[0] / 1000 * width)
                y1 = int(bbox[1] / 1000 * height)
                x2 = int(bbox[2] / 1000 * width)
                y2 = int(bbox[3] / 1000 * height)

                cropped = img.crop((x1, y1, x2, y2))
                buf = io.BytesIO()
                cropped.save(buf, format="JPEG")
                cropped_b64 = base64.b64encode(buf.getvalue()).decode()

            validate_prompt = (
                f"请检查这张图片区域是否包含以下字段信息：\n"
                f"字段名：{field_name}\n"
                f"预期值：{field_value}\n\n"
                f'如果该区域确实包含该字段的值，请回答"YES"。\n'
                f'如果不匹配，请回答"NO"。\n'
                f"只回答YES或NO，不要其他解释。"
            )

            response = await self.client.call_vision_model(
                model=self.model, image_base64=cropped_b64, prompt=validate_prompt, max_tokens=10, temperature=0.1
            )

            answer = self.client.parse_model_response(response).strip().upper()
            return 1.0 if "YES" in answer else 0.0

        except Exception as e:
            logger.warning(f"验证失败 {field_name}: {e}")
            return 0.0
