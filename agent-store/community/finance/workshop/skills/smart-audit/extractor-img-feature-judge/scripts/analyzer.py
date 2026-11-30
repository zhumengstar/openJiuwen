#!/usr/bin/env python3
"""
图像特征维度分析和元素等级判断模块

功能：
1. 对凭证图像进行多维度特征分析（图像质量属性 + 元素类型检测）
2. 对检测到的元素区域进行等级判断（L1-L4）
3. 合并输出完整的分析结果

支持：
- Skill调用：通过Skill工具调用
- Python模块调用：在其他代码中导入使用
- 输入：文件路径或base64编码的图像
- VL模型配置：参数传递优先，环境变量为默认值
"""

import base64
import io
import json
import os
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from loguru import logger
from openai import OpenAI
from PIL import Image

# ========== 默认配置 ==========

DEFAULT_API_KEY = os.environ.get("VL_API_KEY", "__YOUR_API_KEY__")
DEFAULT_MODEL = os.environ.get("VL_MODEL", "__YOUR_VL_MODEL__")
DEFAULT_BASE_URL = os.environ.get("VL_BASE_URL", "__YOUR_BASE_URL__")


# ========== 提示词定义 ==========

PROMPT_IMAGE_QUALITY = (Path(__file__).parent / "prompts" / "image_quality.md").read_text(encoding="utf-8")

PROMPT_ELEMENT_TYPE = (Path(__file__).parent / "prompts" / "element_type.md").read_text(encoding="utf-8")

# 等级标准
GRADE_STANDARDS = {
    "印章": "L1:印文清晰完整，无重叠\nL2:局部淡墨，轻微重叠\nL3:扩散粘连，存在重叠\nL4:严重损毁",
    "数字": "L1:印刷体清晰，无涂改\nL2:手写规范，涂改轻微\nL3:潦草有涂改\nL4:极度潦草",
    "表格": "L1:边框完整，结构整齐\nL2:边框基本完整\nL3:边框不完整\nL4:无法识别",
    "手写体": "L1:端正不连笔\nL2:轻微连笔\nL3:连笔严重\nL4:极度潦草",
    "二维码": "L1:对比度高，定位完整\nL2:对比度略低\nL3:定位受损\nL4:严重破损",
    "页眉页脚": "L1:完整清晰\nL2:轻微缺失\nL3:明显缺失\nL4:完全缺失",
    "标题": "L1:加粗独立成行\nL2:略有区分\nL3:无区分\nL4:无法识别",
    "段落": "L1:结构完整\nL2:基本完整\nL3:不清晰\nL4:断裂严重",
    "勾选框": "L1:边框完整\nL2:基本完整\nL3:线条缺失\nL4:污损严重",
    "水印": "L1:纹理清晰\nL2:轻微噪点\nL3:对比度低\nL4:严重模糊",
    "表单": "L1:结构化数据\nL2:高清扫描\nL3:手写填写\nL4:严重污损",
    "流程图和架构图": "L1:矢量清晰\nL2:位图清晰\nL3:有变形\nL4:模糊残缺",
    "插图": "L1:矢量图\nL2:高清位图\nL3:扫描件\nL4:模糊残缺",
    "目录": "L1:层级清晰\nL2:可判断\nL3:混乱\nL4:缺失",
    "图表": "L1:矢量图\nL2:高清位图\nL3:扫描件\nL4:模糊残缺",
}

SINGLE_BBOX_PROMPT_TEMPLATE = """请检查这个裁剪图像区域，判断它是否正确包含对应的元素类型，并对正确的进行等级判断。

【元素类型】{elem_type}

【等级标准】
{grade_standards}

【判断要点】
1. 检查区域内是否包含{elem_type}元素
2. 如果包含，根据等级标准判断其质量等级（L1-L4）
3. 如果不包含该元素类型，标记为bbox错误

【输出格式】
直接输出JSON：
{{"bbox正确":"是"或"否","错误说明":"...","等级":"L1/L2/L3/L4","判断依据":"引用具体等级标准描述，说明为何判定该等级"}}

【判断依据要求】
- 必须引用上述等级标准中的具体描述
- 例如："印文轮廓清晰完整，无朱墨重叠，符合L1标准"
- 例如："字迹连笔严重，多处涂改，符合L3标准"

bbox正确="否"时不需要填等级。直接输出JSON，不要其他文字。"""


# ========== 数据类定义 ==========


