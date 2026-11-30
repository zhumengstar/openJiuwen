#!/usr/bin/env python3
"""
信用证提取 HTTP API 测试脚本

通过 HTTP API 调用 credential-extractor skill 测试信用证两阶段提取流程。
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

    # 支持的图片格式
    image_extensions = {".jpg", ".jpeg", ".png", ".bmp", ".gif", ".tiff"}

    images = []
    for file in sorted(folder.iterdir()):
        if file.is_file() and file.suffix.lower() in image_extensions:
            logger.info(f"加载图片: {file.name}")
            with open(file, "rb") as f:
                image_base64 = base64.b64encode(f.read()).decode("utf-8")
                images.append(image_base64)
            logger.info(f"  - 大小: {file.stat().st_size / 1024:.1f} KB, Base64长度: {len(image_base64)}")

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
    timeout = config.get("timeout", 120)
    """
    通过 HTTP API 调用 credential-extractor

    Args:
        api_url: API 地址（如 http://localhost:8005）
        credential_type: 凭证类型（"信用证"）
        images: Base64 图片列表
        vl_config: VL 模型配置
        llm_config: LLM 模型配置（可选）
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
    logger.info(f"VL模型: {vl_config.get('model')}")
    if llm_config:
        logger.info(f"LLM模型: {llm_config.get('model')}")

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


def print_result(result: dict[str, Any], show_html: bool = False):
    """
    打印提取结果

    Args:
        result: API 响应结果
        show_html: 是否显示 HTML 内容
    """
    logger.info("\n" + "=" * 60)
    logger.info("提取结果")
    logger.info("=" * 60)

    # 外层响应
    logger.info(f"\n[外层响应]")
    logger.info(f"  success: {result.get('success')}")
    logger.info(f"  error_code: {result.get('error_code')}")
    logger.info(f"  error_message: {result.get('error_message')}")

    # 内层 data
    data = result.get("data", {})
    if not data:
        logger.info("  data: 无数据")
        return

    logger.info(f"\n[内层 data]")
    logger.info(f"  success: {data.get('success')}")
    logger.info(f"  error_code: {data.get('error_code')}")
    logger.info(f"  error_message: {data.get('error_message')}")

    # matched_status
    matched_status = data.get("matched_status", {})
    logger.info(f"\n[匹配状态]")
    logger.info(f"  credential_type: {matched_status.get('credential_type')}")
    logger.info(f"  matched_skill: {matched_status.get('matched_skill')}")
    logger.info(f"  matched_prompt: {matched_status.get('matched_prompt')}")

    # 提取数据
    extracted_data = data.get("data", {})
    if extracted_data:
        logger.info(f"\n[提取数据]")
        for key, value in extracted_data.items():
            if value is None:
                logger.info(f"  {key}: null")
            elif isinstance(value, dict):
                logger.info(f"  {key}:")
                for sub_key, sub_value in value.items():
                    logger.info(f"    {sub_key}: {sub_value}")
            elif isinstance(value, list):
                logger.info(f"  {key}: [{len(value)}项]")
                for i, item in enumerate(value[:3]):  # 只显示前3项
                    logger.info(f"    [{i + 1}] {item[:100] if len(str(item)) > 100 else item}")
                if len(value) > 3:
                    logger.info(f"    ... 共 {len(value)} 项")
            else:
                # 截断长字符串
                str_value = str(value)
                if len(str_value) > 100:
                    logger.info(f"  {key}: {str_value[:100]}...")
                else:
                    logger.info(f"  {key}: {str_value}")

    # HTML 内容
    html_contents = data.get("html_contents", [])
    if html_contents and show_html:
        logger.info(f"\n[HTML内容] ({len(html_contents)}页)")
        for i, html in enumerate(html_contents):
            logger.info(f"\n  --- 第 {i + 1} 页 HTML (长度: {len(html)}) ---")
            # 显示前500字符
            if len(html) > 500:
                logger.info(f"  {html[:500]}...")
            else:
                logger.info(f"  {html}")

    # 原始响应
    raw_response = data.get("raw_response")
    if raw_response and not extracted_data:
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
    parser = argparse.ArgumentParser(description="信用证提取 HTTP API 测试脚本")

    parser.add_argument("--input", type=str, required=True, help="输入图片文件夹路径")

    parser.add_argument(
        "--api-url", type=str, default="http://localhost:8005", help="API 地址 (默认: http://localhost:8005)"
    )

    parser.add_argument("--vl-api-key", type=str, required=True, help="VL 模型 API 密钥")

    parser.add_argument("--vl-api-url", type=str, default="__YOUR_BASE_URL__", help="VL API 端点")

    parser.add_argument(
        "--vl-model", type=str, default="__YOUR_VL_MODEL__", help="VL 模型名称 (默认: __YOUR_VL_MODEL__)"
    )

    parser.add_argument("--llm-api-key", type=str, default=None, help="LLM 模型 API 密钥 (默认使用 VL API 密钥)")

    parser.add_argument("--llm-api-url", type=str, default="__YOUR_BASE_URL__", help="LLM API 端点 ")

    parser.add_argument(
        "--llm-model", type=str, default="__YOUR_LLM_MODEL__", help="LLM 模型名称 (默认: __YOUR_LLM_MODEL__)"
    )

    parser.add_argument("--output", type=str, default=None, help="输出 JSON 文件路径 (可选)")

    parser.add_argument("--show-html", action="store_true", help="显示 HTML 内容")

    parser.add_argument("--timeout", type=int, default=1200, help="请求超时时间 (秒, 默认: 120)")

    args = parser.parse_args()

    logger.info("=" * 60)
    logger.info("信用证提取 HTTP API 测试")
    logger.info("=" * 60)

    # 加载图片
    try:
        images = load_images_from_folder(args.input)
    except Exception as e:
        logger.info(f"加载图片失败: {e}")
        sys.exit(1)

    # 构建 VL 配置
    vl_config = {"api_key": args.vl_api_key, "api_url": args.vl_api_url, "model": args.vl_model}

    # 构建 LLM 配置
    llm_config = None
    if args.llm_api_key or args.llm_api_url or args.llm_model:
        llm_config = {
            "api_key": args.llm_api_key or args.vl_api_key,
            "api_url": args.llm_api_url or args.vl_api_url,
            "model": args.llm_model,
            "max_tokens": 4096,
        }

    # 调用 API
    result = call_credential_extractor(
        api_url=args.api_url,
        credential_type="信用证",
        images=images,
        vl_config=vl_config,
        llm_config=llm_config,
        timeout=args.timeout,
    )

    # 打印结果
    print_result(result, show_html=args.show_html)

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
