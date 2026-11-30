"""信用证专用提取器 - 两阶段流程（8提示词并行提取）"""

import asyncio
import json
import re
from pathlib import Path
from typing import Any

import httpx
from credential_extractor.models import ErrorCode, VLConfig
from credential_extractor.vl_client import VLClient
from loguru import logger

# 8个关键词提示词文件列表
KEYWORD_PROMPT_FILES = [
    "keywords_1.md",
    "keywords_2.md",
    "keywords_3.md",
    "keywords_4.md",
    "keywords_5.md",
    "keywords_45A.md",
    "keywords_46A.md",
    "keywords_47A.md",
]


class LLMClient:
    """LLM 模型客户端（纯文本模型）"""

    def __init__(self, config: dict[str, Any]):
        """
        初始化 LLM 客户端

        Args:
            config: LLM 配置字典，包含 api_key, api_url, model, timeout, max_tokens
        """
        self.api_key = config.get("api_key", "__YOUR_API_KEY__")
        self.api_url = config.get("api_url", "__YOUR_BASE_URL__")
        self.model = config.get("model", "__YOUR_LLM_MODEL__")
        self.timeout = config.get("timeout", 300)
        self.max_tokens = config.get("max_tokens", 4096)
        self.client = httpx.Client(timeout=self.timeout)

    def call_llm(self, prompt: str) -> dict[str, Any]:
        """
        调用 LLM 模型

        Args:
            prompt: 提示词

        Returns:
            结果字典，包含 success, data, error_code, error_message
        """
        logger.info(f"调用 LLM 模型: {self.model}")
        prompt_preview = prompt[:500] + "..." if len(prompt) > 500 else prompt
        logger.info(f"LLM 入参 - Prompt (前500字符): {prompt_preview}")
        logger.debug(f"LLM 入参 - Prompt 完整内容:\n{prompt}")

        try:
            response = self.client.post(
                f"{self.api_url}/chat/completions",
                headers={"Authorization": f"Bearer {self.api_key}", "Content-Type": "application/json"},
                json={
                    "model": self.model,
                    "messages": [{"role": "user", "content": prompt}],
                    "max_tokens": self.max_tokens,
                    "temperature": 0.1,
                },
            )

            if response.status_code != 200:
                error_response = response.text
                logger.error(f"LLM 调用失败: HTTP {response.status_code}, 响应内容: {error_response}")
                return {
                    "success": False,
                    "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                    "error_message": f"LLM API 调用失败: HTTP {response.status_code}, {error_response}",
                }

            response_json = response.json()
            response_text = response_json["choices"][0]["message"]["content"]

            logger.info(f"LLM 响应 (前500字符): {response_text[:500]}...")
            logger.debug(f"LLM 响应完整内容:\n{response_text}")

            # 解析 JSON
            parsed_data = self.parse_json_response(response_text)

            return {"success": True, "data": parsed_data, "raw_response": response_text}

        except httpx.TimeoutException:
            logger.error("LLM 调用超时")
            return {"success": False, "error_code": ErrorCode.VL_MODEL_CALL_FAILED, "error_message": "LLM 调用超时"}
        except Exception as e:
            logger.error(f"LLM 调用异常: {type(e).__name__}: {e}")
            return {
                "success": False,
                "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                "error_message": f"LLM 调用异常: {str(e)}",
            }

    @staticmethod
    def parse_json_response(text: str) -> dict[str, Any]:
        """解析 JSON 响应"""
        return parse_json_response(text)

    def close(self):
        """关闭客户端"""
        self.client.close()