@dataclass
class VLModelConfig:
    """VL模型配置"""

    api_key: str = DEFAULT_API_KEY
    model: str = DEFAULT_MODEL
    base_url: str = DEFAULT_BASE_URL


@dataclass
class AnalysisResult:
    """分析结果"""

    sample_id: str = ""
    image_path: str = ""
    image_size: dict[str, int] = field(default_factory=lambda: {"宽度": 0, "高度": 0})
    image_quality: dict[str, Any] = field(default_factory=dict)
    element_types: dict[str, Any] = field(default_factory=dict)
    element_grade_results: list[dict[str, Any]] = field(default_factory=list)
    statistics: dict[str, Any] = field(default_factory=dict)
    errors: list[dict[str, Any]] = field(default_factory=list)
    timestamp: str = ""

    def to_dict(self) -> dict[str, Any]:
        """转换为字典"""
        return asdict(self)


# ========== 核心函数 ==========


def parse_json_response(response_text: str) -> dict[str, Any]:
    """
    解析JSON响应

    Args:
        response_text: API返回的文本

    Returns:
        解析后的字典，如果解析失败则包含parse_error标记
    """
    try:
        # 尝试提取JSON部分
        if "```json" in response_text:
            json_str = response_text.split("```json")[1].split("```")[0].strip()
        elif "```" in response_text:
            json_str = response_text.split("```")[1].split("```")[0].strip()
        else:
            json_str = response_text.strip()

        return json.loads(json_str)
    except Exception:
        return {"raw_response": response_text, "parse_error": True}


def load_image_from_path(image_path: str) -> Image.Image:
    """
    从文件路径加载图像

    Args:
        image_path: 图像文件路径

    Returns:
        PIL Image对象
    """
    return Image.open(image_path).convert("RGB")


def load_image_from_base64(image_base64: str) -> Image.Image:
    """
    从base64编码加载图像

    Args:
        image_base64: base64编码的图像数据

    Returns:
        PIL Image对象
    """
    image_data = base64.b64decode(image_base64)
    return Image.open(io.BytesIO(image_data)).convert("RGB")


def encode_image_from_path(image_path: str) -> str:
    """
    将图像文件编码为base64

    Args:
        image_path: 图像文件路径

    Returns:
        base64编码字符串
    """
    with open(image_path, "rb") as f:
        return base64.b64encode(f.read()).decode("utf-8")


def encode_image_from_pil(img: Image.Image) -> str:
    """
    将PIL Image对象编码为base64

    Args:
        img: PIL Image对象

    Returns:
        base64编码字符串
    """
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=85)
    return base64.b64encode(buf.getvalue()).decode("utf-8")


def call_vision_api(client: OpenAI, image_base64: str, prompt: str, model: str) -> dict[str, Any]:
    """
    调用视觉语言模型API

    Args:
        client: OpenAI客户端
        image_base64: base64编码的图像
        prompt: 提示词
        model: 模型名称

    Returns:
        API响应结果（解析后的字典或错误信息）
    """
    # 截断 Base64 显示（避免日志过长）
    image_preview = image_base64[:50] + "...[len=" + str(len(image_base64)) + "]"
    prompt_preview = prompt[:200] + "..." if len(prompt) > 200 else prompt

    logger.info(f"调用 VL 模型: {model}")
    logger.info(f"入参 - Prompt (前200字符): {prompt_preview}")
    logger.debug(f"入参 - Prompt 完整内容:\n{prompt}")
    logger.debug(f"入参 - Base64 图片: {image_preview}")

    messages = [
        {
            "role": "user",
            "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{image_base64}"}},
            ],
        }
    ]

    try:
        completion = client.chat.completions.create(
            model=model,
            messages=messages,
        )
        response_text = completion.choices[0].message.content

        # 记录响应
        response_preview = response_text[:500] + "..." if len(response_text) > 500 else response_text
        logger.info(f"VL 模型响应 (前500字符): {response_preview}")
        logger.debug(f"VL 模型响应完整内容:\n{response_text}")

        return parse_json_response(response_text)
    except Exception as e:
        logger.error(f"VL 模型调用异常: {type(e).__name__}: {e}")
        return {"api_error": str(e), "success": False}


