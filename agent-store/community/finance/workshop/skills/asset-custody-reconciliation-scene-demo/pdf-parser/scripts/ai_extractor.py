# -*- coding: utf-8 -*-
"""
AI 数据提取器
读取 PDF原始数据.json，通过大模型进行格式化数据提取，输出结构化 JSON

支持的 AI 服务商（OpenAI 兼容接口）

配置文件:
  - 模型配置与提示词: config/ai_config.yaml
  - API Key (敏感):    config/.env

用法:
  python ai_extractor.py <PDF原始数据.json路径> [-o 输出目录]
  python ai_extractor.py ./2026-07-21/PDF原始数据.json -o ./2026-07-21
"""

import os
import sys
import json
import logging
import time
from dataclasses import dataclass
from typing import Dict, List, Optional, Any

logger = logging.getLogger(__name__)

# 配置文件默认路径
DEFAULT_CONFIG_PATH = os.path.join(
    os.path.dirname(__file__), "..", "config", "ai_config.yaml"
)


# ==================== 配置加载 ====================

def load_yaml_config(config_path: Optional[str] = None) -> Dict[str, Any]:
    """
    加载 YAML 配置文件（模型配置 + 提示词）

    Args:
        config_path: YAML 配置文件路径，默认为 config/ai_config.yaml

    Returns:
        Dict: 包含 model 和 prompts 配置
    """
    try:
        import yaml
    except ImportError as e:
        raise ImportError(
            "PyYAML 库未安装，请运行: pip install pyyaml"
        ) from e

    if config_path is None:
        config_path = DEFAULT_CONFIG_PATH

    config_path = os.path.abspath(config_path)
    if not os.path.exists(config_path):
        raise FileNotFoundError(f"AI 配置文件不存在: {config_path}")

    with open(config_path, "r", encoding="utf-8") as f:
        config = yaml.safe_load(f)

    return config or {}


def load_ai_config(config_path: Optional[str] = None) -> Dict[str, Any]:
    """
    加载完整 AI 配置：YAML 配置 + 环境变量（api_key）

    优先级: 命令行参数 > 环境变量(.env) > YAML 配置

    Args:
        config_path: YAML 配置文件路径

    Returns:
        Dict: 合并后的完整配置
    """
    # 加载 YAML 配置（模型配置 + 提示词）
    yaml_config = load_yaml_config(config_path)
    model_config = yaml_config.get("model", {})
    prompts_config = yaml_config.get("prompts", {})

    # 从 .env 加载敏感信息（API Key）
    try:
        from dotenv import load_dotenv

        env_paths = [
            os.path.join(os.path.dirname(__file__), "..", "config", ".env"),
            os.path.join(os.getcwd(), ".env"),
        ]
        for env_path in env_paths:
            if os.path.exists(env_path):
                load_dotenv(env_path)
                break
    except ImportError:
        logger.debug("python-dotenv 未安装, 跳过 .env 加载")

    # 环境变量覆盖 YAML 中的模型配置（便于切换服务商）
    config = {
        "api_key": os.getenv("AI_API_KEY", ""),
        "base_url": os.getenv(
            "AI_BASE_URL", model_config.get("base_url", "")
        ),
        "model": os.getenv(
            "AI_MODEL", model_config.get("model", "")
        ),
        "temperature": model_config.get("temperature", 0.1),
        "max_tokens": model_config.get("max_tokens", 4096),
        "retry": model_config.get("retry", 3),
        "prompts": prompts_config,
    }

    if not config["api_key"]:
        logger.warning(
            "未配置 AI_API_KEY，请在 .env 中设置\n"
            "  .env 文件位置: <skill目录>/config/.env\n"
            "  示例:\n    AI_API_KEY=__YOUR_API_KEY__"
        )

    return config


# ==================== AI 客户端封装 ====================

@dataclass
class AIModelConfig:
    """AI 模型配置（AIClient 构造参数封装）"""

    api_key: str
    base_url: str
    model: str
    temperature: float = 0.1
    max_tokens: int = 4096
    retry: int = 3