async def _call_llm_async(prompt: str, llm_config: dict[str, Any], prompt_name: str = "") -> dict[str, Any]:
    """
    异步调用 LLM 模型（单个请求）

    Args:
        prompt: 提示词（已替换 <original text>）
        llm_config: LLM 配置字典
        prompt_name: 提示词名称（用于日志标识）

    Returns:
        结果字典，包含 success, data, error_code, error_message, prompt_name
    """
    api_key = llm_config.get("api_key", "__YOUR_API_KEY__")
    api_url = llm_config.get("api_url", "__YOUR_BASE_URL__")
    model = llm_config.get("model", "__YOUR_LLM_MODEL__")
    timeout = llm_config.get("timeout", 300)
    max_tokens = llm_config.get("max_tokens", 4096)

    logger.info(f"[{prompt_name}] 开始异步调用 LLM 模型: {model}")

    try:
        async with httpx.AsyncClient(timeout=timeout) as client:
            response = await client.post(
                f"{api_url}/chat/completions",
                headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
                json={
                    "model": model,
                    "messages": [{"role": "user", "content": prompt}],
                    "max_tokens": max_tokens,
                    "temperature": 0.1,
                },
            )

            if response.status_code != 200:
                error_response = response.text
                logger.error(f"[{prompt_name}] LLM 调用失败: HTTP {response.status_code}")
                return {
                    "success": False,
                    "prompt_name": prompt_name,
                    "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                    "error_message": f"LLM API 调用失败: HTTP {response.status_code}",
                }

            response_json = response.json()
            response_text = response_json["choices"][0]["message"]["content"]

            logger.info(f"[{prompt_name}] LLM 响应成功，长度: {len(response_text)}")

            # 解析 JSON
            parsed_data = parse_json_response(response_text)

            return {"success": True, "prompt_name": prompt_name, "data": parsed_data, "raw_response": response_text}

    except httpx.TimeoutException:
        logger.error(f"[{prompt_name}] LLM 调用超时")
        return {
            "success": False,
            "prompt_name": prompt_name,
            "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
            "error_message": "LLM 调用超时",
        }
    except Exception as e:
        logger.error(f"[{prompt_name}] LLM 调用异常: {type(e).__name__}: {e}")
        return {
            "success": False,
            "prompt_name": prompt_name,
            "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
            "error_message": f"LLM 调用异常: {str(e)}",
        }


async def _call_llm_parallel(prompts: list[dict[str, str]], llm_config: dict[str, Any]) -> list[dict[str, Any]]:
    """
    并行调用多个 LLM

    Args:
        prompts: 提示词列表，每个元素包含 {"name": "xxx", "content": "xxx"}
        llm_config: LLM 配置字典

    Returns:
        结果列表，每个元素是一个 LLM 调用结果
    """
    logger.info(f"开始并行调用 {len(prompts)} 个 LLM 提示词")

    tasks = [_call_llm_async(prompt["content"], llm_config, prompt["name"]) for prompt in prompts]

    # 并行执行所有任务
    results = await asyncio.gather(*tasks, return_exceptions=True)

    # 处理异常结果
    processed_results = []
    for i, result in enumerate(results):
        if isinstance(result, Exception):
            logger.error(f"[{prompts[i]['name']}] 任务异常: {result}")
            processed_results.append(
                {
                    "success": False,
                    "prompt_name": prompts[i]["name"],
                    "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                    "error_message": f"任务异常: {str(result)}",
                }
            )
        else:
            processed_results.append(result)

    # 统计成功/失败数量
    success_count = sum(1 for r in processed_results if r.get("success"))
    fail_count = len(processed_results) - success_count
    logger.info(f"并行调用完成: 成功 {success_count}, 失败 {fail_count}")

    return processed_results


def _load_all_keyword_prompts(skill_dir: Path) -> list[dict[str, str]]:
    """
    加载所有关键词提示词文件

    Args:
        skill_dir: Skill 目录路径

    Returns:
        提示词列表，每个元素包含 {"name": "xxx", "content": "xxx"}
    """
    prompts = []

    for filename in KEYWORD_PROMPT_FILES:
        file_path = skill_dir / filename
        if file_path.exists():
            content = load_markdown_config(str(file_path))
            prompts.append({"name": filename, "content": content})
            logger.debug(f"加载提示词文件: {filename}")
        else:
            logger.warning(f"提示词文件不存在: {filename}")

    logger.info(f"已加载 {len(prompts)} 个提示词文件")
    return prompts


def _merge_llm_results(results: list[dict[str, Any]]) -> dict[str, Any]:
    """
    合并多个 LLM 结果

    Args:
        results: LLM 调用结果列表

    Returns:
        合并后的数据字典
    """
    merged_data = {}
    failed_prompts = []

    for result in results:
        prompt_name = result.get("prompt_name", "unknown")

        if result.get("success") and result.get("data"):
            # 合并数据
            data = result["data"]
            for key, value in data.items():
                if key not in merged_data:
                    merged_data[key] = value
                else:
                    # 如果字段已存在，保留非null值或合并
                    if merged_data[key] is None and value is not None:
                        merged_data[key] = value
                    elif isinstance(merged_data[key], dict) and isinstance(value, dict):
                        # 合并字典
                        merged_data[key] = {**merged_data[key], **value}
                    elif isinstance(merged_data[key], list) and isinstance(value, list):
                        # 合并列表
                        merged_data[key] = merged_data[key] + value

            logger.debug(f"[{prompt_name}] 结果已合并")
        else:
            failed_prompts.append(prompt_name)
            logger.warning(f"[{prompt_name}] 调用失败，跳过合并")

    if failed_prompts:
        logger.warning(f"以下提示词调用失败: {failed_prompts}")

    logger.info(f"合并完成，共 {len(merged_data)} 个字段")
    return merged_data