def extract_bboxes_from_element_data(element_data: dict[str, Any]) -> list[dict[str, Any]]:
    """
    从元素类型数据中提取所有bbox

    Args:
        element_data: 元素类型检测结果

    Returns:
        bbox列表，每个包含序号、元素类型、坐标
    """
    bboxes = []
    seq = 1

    for elem_type in [
        "页眉页脚",
        "标题",
        "段落",
        "表格",
        "印章",
        "手写体",
        "流程图和架构图",
        "数字",
        "勾选框",
        "二维码",
        "插图",
        "水印",
        "目录",
        "图表",
        "表单",
    ]:
        if elem_type in element_data:
            elem = element_data[elem_type]
            if isinstance(elem, dict) and elem.get("涉及") == "是":
                regions = elem.get("区域")
                if regions:
                    # 处理多区域情况
                    if isinstance(regions[0], list):
                        for r in regions:
                            if len(r) == 4:
                                bboxes.append({"序号": seq, "元素类型": elem_type, "坐标": r})
                                seq += 1
                    elif len(regions) == 4:
                        bboxes.append({"序号": seq, "元素类型": elem_type, "坐标": regions})
                        seq += 1

    return bboxes


def crop_bbox(img: Image.Image, coords: list[int], min_size: int = 15) -> tuple:
    """
    按千分制坐标裁剪图像

    Args:
        img: PIL Image对象
        coords: 千分制坐标 [x1, y1, x2, y2]
        min_size: 最小裁剪尺寸

    Returns:
        (裁剪图像, None) 或 (None, 错误信息字典)
    """
    w, h = img.size

    x1 = int(coords[0] * w / 1000)
    y1 = int(coords[1] * h / 1000)
    x2 = int(coords[2] * w / 1000)
    y2 = int(coords[3] * h / 1000)

    crop_w = x2 - x1
    crop_h = y2 - y1

    if crop_w < min_size or crop_h < min_size:
        return None, {"error": f"裁剪区域过小({crop_w}x{crop_h})，最小需{min_size}x{min_size}"}

    return img.crop([x1, y1, x2, y2]), None


def process_single_bbox(
    client: OpenAI, img: Image.Image, bbox: dict[str, Any], model: str, include_crop_base64: bool = True
) -> dict[str, Any]:
    """
    处理单个bbox，进行等级判断

    Args:
        client: OpenAI客户端
        img: 原始图像
        bbox: bbox信息（序号、元素类型、坐标）
        model: 模型名称
        include_crop_base64: 是否包含裁剪图像的base64

    Returns:
        等级判断结果
    """
    coords = bbox["坐标"]
    elem_type = bbox["元素类型"]

    cropped, error = crop_bbox(img, coords)

    if cropped is None:
        return {
            "序号": bbox["序号"],
            "元素类型": elem_type,
            "坐标": coords,
            "bbox正确": "否",
            "错误说明": error.get("error", "裁剪区域无效") if error else "裁剪区域无效",
            "等级": None,
            "判断依据": "",
            "裁剪图像": None,
            "处理状态": "crop_error",
        }

    # API调用总是需要裁剪图像的base64
    crop_base64_for_api = encode_image_from_pil(cropped)
    # 最终输出根据参数决定是否包含
    crop_base64_output = crop_base64_for_api if include_crop_base64 else None

    grade_standards = GRADE_STANDARDS.get(elem_type, "无标准")
    prompt = SINGLE_BBOX_PROMPT_TEMPLATE.format(elem_type=elem_type, grade_standards=grade_standards)

    try:
        response = call_vision_api(client, crop_base64_for_api, prompt, model)

        if "api_error" in response or "parse_error" in response:
            return {
                "序号": bbox["序号"],
                "元素类型": elem_type,
                "坐标": coords,
                "bbox正确": "未知",
                "错误说明": response.get("api_error", "") or response.get("raw_response", ""),
                "等级": None,
                "判断依据": "",
                "裁剪图像": crop_base64_output,
                "处理状态": "api_error",
            }

        return {
            "序号": bbox["序号"],
            "元素类型": elem_type,
            "坐标": coords,
            "bbox正确": response.get("bbox正确", "是"),
            "错误说明": response.get("错误说明", ""),
            "等级": response.get("等级") if response.get("bbox正确") != "否" else None,
            "判断依据": response.get("判断依据", ""),
            "裁剪图像": crop_base64_output,
            "处理状态": "success",
        }
    except Exception as e:
        return {
            "序号": bbox["序号"],
            "元素类型": elem_type,
            "坐标": coords,
            "bbox正确": "未知",
            "错误说明": str(e),
            "等级": None,
            "判断依据": "",
            "裁剪图像": crop_base64_output,
            "处理状态": "exception",
        }


# ========== 主分析函数 ==========