class AIClient:
    """OpenAI 兼容的 AI 客户端"""

    def __init__(self, config: AIModelConfig):
        self.api_key = config.api_key
        self.base_url = config.base_url
        self.model = config.model
        self.temperature = config.temperature
        self.max_tokens = config.max_tokens
        self.retry = config.retry
        self._client = None

    @property
    def client(self):
        """延迟初始化 OpenAI 客户端"""
        if self._client is None:
            try:
                from openai import OpenAI
            except ImportError as e:
                raise ImportError(
                    "openai 库未安装，请运行: pip install openai"
                ) from e
            self._client = OpenAI(
                api_key=self.api_key,
                base_url=self.base_url,
            )
        return self._client

    def chat(self, system_prompt: str, user_content: str,
             temperature: Optional[float] = None,
             max_tokens: Optional[int] = None,
             retry: Optional[int] = None) -> str:
        """
        调用大模型，返回文本响应

        Args:
            system_prompt: 系统提示词
            user_content: 用户消息内容
            temperature: 温度参数（默认使用实例配置）
            max_tokens: 最大输出 token 数（默认使用实例配置）
            retry: 重试次数（默认使用实例配置）

        Returns:
            str: 模型返回的文本
        """
        temperature = self.temperature if temperature is None else temperature
        max_tokens = self.max_tokens if max_tokens is None else max_tokens
        retry = self.retry if retry is None else retry

        last_error = None

        for attempt in range(retry):
            try:
                response = self.client.chat.completions.create(
                    model=self.model,
                    messages=[
                        {"role": "system", "content": system_prompt},
                        {"role": "user", "content": user_content},
                    ],
                    temperature=temperature,
                    max_tokens=max_tokens,
                    response_format={"type": "json_object"},
                )
                return response.choices[0].message.content

            except Exception as e:
                last_error = e
                wait = 2 ** attempt
                logger.warning(f"AI 调用失败 (第{attempt+1}次): {e}, {wait}秒后重试...")
                time.sleep(wait)

        raise RuntimeError(f"AI 调用失败，已重试 {retry} 次: {last_error}")


# ==================== 数据提取器 ====================

class AIDataExtractor:
    """AI 数据提取器"""

    def __init__(self, ai_client: AIClient, prompts: Dict[str, str]):
        """
        Args:
            ai_client: AI 客户端实例
            prompts: 提示词配置，包含 system_prompt、user_message_template、no_tables_text
        """
        self.client = ai_client
        self.system_prompt = prompts.get("system_prompt", "")
        self.user_message_template = prompts.get("user_message_template", "")
        self.no_tables_text = prompts.get("no_tables_text", "(无表格)")

        if not self.system_prompt:
            raise ValueError("配置缺少 prompts.system_prompt")
        if not self.user_message_template:
            raise ValueError("配置缺少 prompts.user_message_template")

    def build_user_message(self, pdf_unit: Dict) -> str:
        """构建用户消息：将 PDF 原始数据格式化为 AI 输入"""
        file_name = pdf_unit.get("file_name", "")
        text = pdf_unit.get("text", "")
        tables = pdf_unit.get("tables", [])

        # 格式化表格数据
        tables_text = ""
        for i, table in enumerate(tables, 1):
            tables_text += f"\n--- 表格 {i} ---\n"
            for row in table:
                cells = [str(c) if c else "" for c in row]
                tables_text += " | ".join(cells) + "\n"

        if not tables_text:
            tables_text = self.no_tables_text

        # 使用模板填充占位符
        return self.user_message_template.format(
            file_name=file_name,
            text=text,
            tables_text=tables_text,
        )

    def extract_one(self, pdf_unit: Dict) -> Dict[str, Any]:
        """
        提取单个 PDF 的结构化数据

        Args:
            pdf_unit: PDF原始数据.json 中的一个单元

        Returns:
            Dict: 包含原始元数据和 AI 提取结果
        """
        unit_id = pdf_unit.get("id", "")
        file_name = pdf_unit.get("file_name", "")

        # 跳过无文本的文件
        text = pdf_unit.get("text", "")
        if not text.strip():
            return {
                "id": unit_id,
                "file_name": file_name,
                "status": "skipped",
                "error": "无文本内容",
                "data": None,
            }

        # 构建 AI 输入
        user_message = self.build_user_message(pdf_unit)

        # 调用 AI
        ai_response = self.client.chat(
            system_prompt=self.system_prompt,
            user_content=user_message,
        )

        # 解析 AI 返回的 JSON
        try:
            extracted = json.loads(ai_response)
        except json.JSONDecodeError as e:
            logger.error(f"AI 返回内容解析 JSON 失败: {file_name}, 错误: {e}")
            return {
                "id": unit_id,
                "file_name": file_name,
                "status": "parse_error",
                "error": str(e),
                "raw_response": ai_response,
                "data": None,
            }

        return {
            "id": unit_id,
            "file_name": file_name,
            "relative_path": pdf_unit.get("relative_path", ""),
            "source": pdf_unit.get("source", ""),
            "status": "success",
            "data": extracted,
        }

    def extract_from_json(self, input_json_path: str,
                          output_dir: Optional[str] = None) -> str:
        """
        从 PDF原始数据.json 批量提取数据

        Args:
            input_json_path: PDF原始数据.json 路径
            output_dir: 输出目录（默认与输入同目录）

        Returns:
            str: 输出文件路径
        """
        if not os.path.exists(input_json_path):
            logger.error(f"输入文件不存在: {input_json_path}")
            return ""

        # 读取原始数据
        with open(input_json_path, "r", encoding="utf-8") as f:
            pdf_data = json.load(f)

        if not isinstance(pdf_data, list):
            logger.error("输入 JSON 格式错误，应为数组")
            return ""

        logger.info("读取 %d 个 PDF 原始数据", len(pdf_data))

        # 逐个提取
        all_results = []
        success_count = 0
        error_count = 0

        for i, pdf_unit in enumerate(pdf_data, 1):
            file_name = pdf_unit.get("file_name", f"file_{i}")
            logger.info("[%d/%d] 提取: %s", i, len(pdf_data), file_name)

            try:
                result = self.extract_one(pdf_unit)
                all_results.append(result)

                if result["status"] == "success":
                    success_count += 1
                    data = result.get("data", {})
                    doc_type = data.get("doc_type", "未知")
                    extracted_data = data.get("data", {})
                    logger.info(f"  类型: {doc_type}")

                    # 打印关键字段
                    for key in ["product_name", "confirmation_no",
                                "confirmation_date", "subscription_amount",
                                "subscription_shares", "investor_name"]:
                        val = extracted_data.get(key)
                        if val:
                            logger.info(f"  {key}: {val}")
                else:
                    error_count += 1
                    logger.warning(f"  状态: {result['status']} - {result.get('error', '')}")

            except Exception as e:
                error_count += 1
                logger.error(f"提取失败: {file_name}, 错误: {e}")
                all_results.append({
                    "id": pdf_unit.get("id", ""),
                    "file_name": file_name,
                    "status": "error",
                    "error": str(e),
                    "data": None,
                })

        # 保存结果
        if output_dir is None:
            output_dir = os.path.dirname(input_json_path)
        os.makedirs(output_dir, exist_ok=True)

        output_file = os.path.join(output_dir, "AI提取数据.json")
        with open(output_file, "w", encoding="utf-8") as f:
            json.dump(all_results, f, ensure_ascii=False, indent=2)

        logger.info("完成！成功 %d，失败 %d，总计 %d", success_count, error_count, len(all_results))
        logger.info("输出: %s", output_file)

        return output_file