def _run_async_in_sync(coro):
    """
    在同步环境中运行异步协程

    Args:
        coro: 异步协程对象

    Returns:
        协程执行结果
    """
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        return loop.run_until_complete(coro)

    # 已有运行中的事件循环，使用线程池避免冲突
    import concurrent.futures

    with concurrent.futures.ThreadPoolExecutor(max_workers=1) as executor:
        future = executor.submit(asyncio.run, coro)
        return future.result()


def parse_json_response(text: str) -> dict[str, Any]:
    """解析 JSON 响应"""
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        pass

    # 尝试提取 JSON 块
    json_match = re.search(r"```json\s*([\s\S]*?)\s*```", text)
    if json_match:
        try:
            return json.loads(json_match.group(1))
        except json.JSONDecodeError:
            pass

    code_match = re.search(r"```\s*([\s\S]*?)\s*```", text)
    if code_match:
        try:
            return json.loads(code_match.group(1))
        except json.JSONDecodeError:
            pass

    json_obj_match = re.search(r"\{[\s\S]*\}", text)
    if json_obj_match:
        try:
            return json.loads(json_obj_match.group(0))
        except json.JSONDecodeError:
            pass

    logger.warning("无法解析 JSON 响应")
    return {"raw_text": text}


def load_prompt_config(config_path: str) -> str:
    """
    加载 Prompt 配置文件，直接返回完整内容

    Args:
        config_path: 配置文件路径

    Returns:
        文件完整内容字符串
    """
    path = Path(config_path)

    # 尝试 .md 格式（优先）
    md_path = path.with_suffix(".md")
    if md_path.exists():
        return load_markdown_config(str(md_path))

    # 尝试原始路径
    if path.exists():
        if path.suffix == ".md":
            return load_markdown_config(str(path))

    logger.warning(f"配置文件不存在: {config_path}")
    return ""


def load_markdown_config(config_path: str) -> str:
    """
    加载 Markdown 配置文件，直接返回完整内容

    Args:
        config_path: .md 配置文件路径

    Returns:
        Markdown 文件完整内容字符串
    """
    with open(config_path, encoding="utf-8") as f:
        return f.read()


