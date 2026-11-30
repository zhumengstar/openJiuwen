"""
提示词处理工具函数

从上游项目提取，扩展支持 {{placeholder}} 格式
"""

import json
import re
from typing import Any


def replace_inputs_placeholder(prompt: str, input_data: Any, image_list: list[str] | None = None) -> str:
    """替换提示词中的 <inputs> 占位符

    Args:
        prompt: 原始提示词
        input_data: 输入数据（可以是字符串或 JSON 对象）
        image_list: 图片名称列表（字符串数组，按顺序排列）

    Returns:
        替换后的提示词

    处理逻辑：
    1. 如果有图片列表，生成图片描述文本
    2. 将图片描述文本 + input_data 组合
    3. 如果提示词中包含 <inputs>，替换为组合后的文本
    4. 如果提示词中没有 <inputs>，追加到末尾
    """
    if not input_data and not image_list:
        return prompt

    # 生成图片描述文本
    image_text = ""
    if image_list:
        image_text = "传给你的图片列表如下：\n"
        for i, img_name in enumerate(image_list, 1):
            image_text += f"第{i}张图片：{img_name}\n"
        image_text += "\n"

    # 将输入数据转换为字符串
    if isinstance(input_data, str):
        input_text = input_data
    elif input_data:
        input_text = json.dumps(input_data, ensure_ascii=False)
    else:
        input_text = ""

    # 组合图片描述和输入数据
    combined_text = image_text + input_text

    # 检查是否包含 <inputs> 占位符
    if "<inputs>" in prompt:
        # 替换 <inputs>
        prompt = prompt.replace("<inputs>", combined_text)
    elif combined_text:
        # 追加到末尾
        prompt += f"\n\n## 输入数据\n{combined_text}"

    return prompt


def replace_placeholders(prompt: str, replacements: dict[str, Any]) -> str:
    """替换提示词中的 {{placeholder}} 格式占位符

    Args:
        prompt: 原始提示词
        replacements: 替换字典，key 为占位符名称（不含 {{}}）

    Returns:
        替换后的提示词

    Example:
        >>> prompt = "申请人：{{姓名}}，金额：{{金额}}"
        >>> replacements = {"姓名": "客户A", "金额": "10000"}
        >>> replace_placeholders(prompt, replacements)
        '申请人：客户A，金额：10000'
    """
    result = prompt
    for key, value in replacements.items():
        # 支持 {{key}} 和 {{ key }} 两种格式
        pattern = rf"\{{\{{\s*{re.escape(key)}\s*\}}\}}"

        # 将值转为字符串
        if isinstance(value, (dict, list)):
            value_str = json.dumps(value, ensure_ascii=False, indent=2)
        elif value is None:
            value_str = ""
        else:
            value_str = str(value)

        result = re.sub(pattern, value_str, result)

    return result


def format_image_list(image_list: list[dict[str, Any]], style: str = "simple") -> str:
    """格式化图片列表为文本

    Args:
        image_list: 图片列表，每项包含 name/type/subtype 等字段
        style: 格式化风格
            - "simple": 只列出图片名和类型
            - "detailed": 包含完整分类信息

    Returns:
        格式化后的文本

    Example (simple):
        1. 身份证.png (身份类)
        2. 合同.jpg (来源类)

    Example (detailed):
        1. 身份证.png
           - 类型：身份类
           - 子类型：本人身份证
    """
    if not image_list:
        return ""

    lines = []
    for i, img in enumerate(image_list, 1):
        name = img.get("name", img.get("图片名称", f"图片{i}"))
        img_type = img.get("type", img.get("类型", ""))
        subtype = img.get("subtype", img.get("子类型", ""))

        if style == "detailed":
            lines.append(f"{i}. {name}")
            if img_type:
                lines.append(f"   - 类型：{img_type}")
            if subtype:
                lines.append(f"   - 子类型：{subtype}")
        else:  # simple
            type_info = f" ({img_type})" if img_type else ""
            lines.append(f"{i}. {name}{type_info}")

    return "\n".join(lines)
