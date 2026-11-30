#!/usr/bin/env python3
"""
贷款申请表提取 HTTP API 测试脚本

通过 HTTP API 调用 credential-extractor skill 测试贷款申请表提取流程。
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
    """HTTP API 调用封装，config 含: api_url, credential_type, images, vl_config, timeout"""
    api_url = config["api_url"]
    credential_type = config["credential_type"]
    images = config["images"]
    vl_config = config["vl_config"]
    timeout = config.get("timeout", 120)
    """
    通过 HTTP API 调用 credential-extractor

    Args:
        api_url: API 地址（如 http://localhost:8005）
        credential_type: 凭证类型（"贷款申请表"）
        images: Base64 图片列表
        vl_config: VL 模型配置
        timeout: 请求超时时间

    Returns:
        API 响应结果
    """
    endpoint = f"{api_url}/skill/call"

    payload = {
        "skill_name": "credential-extractor",
        "params": {"credential_type": credential_type, "images": images, "vl_config": vl_config},
    }

    logger.info(f"\n调用 API: {endpoint}")
    logger.info(f"凭证类型: {credential_type}")
    logger.info(f"VL模型: {vl_config.get('model')}")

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


def print_result(result: dict[str, Any]):
    """
    打印提取结果

    Args:
        result: API 响应结果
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
        logger.info(f"\n[基本信息]")
        basic_fields = ["表单全称", "申请日期", "经办机构"]
        for field in basic_fields:
            value = extracted_data.get(field, "")
            logger.info(f"  {field}: {value if value else '(空)'}")

        logger.info(f"\n[主申请人信息]")
        applicant_fields = [
            "主申请人-姓名",
            "主申请人-性别",
            "主申请人-证件类型",
            "主申请人-证件号码",
            "主申请人-联系电话",
            "主申请人-婚姻状况",
            "主申请人-工作单位",
            "主申请人-职业",
            "主申请人-学历",
        ]
        for field in applicant_fields:
            value = extracted_data.get(field, "")
            field_name = field.replace("主申请人-", "")
            logger.info(f"  {field_name}: {value if value else '(空)'}")

        # 共同申请人
        logger.info(f"\n[共同申请人]")
        for i in range(1, 4):
            name_field = f"其他共同申请人{i}-姓名"
            if extracted_data.get(name_field):
                logger.info(f"\n  --- 共同申请人 {i} ---")
                fields = [
                    f"其他共同申请人{i}-姓名",
                    f"其他共同申请人{i}-与主申请人关系",
                    f"其他共同申请人{i}-联系电话",
                    f"其他共同申请人{i}-工作单位",
                    f"其他共同申请人{i}-职业",
                ]
                for field in fields:
                    value = extracted_data.get(field, "")
                    field_name = field.replace(f"其他共同申请人{i}-", "")
                    logger.info(f"    {field_name}: {value if value else '(空)'}")

        # 保证人
        logger.info(f"\n[保证人]")
        has_guarantor = False
        for i in range(1, 4):
            name_field = f"保证人{i}-姓名（企业名称）" if i <= 2 else f"保证人{i}-姓名/企业名称"
            if extracted_data.get(name_field):
                has_guarantor = True
                logger.info(f"\n  --- 保证人 {i} ---")
                fields = [name_field, f"保证人{i}-证件类型", f"保证人{i}-联系电话", f"保证人{i}-与申请人关系"]
                for field in fields:
                    value = extracted_data.get(field, "")
                    field_name = field.replace(f"保证人{i}-", "").replace("（企业名称）", "").replace("/企业名称", "")
                    logger.info(f"    {field_name}: {value if value else '(空)'}")

        if not has_guarantor:
            logger.info("  (无保证人)")

        logger.info(f"\n[借款信息]")
        loan_fields = ["借款用途", "担保方式", "申请金额", "申请期限", "利率调整方式", "还款方式", "是否公积金组合贷款"]
        for field in loan_fields:
            value = extracted_data.get(field, "")
            logger.info(f"  {field}: {value if value else '(空)'}")

        logger.info(f"\n[抵押物信息]")
        collateral_fields = ["抵押物地址", "抵押物现状", "成交价", "首付款金额"]
        for field in collateral_fields:
            value = extracted_data.get(field, "")
            logger.info(f"  {field}: {value if value else '(空)'}")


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
    parser = argparse.ArgumentParser(description="贷款申请表提取 HTTP API 测试脚本")

    parser.add_argument("--input", type=str, required=True, help="输入图片文件夹路径")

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

    parser.add_argument("--output", type=str, default=None, help="输出 JSON 文件路径 (可选)")

    parser.add_argument("--timeout", type=int, default=120, help="请求超时时间 (秒, 默认: 120)")

    args = parser.parse_args()

    logger.info("=" * 60)
    logger.info("贷款申请表提取 HTTP API 测试")
    logger.info("=" * 60)

    # 加载图片
    try:
        images = load_images_from_folder(args.input)
    except Exception as e:
        logger.info(f"加载图片失败: {e}")
        sys.exit(1)

    # 构建 VL 配置
    vl_config = {"api_key": args.vl_api_key, "api_url": args.vl_api_url, "model": args.vl_model}

    # 调用 API
    result = call_credential_extractor(
        api_url=args.api_url, credential_type="贷款申请表", images=images, vl_config=vl_config, timeout=args.timeout
    )

    # 打印结果
    print_result(result)

    # 保存结果
    if args.output:
        save_result(result, args.output)

    # 返回状态码
    if result.get("success") and result.get("data", {}).get("success"):
        logger.info("\n✅ 测试成功!")
        sys.exit(0)
    else:
        logger.info("\n❌ 测试失败!")
        sys.exit(1)


if __name__ == "__main__":
    main()
