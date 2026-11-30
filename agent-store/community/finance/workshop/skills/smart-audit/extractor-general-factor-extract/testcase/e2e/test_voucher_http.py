#!/usr/bin/env python3
"""
凭证提取 HTTP API 测试脚本

通过 HTTP API 调用 credential-extractor skill 测试各种凭证类型的提取。
支持 skills/credential-extractor/src/prompts 下所有凭证类型的测试。
"""

import argparse
import logging

logger = logging.getLogger(__name__)
import base64
import json
import sys
import time
from pathlib import Path
from typing import Any

import requests

# 支持的图片格式
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".bmp", ".gif", ".tiff", ".webf"}


def get_available_voucher_types(prompts_dir: str) -> list[str]:
    """
    获取可用的凭证类型列表

    Args:
        prompts_dir: prompts 目录路径

    Returns:
        凭证类型列表
    """
    prompts_path = Path(prompts_dir)
    if not prompts_path.exists():
        return []

    types = []
    for file in prompts_path.iterdir():
        if file.is_file() and file.suffix.lower() == ".md":
            # 文件名（不含扩展名）即为凭证类型
            voucher_type = file.stem
            types.append(voucher_type)

    return sorted(types)


def load_image_from_path(image_path: str) -> str:
    """
    从本地路径加载图片并转换为 Base64

    Args:
        image_path: 图片路径

    Returns:
        Base64 编码的图片
    """
    path = Path(image_path)
    if not path.exists():
        raise FileNotFoundError(f"图片不存在: {image_path}")

    if path.suffix.lower() not in IMAGE_EXTENSIONS:
        raise ValueError(f"不支持图片格式: {path.suffix}")

    with open(path, "rb") as f:
        image_data = f.read()

    image_base64 = base64.b64encode(image_data).decode("utf-8")
    logger.info(f"加载图片: {path.name}")
    logger.info(f"  - 文件大小: {len(image_data) / 1024:.1f} KB")
    logger.info(f"  - Base64长度: {len(image_base64)}")

    return image_base64


def load_image_from_url(image_url: str, timeout: int = 30) -> str:
    """
    从 URL 加载图片并转换为 Base64

    Args:
        image_url: 图片 URL
        timeout: 请求超时时间

    Returns:
        Base64 编码的图片
    """
    logger.info(f"从 URL 加载图片: {image_url}")

    response = requests.get(image_url, timeout=timeout)
    if response.status_code != 200:
        raise ValueError(f"下载图片失败: HTTP {response.status_code}")

    image_data = response.content
    image_base64 = base64.b64encode(image_data).decode("utf-8")
    logger.info(f"  - 文件大小: {len(image_data) / 1024:.1f} KB")
    logger.info(f"  - Base64长度: {len(image_base64)}")

    return image_base64


def load_images_from_folder(folder_path: str) -> list[str]:
    """
    从文件夹加载所有图片并转换为 Base64

    Args:
        folder_path: 图片文件夹路径

    Returns:
        Base64 编码的图片列表
    """
    folder = Path(folder_path)
    if not folder.exists():
        raise FileNotFoundError(f"文件夹不存在: {folder_path}")

    images = []
    for file in sorted(folder.iterdir()):
        if file.is_file() and file.suffix.lower() in IMAGE_EXTENSIONS:
            logger.info(f"加载图片: {file.name}")
            with open(file, "rb") as f:
                image_base64 = base64.b64encode(f.read()).decode("utf-8")
            images.append(image_base64)
            logger.info(f"  - 大小: {file.stat().st_size / 1024:.1f} KB")

    if not images:
        raise ValueError(f"文件夹中没有找到图片: {folder_path}")

    logger.info(f"\n共加载 {len(images)} 张图片")
    return images