def extract(
    images: list[str],
    vl_config: dict[str, Any],
    llm_config: dict[str, Any] | None = None,
    custom_prompt: str | None = None,
) -> dict[str, Any]:
    """
    信用证专用提取函数

    流程选择：
    - 单张图片：直接使用 VL 模型提取结构化数据（使用 vl_direct_prompt.md）
    - 多张图片：两阶段流程 - VL提取HTML + LLM结构化提取

    Args:
        images: Base64 编码的图片列表
        vl_config: VL 模型配置字典
        llm_config: LLM 模型配置字典（可选，多图片流程使用）
        custom_prompt: 自定义提取 Prompt，传入时覆盖 vl_direct_prompt.md（单图）或 extraction_prompt.md（多图）

    Returns:
        {
            "success": bool,
            "data": dict,
            "html_contents": List[str],  # 多图片流程时VL阶段生成的HTML
            "error_code": Optional[int],
            "error_message": Optional[str]
        }
    """
    # 获取配置文件路径
    skill_dir = Path(__file__).parent.parent / "assets" / "prompts"
    vl_direct_prompt_path = skill_dir / "vl_direct_prompt.md"
    vlm_prompt_path = skill_dir / "vlm_prompt.md"
    extraction_prompt_path = skill_dir / "extraction_prompt.md"

    # 构建 VL 配置对象
    try:
        vl_config_obj = VLConfig(**vl_config)
    except Exception as e:
        return {
            "success": False,
            "error_code": ErrorCode.PARAM_VALIDATION_FAILED,
            "error_message": f"VL 配置无效: {str(e)}",
        }

    # ========== 单张图片：直接 VL 提取结构化数据 ==========
    if len(images) == 1:
        logger.info("单张图片，使用 VL 直接提取结构化数据")

        if custom_prompt:
            logger.info("使用自定义 Prompt 替代 vl_direct_prompt.md")
            vl_direct_prompt = custom_prompt
        else:
            vl_direct_prompt = load_prompt_config(str(vl_direct_prompt_path))

        vl_client = VLClient(vl_config_obj)
        try:
            result = vl_client.call_vl_model(images, vl_direct_prompt)

            if not result["success"]:
                return {
                    "success": False,
                    "error_code": result.get("error_code"),
                    "error_message": result.get("error_message"),
                }

            # 解析并后处理数据
            raw_response = result.get("data", {}).get("raw_text", "") or result.get("raw_response", "")
            parsed_data = parse_json_response(raw_response)
            processed_data = _post_process(parsed_data)

            return {"success": True, "data": processed_data, "raw_response": raw_response}

        finally:
            vl_client.close()

    # ========== 多张图片：两阶段流程（8提示词并行提取）==========
    logger.info(f"多张图片({len(images)})，使用两阶段流程：VL提取HTML + 8个LLM并行提取")

    # 加载 VL 提取 Prompt
    vlm_prompt = load_prompt_config(str(vlm_prompt_path))

    # LLM 配置：如果不提供，使用 VL 配置
    if llm_config is None:
        llm_config = vl_config.copy()
        logger.info("未提供 LLM 配置，使用 VL 配置作为 LLM 配置")

    # ========== 第一阶段：VL 模型提取 HTML ==========
    logger.info(f"阶段1: VL模型提取HTML，图片数量: {len(images)}")

    vl_client = VLClient(vl_config_obj)
    html_contents = []

    try:
        for i, image in enumerate(images):
            logger.info(f"处理第 {i + 1}/{len(images)} 张图片")

            # 调用 VL 模型提取 HTML
            result = vl_client.call_vl_model([image], vlm_prompt)

            if not result["success"]:
                logger.error(f"第 {i + 1} 张图片 VL 提取失败: {result.get('error_message')}")
                html_contents.append(f"[ERROR: {result.get('error_message')}]")
            else:
                html_content = result.get("data", {}).get("raw_text", "") or result.get("raw_response", "")
                html_contents.append(html_content)
                logger.info(f"第 {i + 1} 张图片 VL 提取成功，HTML长度: {len(html_content)}")

    finally:
        vl_client.close()

    # 检查是否有任何成功的提取
    successful_htmls = [h for h in html_contents if not h.startswith("[ERROR")]
    if not successful_htmls:
        return {
            "success": False,
            "html_contents": html_contents,
            "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
            "error_message": "所有图片的 VL 提取都失败了",
        }

    # ========== 第二阶段：8个 LLM 并行提取结构化数据 ==========
    logger.info("阶段2: 8个LLM并行提取结构化数据")

    # 合并 HTML 内容
    merged_html = "\n\n<hr/>\n\n".join(successful_htmls)
    logger.info(f"合并HTML长度: {len(merged_html)}")

    # 加载所有关键词提示词
    if custom_prompt:
        logger.info("使用自定义 Prompt，不支持并行模式，将使用单一提示词")
        # 如果传入自定义 Prompt，回退到单一提示词模式
        llm_client = LLMClient(llm_config)
        try:
            llm_prompt = custom_prompt.replace("<original text>", merged_html)
            llm_result = llm_client.call_llm(llm_prompt)

            if not llm_result["success"]:
                return {
                    "success": False,
                    "html_contents": html_contents,
                    "error_code": llm_result["error_code"],
                    "error_message": llm_result["error_message"],
                }

            data = llm_result.get("data", {})
            processed_data = _post_process(data)

            return {
                "success": True,
                "data": processed_data,
                "html_contents": html_contents,
                "raw_response": llm_result.get("raw_response"),
            }
        finally:
            llm_client.close()
    else:
        # 加载所有关键词提示词文件
        keyword_prompts = _load_all_keyword_prompts(skill_dir)

        if not keyword_prompts:
            logger.error("未找到任何关键词提示词文件")
            return {
                "success": False,
                "html_contents": html_contents,
                "error_code": ErrorCode.CONFIG_LOAD_FAILED,
                "error_message": "未找到关键词提示词文件",
            }

        # 替换每个提示词中的 <original text> 为合并的 HTML 内容
        prepared_prompts = []
        for prompt_info in keyword_prompts:
            prepared_content = prompt_info["content"].replace("<original text>", merged_html)
            prepared_prompts.append({"name": prompt_info["name"], "content": prepared_content})
            logger.debug(f"准备提示词: {prompt_info['name']}, 替换后长度: {len(prepared_content)}")

        # 并行调用所有 LLM
        llm_results = _run_async_in_sync(_call_llm_parallel(prepared_prompts, llm_config))

        # 合并所有 LLM 结果
        merged_data = _merge_llm_results(llm_results)

        # 检查是否有任何成功的结果
        if not merged_data:
            logger.error("所有 LLM 调用都失败，无有效数据")
            return {
                "success": False,
                "html_contents": html_contents,
                "error_code": ErrorCode.VL_MODEL_CALL_FAILED,
                "error_message": "所有 LLM 调用都失败",
            }

        # 后处理：清理和格式化数据
        processed_data = _post_process(merged_data)

        # 收集原始响应（用于调试）
        raw_responses = {
            r.get("prompt_name", "unknown"): r.get("raw_response", "") for r in llm_results if r.get("success")
        }

        return {
            "success": True,
            "data": processed_data,
            "html_contents": html_contents,
            "raw_responses": raw_responses,
            "llm_results_summary": {
                "total": len(llm_results),
                "success": sum(1 for r in llm_results if r.get("success")),
                "failed": sum(1 for r in llm_results if not r.get("success")),
            },
        }