def analyze_image(
    image_input: str | Path,
    vl_config: VLModelConfig | None = None,
    include_crop_base64: bool = True,
    sample_id: str | None = None,
) -> AnalysisResult:
    """
    分析图像的特征维度和元素等级

    Args:
        image_input: 图像输入，可以是文件路径或base64编码
        vl_config: VL模型配置，如果不提供则使用默认值（环境变量）
        include_crop_base64: 是否在结果中包含裁剪图像的base64
        sample_id: 样本ID，如果不提供则从文件名提取或自动生成

    Returns:
        AnalysisResult对象，包含完整的分析结果
    """
    # 配置初始化
    if vl_config is None:
        vl_config = VLModelConfig()

    client = OpenAI(api_key=vl_config.api_key, base_url=vl_config.base_url)

    # 图像加载
    img = None
    image_base64 = None
    image_path = ""

    # 判断输入类型
    if isinstance(image_input, (str, Path)):
        input_str = str(image_input)

        # 判断是文件路径还是base64
        # 先检查是否看起来像有效的文件路径（避免超长Base64字符串导致OSError）
        is_file_path = False
        try:
            # Base64 字符串通常很长，文件路径通常较短
            if len(input_str) < 500:  # 合理的文件路径长度限制
                path = Path(input_str)
                if path.exists() and path.is_file():
                    is_file_path = True
        except OSError:
            # 文件名过长等错误，说明不是有效文件路径
            is_file_path = False

        if is_file_path:
            # 文件路径
            img = load_image_from_path(input_str)
            image_base64 = encode_image_from_path(input_str)
            image_path = input_str
            if sample_id is None:
                sample_id = Path(input_str).stem
        else:
            # 尝试作为base64解码
            try:
                img = load_image_from_base64(input_str)
                image_base64 = input_str
                if sample_id is None:
                    sample_id = f"base64_{datetime.now(timezone.utc).strftime('%Y%m%d%H%M%S')}"
            except Exception:
                # 如果既不是文件也不是base64，报错
                return AnalysisResult(
                    sample_id=sample_id or "unknown",
                    errors=[
                        {"stage": "image_load", "error": "无法识别输入类型，既不是有效的文件路径也不是有效的base64编码"}
                    ],
                    timestamp=datetime.now(timezone.utc).isoformat(),
                )

    # 获取图像尺寸
    width, height = img.size

    # 初始化结果
    result = AnalysisResult(
        sample_id=sample_id,
        image_path=image_path,
        image_size={"宽度": width, "高度": height},
        timestamp=datetime.now(timezone.utc).isoformat(),
    )

    # ========== 第一次API调用：整体分析 ==========

    # 1.1 图像质量属性分析
    quality_response = call_vision_api(client, image_base64, PROMPT_IMAGE_QUALITY, vl_config.model)

    if "api_error" in quality_response or "parse_error" in quality_response:
        result.errors.append(
            {
                "stage": "image_quality",
                "error": quality_response.get("api_error", "") or quality_response.get("raw_response", ""),
            }
        )
        result.image_quality = {"分析失败": True, "原始响应": quality_response.get("raw_response", "")}
    else:
        result.image_quality = quality_response

    # 1.2 元素类型检测
    element_response = call_vision_api(client, image_base64, PROMPT_ELEMENT_TYPE, vl_config.model)

    if "api_error" in element_response or "parse_error" in element_response:
        result.errors.append(
            {
                "stage": "element_detection",
                "error": element_response.get("api_error", "") or element_response.get("raw_response", ""),
            }
        )
        result.element_types = {"分析失败": True, "原始响应": element_response.get("raw_response", "")}
    else:
        result.element_types = element_response

    # ========== 第二次API调用序列：元素等级判断 ==========

    # 提取所有bbox
    bboxes = extract_bboxes_from_element_data(result.element_types)

    if bboxes:
        # 对每个bbox进行等级判断
        grade_results = []
        grade_errors = []

        for bbox in bboxes:
            grade_result = process_single_bbox(client, img, bbox, vl_config.model, include_crop_base64)
            grade_results.append(grade_result)

            if grade_result.get("处理状态") != "success":
                grade_errors.append(
                    {"bbox序号": bbox["序号"], "元素类型": bbox["元素类型"], "错误": grade_result.get("错误说明", "")}
                )

        result.element_grade_results = grade_results

        if grade_errors:
            result.errors.append(
                {"stage": "grade_judgment", "failed_count": len(grade_errors), "details": grade_errors}
            )

        # 统计信息
        correct_count = sum(1 for r in grade_results if r.get("bbox正确") == "是")
        error_count = sum(1 for r in grade_results if r.get("bbox正确") == "否")
        unknown_count = sum(1 for r in grade_results if r.get("bbox正确") == "未知")

        grade_distribution = {}
        for r in grade_results:
            grade = r.get("等级")
            if grade:
                grade_distribution[grade] = grade_distribution.get(grade, 0) + 1

        result.statistics = {
            "总bbox数": len(bboxes),
            "bbox正确": correct_count,
            "bbox错误": error_count,
            "bbox未知": unknown_count,
            "等级分布": grade_distribution,
            "成功处理数": sum(1 for r in grade_results if r.get("处理状态") == "success"),
            "失败处理数": sum(1 for r in grade_results if r.get("处理状态") != "success"),
        }
    else:
        result.statistics = {
            "总bbox数": 0,
            "bbox正确": 0,
            "bbox错误": 0,
            "bbox未知": 0,
            "等级分布": {},
            "成功处理数": 0,
            "失败处理数": 0,
        }

    return result