def call_credential_extractor(config: dict[str, Any]) -> dict[str, Any]:
    """HTTP API 调用封装，config 含: api_url, credential_type, images, vl_config, llm_config, timeout"""
    api_url = config["api_url"]
    credential_type = config["credential_type"]
    images = config["images"]
    vl_config = config["vl_config"]
    llm_config = config.get("llm_config")
    timeout = config.get("timeout", 600)
    """
    通过 HTTP API 调用 credential-extractor

    Args:
        api_url: API 地址（如 http://localhost:8005）
        credential_type: 凭证类型
        images: Base64 图片列表
        vl_config: VL 模型配置
        llm_config: LLM 模型配置（可选，仅信用证等多图片流程需要）
        timeout: 请求超时时间

    Returns:
        API 响应结果
    """
    endpoint = f"{api_url}/skill/call"

    payload = {
        "skill_name": "credential-extractor",
        "params": {"credential_type": credential_type, "images": images, "vl_config": vl_config},
    }

    # 如果有 LLM 配置，添加到 params
    if llm_config:
        payload["params"]["llm_config"] = llm_config

    logger.info(f"\n调用 API: {endpoint}")
    logger.info(f"凭证类型: {credential_type}")
    logger.info(f"图片数量: {len(images)}")
    logger.info(f"VL模型: {vl_config.get('model')}")
    logger.info(f"超时时间: {timeout}s")

    start_time = time.time()

    try:
        response = requests.post(endpoint, json=payload, headers={"Content-Type": "application/json"}, timeout=timeout)

        duration = time.time() - start_time
        logger.info(f"\nHTTP 状态码: {response.status_code}")
        logger.info(f"请求耗时: {duration:.2f}s")

        if response.status_code != 200:
            logger.info(f"错误响应: {response.text}")
            return {"success": False, "error": f"HTTP {response.status_code}: {response.text}"}

        return response.json()

    except requests.Timeout:
        duration = time.time() - start_time
        logger.info(f"\n请求超时 ({duration:.2f}s)")
        return {"success": False, "error": f"请求超时 (>{timeout}s)"}
    except requests.RequestException as e:
        duration = time.time() - start_time
        logger.info(f"\n请求异常 ({duration:.2f}s): {e}")
        return {"success": False, "error": str(e)}


def print_result(result: dict[str, Any], show_details: bool = False):
    """
    打印提取结果

    Args:
        result: API 响应结果
        show_details: 是否显示详细内容（如HTML）
    """
    logger.info("\n" + "=" * 60)
    logger.info("提取结果")
    logger.info("=" * 60)

    # 外层响应
    logger.info(f"\n[API响应]")
    logger.info(f"  success: {result.get('success')}")
    logger.info(f"  error_code: {result.get('error_code')}")
    logger.info(f"  error_message: {result.get('error_message')}")

    if not result.get("success"):
        logger.info("\n提取失败!")
        return

    # 内层 data
    data = result.get("data", {})
    if not data:
        logger.info("  data: 无数据")
        return

    logger.info(f"\n[提取结果]")
    logger.info(f"  success: {data.get('success')}")
    logger.info(f"  error_code: {data.get('error_code')}")
    logger.info(f"  error_message: {data.get('error_message')}")

    # matched_status
    matched_status = data.get("matched_status", {})
    if matched_status:
        logger.info(f"\n[匹配状态]")
        logger.info(f"  credential_type: {matched_status.get('credential_type')}")
        logger.info(f"  matched_skill: {matched_status.get('matched_skill')}")
        logger.info(f"  matched_prompt: {matched_status.get('matched_prompt')}")

    # 提取数据
    extracted_data = data.get("data", {})
    if extracted_data:
        logger.info(f"\n[提取数据]")
        logger.info(json.dumps(extracted_data, ensure_ascii=False, indent=2))

    # HTML 内容（仅信用证）
    html_contents = data.get("html_contents", [])
    if html_contents and show_details:
        logger.info(f"\n[HTML内容] ({len(html_contents)}页)")
        for i, html in enumerate(html_contents):
            logger.info(f"\n  --- 第 {i + 1} 页 HTML (长度: {len(html)}) ---")
            if len(html) > 500:
                logger.info(f"  {html[:500]}...")
            else:
                logger.info(f"  {html}")

    # 原始响应
    raw_response = data.get("raw_response")
    if raw_response and not extracted_data and show_details:
        logger.info(f"\n[原始响应]")
        if len(raw_response) > 500:
            logger.info(f"  {raw_response[:500]}...")
        else:
            logger.info(f"  {raw_response}")


def save_result(result: dict[str, Any], output_path: str):
    """
    保存结果到文件

    Args:
        result: API 响应结果
        output_path: 输出文件路径
    """
    output_file = Path(output_path)
    output_file.parent.mkdir(parents=True, exist_ok=True)

    with open(output_file, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)

    logger.info(f"\n结果已保存到: {output_file}")