def _post_process(data: dict[str, Any]) -> dict[str, Any]:
    """
    后处理提取结果

    清理和格式化数据，提高数据质量。

    Args:
        data: 原始提取数据

    Returns:
        处理后的数据
    """
    processed = {}

    for key, value in data.items():
        if value is None or value == "":
            processed[key] = None
            continue

        # 处理对象类型字段（包含子字段）
        if isinstance(value, dict):
            processed[key] = {}
            for sub_key, sub_value in value.items():
                if sub_value is None or sub_value == "":
                    processed[key][sub_key] = None
                elif isinstance(sub_value, str):
                    # 处理 HTML 标签转换
                    sub_value = sub_value.replace("&nbsp;", " ").replace("<br/>", "\n")
                    processed[key][sub_key] = sub_value.strip()
                else:
                    processed[key][sub_key] = sub_value

        # 处理数组类型字段
        elif isinstance(value, list):
            processed[key] = []
            for item in value:
                if isinstance(item, str):
                    item = item.replace("&nbsp;", " ").replace("<br/>", "\n")
                    processed[key].append(item.strip())
                else:
                    processed[key].append(item)

        # 处理字符串类型字段
        elif isinstance(value, str):
            # 处理 HTML 标签转换
            value = value.replace("&nbsp;", " ").replace("<br/>", "\n")

            # 特殊处理日期字段
            if "Date" in key or "date" in key.lower():
                processed[key] = _normalize_date(value)
            else:
                processed[key] = value.strip()

        else:
            processed[key] = value

    return processed


def _normalize_date(date_str: str) -> str | None:
    """
    标准化日期格式

    将各种日期格式转换为 YYYY-MM-DD。

    Args:
        date_str: 原始日期字符串

    Returns:
        标准化后的日期字符串，或 None
    """
    if not date_str or date_str == "null":
        return None

    # 已是标准格式
    if re.match(r"\d{4}-\d{2}-\d{2}", date_str):
        return date_str

    # 处理 YYYYMMDD 格式
    if re.match(r"\d{8}", date_str):
        return f"{date_str[:4]}-{date_str[4:6]}-{date_str[6:8]}"

    # 处理 DD/MM/YYYY 或 DD.MM.YYYY 格式
    match = re.match(r"(\d{2})[/.](\d{2})[/.](\d{4})", date_str)
    if match:
        return f"{match.group(3)}-{match.group(2)}-{match.group(1)}"

    # 处理中文日期格式
    match = re.match(r"(\d{4})年(\d{1,2})月(\d{1,2})日", date_str)
    if match:
        year = match.group(1)
        month = match.group(2).zfill(2)
        day = match.group(3).zfill(2)
        return f"{year}-{month}-{day}"

    # 无法解析，返回原始字符串
    return date_str.strip()