# ==================== 主入口 ====================

def main():
    import argparse

    parser = argparse.ArgumentParser(
        description="AI 数据提取器 - 从 PDF原始数据.json 提取结构化数据"
    )
    parser.add_argument(
        "input_json",
        help="PDF原始数据.json 文件路径",
    )
    parser.add_argument(
        "-o", "--output-dir",
        default=None,
        help="输出目录（默认与输入文件同目录）",
    )
    parser.add_argument(
        "--config",
        default=None,
        help="AI 配置文件路径（YAML，默认 config/ai_config.yaml）",
    )
    parser.add_argument(
        "--api-key",
        default=None,
        help="AI API Key（覆盖 .env 配置）",
    )
    parser.add_argument(
        "--base-url",
        default=None,
        help="AI API Base URL（覆盖 YAML/.env 配置）",
    )
    parser.add_argument(
        "--model",
        default=None,
        help="AI 模型名称（覆盖 YAML/.env 配置）",
    )

    args = parser.parse_args()

    # 加载配置
    try:
        config = load_ai_config(args.config)
    except (FileNotFoundError, ImportError) as e:
        logger.error(f"\n错误: {e}")
        sys.exit(1)

    # 命令行参数覆盖配置
    if args.api_key:
        config["api_key"] = args.api_key
    if args.base_url:
        config["base_url"] = args.base_url
    if args.model:
        config["model"] = args.model

    if not config["api_key"]:
        logger.error("\n错误: 未配置 AI_API_KEY，无法调用 AI 服务")
        sys.exit(1)

    # 初始化
    logging.basicConfig(level=logging.INFO, format="%(message)s")

    ai_client = AIClient(AIModelConfig(
        api_key=config["api_key"],
        base_url=config["base_url"],
        model=config["model"],
        temperature=config["temperature"],
        max_tokens=config["max_tokens"],
        retry=config["retry"],
    ))

    extractor = AIDataExtractor(ai_client, config["prompts"])

    logger.info(f"AI 配置: model={config['model']}, base_url={config['base_url']}")
    logger.info(f"输入文件: {args.input_json}")
    logger.info("")

    # 执行提取
    output = extractor.extract_from_json(args.input_json, args.output_dir)

    if output:
        logger.info(f"\n输出文件: {output}")
    else:
        logger.error("\n提取失败")
        sys.exit(1)


if __name__ == "__main__":
    main()