def main():
    """主函数"""
    # 获取 prompts 目录路径
    script_dir = Path(__file__).parent
    prompts_dir = script_dir.parent / "src" / "prompts"

    # 获取可用凭证类型
    available_types = get_available_voucher_types(str(prompts_dir))

    parser = argparse.ArgumentParser(
        description="凭证提取 HTTP API 测试脚本",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=f"""
可用凭证类型:
  {", ".join(available_types) if available_types else "未找到 prompts 配置"}

示例:
  # 提取电汇凭证
  python test_voucher_http.py --input image.jpg --type 电汇凭证 --vl-api-key __YOUR_API_KEY__

  # 提取信用证（支持多图）
  python test_voucher_http.py --input ./images/ --type 信用证 --vl-api-key __YOUR_API_KEY__

  # 从 URL 加载图片
  python test_voucher_http.py --url https://example.com/image.jpg --type 增值税专用发票 --vl-api-key __YOUR_API_KEY__
""",
    )

    parser.add_argument("--input", type=str, default=None, help="输入图片路径（单张图片或文件夹）")

    parser.add_argument("--url", type=str, default=None, help="图片 URL（网络图片）")

    parser.add_argument(
        "--type",
        type=str,
        default="电汇凭证",
        choices=available_types + ["信用证"],  # 信用证有专用skill
        help=f"凭证类型 (默认: 电汇凭证)",
    )

    parser.add_argument(
        "--api-url", type=str, default="http://localhost:8005", help="API 地址 (默认: http://localhost:8005)"
    )

    parser.add_argument("--vl-api-key", type=str, required=True, help="VL 模型 API 密钥")

    parser.add_argument(
        "--vl-api-url", type=str, default="__YOUR_BASE_URL__", help="VL API 端点 (默认: __YOUR_BASE_URL__)"
    )

    parser.add_argument(
        "--vl-model", type=str, default="__YOUR_VL_MODEL__", help="VL 模型名称 (默认: __YOUR_VL_MODEL__)"
    )

    parser.add_argument("--vl-timeout", type=int, default=300, help="VL 模型请求超时时间 (秒, 默认: 300)")

    parser.add_argument(
        "--llm-api-key",
        type=str,
        default=None,
        help="LLM 模型 API 密钥 (信用证等多图片流程可能需要，默认使用 VL API 密钥)",
    )

    parser.add_argument(
        "--llm-api-url", type=str, default=None, help="LLM API 端点 (信用证等多图片流程可能需要，默认使用 VL API 端点)"
    )

    parser.add_argument("--llm-model", type=str, default=None, help="LLM 模型名称 (信用证等多图片流程可能需要)")

    parser.add_argument("--output", type=str, default=None, help="输出 JSON 文件路径 (可选)")

    parser.add_argument("--show-details", action="store_true", help="显示详细内容（如HTML）")

    parser.add_argument("--timeout", type=int, default=600, help="HTTP 请求超时时间 (秒, 默认: 600)")

    args = parser.parse_args()

    # 验证输入参数
    if not args.input and not args.url:
        logger.info("错误: 必须指定 --input 或 --url")
        sys.exit(1)

    logger.info("=" * 60)
    logger.info("凭证提取 HTTP API 测试")
    logger.info("=" * 60)
    logger.info(f"凭证类型: {args.type}")

    # 加载图片
    images = []
    try:
        if args.url:
            # 从 URL 加载
            images = [load_image_from_url(args.url)]
        elif args.input:
            input_path = Path(args.input)
            if input_path.is_file():
                # 单张图片
                images = [load_image_from_path(args.input)]
            elif input_path.is_dir():
                # 文件夹
                images = load_images_from_folder(args.input)
            else:
                raise FileNotFoundError(f"路径不存在: {args.input}")
    except Exception as e:
        logger.info(f"加载图片失败: {e}")
        sys.exit(1)

    # 构建 VL 配置
    vl_config = {
        "api_key": args.vl_api_key,
        "api_url": args.vl_api_url,
        "model": args.vl_model,
        "timeout": args.vl_timeout,
    }

    # 构建 LLM 配置（仅信用证等多图片流程需要）
    llm_config = None
    if args.type == "信用证" or args.llm_model:
        llm_config = {
            "api_key": args.llm_api_key or args.vl_api_key,
            "api_url": args.llm_api_url or args.vl_api_url,
            "model": args.llm_model or args.vl_model,
            "max_tokens": 4096,
        }
        logger.info(f"LLM模型: {llm_config.get('model')}")

    # 调用 API
    result = call_credential_extractor(
        api_url=args.api_url,
        credential_type=args.type,
        images=images,
        vl_config=vl_config,
        llm_config=llm_config,
        timeout=args.timeout,
    )

    # 打印结果
    print_result(result, show_details=args.show_details)

    # 保存结果
    if args.output:
        save_result(result, args.output)

    # 返回状态码
    if result.get("success") and result.get("data", {}).get("success"):
        logger.info("\n测试成功!")
        sys.exit(0)
    else:
        logger.info("\n测试失败!")
        sys.exit(1)


if __name__ == "__main__":
    main()
