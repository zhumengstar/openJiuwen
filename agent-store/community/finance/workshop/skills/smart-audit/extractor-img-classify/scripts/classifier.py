"""
凭证分类器 - 支持72类凭证分类

支持：
- 单张图片分类
- 多页凭证整体分类（多张图片作为一个整体）
"""

import base64
import json
from pathlib import Path

import httpx
import yaml
from loguru import logger


class VoucherClassifier:
    """凭证分类核心"""

    def __init__(self, api_key: str, api_url: str, model: str):
        self.api_key = api_key
        self.api_url = api_url
        self.model = model
        self.prompt = self._load_prompt()

    @staticmethod
    def _load_prompt() -> str:
        """从classification.yaml加载prompt"""
        config_path = Path(__file__).parent / "configs" / "classification.yaml"
        with open(config_path, encoding="utf-8") as f:
            config = yaml.safe_load(f)
        return config["prompt"]

    @staticmethod
    def encode_image(path: str) -> str:
        """图片转base64"""
        return base64.b64encode(Path(path).read_bytes()).decode()

    @staticmethod
    def _is_base64(input_str: str) -> bool:
        """判断输入是否为base64编码"""
        # 首先检查是否是有效的文件路径
        try:
            path = Path(input_str)
            if path.exists() and path.is_file():
                return False
        except Exception:
            logger.debug("忽略可预期异常，回退处理")

        # 尝试 base64 解码验证
        try:
            # base64 字符串长度应该是 4 的倍数，可能以 = 结尾
            if len(input_str) < 50:
                return False
            # 尝试解码一部分来验证
            decoded = base64.b64decode(input_str[:100] + "==")  # 添加 padding 尝试解码
            return True
        except Exception:
            return False

    def get_image_base64(self, image_input: str) -> str:
        """
        获取图片的base64编码

        Args:
            image_input: 文件路径或base64编码

        Returns:
            base64编码字符串
        """
        # 首先尝试作为文件路径
        try:
            path = Path(image_input)
            if path.exists() and path.is_file():
                return self.encode_image(image_input)
        except Exception:
            logger.debug("忽略可预期异常，回退处理")

        # 如果不是文件路径，尝试 base64 解码验证
        try:
            base64.b64decode(image_input[:100])
            return image_input  # 已经是 base64，直接返回
        except Exception:
            logger.debug("忽略可预期异常，回退处理")

        # 都失败了，抛出异常
        raise ValueError(f"无法识别输入类型: {image_input[:50]}... (既不是有效文件路径也不是有效的base64编码)")

    @staticmethod
    def parse_response(response: dict) -> dict:
        """解析API响应"""
        text = response["choices"][0]["message"]["content"]
        return json.loads(text)

    def classify_single(self, image_input: str) -> dict:
        """
        分类单个凭证图片

        Args:
            image_input: 图片文件路径或base64编码

        Returns:
            分类结果 {"voucher_type": "类型名称", "confidence": 0.95}
        """
        image_base64 = self.get_image_base64(image_input)
        response = self._call_vl_api([image_base64])
        return self.parse_response(response)

    def classify_multi_page(self, images: list[str]) -> dict:
        """
        分类多页凭证（整体分析）

        多张图片作为一个整体传给 VL 模型，返回一个统一的分类结果。

        Args:
            images: 图片列表（文件路径或base64编码）

        Returns:
            整体分类结果 {"voucher_type": "类型名称", "confidence": 0.95, "page_count": N}
        """
        # 获取所有图片的 base64 编码
        images_base64 = [self.get_image_base64(img) for img in images]

        # 调用 VL API（多张图片一起分析）
        response = self._call_vl_api(images_base64)

        result = self.parse_response(response)
        result["page_count"] = len(images)
        return result

    def classify(self, images: list[str]) -> dict:
        """
        分类凭证图片（自动判断单张/多页）

        Args:
            images: 图片列表（文件路径或base64编码）

        Returns:
            分类结果
        """
        if len(images) == 1:
            # 单张图片
            return self.classify_single(images[0])
        else:
            # 多页凭证（整体分析）
            return self.classify_multi_page(images)

    def _call_vl_api(self, images_base64: list[str]) -> dict:
        """
        调用VL API（支持多张图片）

        Args:
            images_base64: base64编码的图片列表

        Returns:
            API响应
        """
        # 截断 Prompt 和 Base64 显示
        prompt_preview = self.prompt[:200] + "..." if len(self.prompt) > 200 else self.prompt
        images_count = len(images_base64)
        # 只显示第一张图片的预览
        first_image_preview = images_base64[0][:50] + "...[len=" + str(len(images_base64[0])) + "]"

        logger.info(f"调用 VL 模型: {self.model}")
        logger.info(f"入参 - 图片数量: {images_count}, Prompt (前200字符): {prompt_preview}")
        logger.debug(f"入参 - Prompt 完整内容:\n{self.prompt}")
        logger.debug(f"入参 - 第1张 Base64 图片: {first_image_preview}")

        # 构建消息内容（多张图片）
        content = [{"type": "text", "text": self.prompt}]

        for image_base64 in images_base64:
            content.append({"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{image_base64}"}})

        with httpx.Client(timeout=60) as client:
            response = client.post(
                f"{self.api_url}/chat/completions",
                headers={"Authorization": f"Bearer {self.api_key}"},
                json={
                    "model": self.model,
                    "messages": [{"role": "user", "content": content}],
                    "max_tokens": 50,
                    "temperature": 0.1,
                },
            )

        response_json = response.json()

        # 记录响应
        try:
            response_text = response_json["choices"][0]["message"]["content"]
            logger.info(f"VL 模型响应: {response_text}")
            logger.debug(f"VL 模型响应完整内容:\n{response_text}")
        except (KeyError, IndexError):
            logger.warning(f"VL 模型响应格式异常: {response_json}")

        return response_json


# 兼容旧接口
def classify_image(image_input: str, api_key: str, api_url: str, model: str) -> dict:
    """
    兼容旧的单张图片分类接口

    Args:
        image_input: 图片文件路径或base64编码
        api_key: API密钥
        api_url: API地址
        model: 模型名称

    Returns:
        分类结果
    """
    classifier = VoucherClassifier(api_key, api_url, model)
    return classifier.classify_single(image_input)