# ========== Skill 入口 ==========


def skill_main(
    image_path_or_base64: str,
    config: dict[str, Any] | None = None,
) -> str:
    """
    Skill入口函数，供Skill工具调用

    Args:
        image_path_or_base64: 图像路径或base64编码
        config: 配置字典，支持以下键（均可选）：
            - api_key: VL模型API密钥
            - model: 模型名称
            - base_url: API基础URL
            - include_crop_base64: 是否包含裁剪图像base64（默认 True）
            - output_format: 输出格式，"json" 或 "summary"（默认 "json"）

    Returns:
        JSON字符串或摘要文本
    """
    cfg = config or {}
    vl_config = VLModelConfig(
        api_key=cfg.get("api_key", DEFAULT_API_KEY),
        model=cfg.get("model", DEFAULT_MODEL),
        base_url=cfg.get("base_url", DEFAULT_BASE_URL),
    )

    result = analyze_image(
        image_input=image_path_or_base64, vl_config=vl_config, include_crop_base64=cfg.get("include_crop_base64", True)
    )

    if cfg.get("output_format", "json") == "json":
        return json.dumps(result.to_dict(), ensure_ascii=False, indent=2)
    else:
        # 摘要格式
        summary = f"""图像分析结果摘要：
样本ID: {result.sample_id}
图像尺寸: {result.image_size.get("宽度")}×{result.image_size.get("高度")}
时间: {result.timestamp}

图像质量属性:
"""
        for dim, val in result.image_quality.items():
            if isinstance(val, dict):
                summary += f"  - {dim}: {val.get('等级', '未知')} ({val.get('问题描述', '')})\n"

        summary += f"\n元素检测结果:\n"
        elem_count = result.statistics.get("总bbox数", 0)
        summary += f"  - 检测到 {elem_count} 个元素区域\n"

        if result.element_grade_results:
            summary += f"\n等级判断结果:\n"
            for grade_dist in result.statistics.get("等级分布", {}).items():
                summary += f"  - {grade_dist[0]}: {grade_dist[1]}个\n"

        if result.errors:
            summary += f"\n错误信息:\n"
            for err in result.errors:
                summary += f"  - {err.get('stage', '')}: {err.get('error', '')}\n"

        return summary


# ========== Python模块入口 ==========

if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="图像特征维度分析和元素等级判断")
    parser.add_argument("image", help="图像文件路径或base64编码")
    parser.add_argument("--api-key", default=DEFAULT_API_KEY, help="VL模型API密钥")
    parser.add_argument("--model", default=DEFAULT_MODEL, help="模型名称")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="API基础URL")
    parser.add_argument("--no-crop-base64", action="store_true", help="不返回裁剪图像base64")
    parser.add_argument("--output", choices=["json", "summary"], default="json", help="输出格式")
    parser.add_argument("--save", help="保存结果到指定文件")

    args = parser.parse_args()

    result_str = skill_main(
        image_path_or_base64=args.image,
        config={
            "api_key": args.api_key,
            "model": args.model,
            "base_url": args.base_url,
            "include_crop_base64": not args.no_crop_base64,
            "output_format": args.output,
        },
    )

    if args.save:
        with open(args.save, "w", encoding="utf-8") as f:
            f.write(result_str)
        logger.info(f"结果已保存到: {args.save}")
    else:
        logger.info(result_str)
