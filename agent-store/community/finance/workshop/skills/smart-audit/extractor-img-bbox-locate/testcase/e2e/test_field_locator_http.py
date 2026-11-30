#!/usr/bin/env python3
"""
图像字段边界框定位 HTTP API 测试脚本

通过 skills_mcp_server 的 /skill/ 端点调用 image-field-locator 测试字段定位功能。
支持两种调用方式：
  1. 统一入口 /skill/call + skill_name
  2. 独立端点 /skill/{skill_name}

注册的 Skill 名称：
  - locate-field       : 单字段定位
  - locate-all-fields  : 批量字段定位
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
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".bmp", ".gif", ".tiff", ".webp"}


# ========== 图片加载 ==========


def load_image_from_path(image_path: str) -> str:
    """从本地路径加载图片并转换为 Base64"""
    path = Path(image_path)
    if not path.exists():
        raise FileNotFoundError(f"图片不存在: {image_path}")
    if path.suffix.lower() not in IMAGE_EXTENSIONS:
        raise ValueError(f"不支持图片格式: {path.suffix}")

    with open(path, "rb") as f:
        image_data = f.read()
    image_base64 = base64.b64encode(image_data).decode("utf-8")
    logger.info(f"加载图片: {path.name} (大小: {len(image_data) / 1024:.1f} KB)")
    return image_base64


def load_image_from_url(image_url: str, timeout: int = 30) -> str:
    """从 URL 加载图片并转换为 Base64"""
    logger.info(f"从 URL 加载图片: {image_url}")
    response = requests.get(image_url, timeout=timeout)
    if response.status_code != 200:
        raise ValueError(f"下载图片失败: HTTP {response.status_code}")

    image_data = response.content
    image_base64 = base64.b64encode(image_data).decode("utf-8")
    logger.info(f"  - 大小: {len(image_data) / 1024:.1f} KB")
    return image_base64


def load_images_from_folder(folder_path: str) -> list[str]:
    """从文件夹加载所有图片并转换为 Base64"""
    folder = Path(folder_path)
    if not folder.exists():
        raise FileNotFoundError(f"文件夹不存在: {folder_path}")

    images = []
    for file in sorted(folder.iterdir()):
        if file.is_file() and file.suffix.lower() in IMAGE_EXTENSIONS:
            with open(file, "rb") as f:
                image_data = f.read()
            images.append(base64.b64encode(image_data).decode("utf-8"))
            logger.info(f"  加载: {file.name} ({file.stat().st_size / 1024:.1f} KB)")

    if not images:
        raise ValueError(f"文件夹中没有图片: {folder_path}")
    logger.info(f"共加载 {len(images)} 张图片")
    return images


# ========== API 调用 ==========


def call_skill_call(api_url: str, skill_name: str, params: dict[str, Any], timeout: int = 300) -> dict[str, Any]:
    """
    通过 /skill/call 统一入口调用 Skill

    Args:
        api_url: 服务地址
        skill_name: Skill 名称（locate-field 或 locate-all-fields）
        params: Skill 参数
        timeout: 超时秒数
    """
    endpoint = f"{api_url}/skill/call"
    payload = {"skill_name": skill_name, "params": params}

    logger.info(f"\n调用 /skill/call | skill_name: {skill_name}")
    for k, v in params.items():
        if k == "images":
            logger.info(f"  images: {len(v)} 张图片")
        elif k == "fields":
            for fk, fv in v.items():
                logger.info(f"    {fk} = {fv}")
        else:
            logger.info(f"  {k}: {v}")

    start = time.time()
    try:
        resp = requests.post(endpoint, json=payload, headers={"Content-Type": "application/json"}, timeout=timeout)
        elapsed = time.time() - start
        logger.info(f"  HTTP {resp.status_code} | 耗时: {elapsed:.2f}s")

        if resp.status_code != 200:
            return {"success": False, "error": f"HTTP {resp.status_code}: {resp.text}"}
        return resp.json()

    except requests.Timeout:
        return {"success": False, "error": f"请求超时 (>{timeout}s)"}
    except requests.RequestException as e:
        return {"success": False, "error": str(e)}


def call_skill_standalone(api_url: str, skill_name: str, params: dict[str, Any], timeout: int = 300) -> dict[str, Any]:
    """
    通过 /skill/{skill_name} 独立端点调用

    Args:
        api_url: 服务地址
        skill_name: Skill 名称（locate-field 或 locate-all-fields）
        params: Skill 参数（直接作为请求体）
        timeout: 超时秒数
    """
    endpoint = f"{api_url}/skill/{skill_name}"
    logger.info(f"\n调用 /skill/{skill_name}")
    for k, v in params.items():
        if k == "images":
            logger.info(f"  images: {len(v)} 张图片")
        elif k == "fields":
            for fk, fv in v.items():
                logger.info(f"    {fk} = {fv}")
        else:
            logger.info(f"  {k}: {v}")

    start = time.time()
    try:
        resp = requests.post(endpoint, json=params, headers={"Content-Type": "application/json"}, timeout=timeout)
        elapsed = time.time() - start
        logger.info(f"  HTTP {resp.status_code} | 耗时: {elapsed:.2f}s")

        if resp.status_code != 200:
            return {"success": False, "error": f"HTTP {resp.status_code}: {resp.text}"}
        return resp.json()

    except requests.Timeout:
        return {"success": False, "error": f"请求超时 (>{timeout}s)"}
    except requests.RequestException as e:
        return {"success": False, "error": str(e)}


def call_locate_field(config: dict[str, Any]) -> dict[str, Any]:
    """单字段定位，config 含: api_url, images, field_name, field_value"""
    api_url = config["api_url"]
    images = config["images"]
    field_name = config["field_name"]
    field_value = config["field_value"]
    """单字段定位"""
    params = {"field_name": field_name, "field_value": field_value, "images": [image_base64], "vl_config": vl_config}

    if method == "call":
        return call_skill_call(api_url, "locate-field", params, timeout)
    else:
        return call_skill_standalone(api_url, "locate-field", params, timeout)


def call_locate_all_fields(config: dict[str, Any]) -> dict[str, Any]:
    """批量字段定位，config 含: api_url, images, fields"""
    api_url = config["api_url"]
    images = config["images"]
    fields = config["fields"]
    """批量字段定位"""
    params = {"fields": fields, "images": images, "vl_config": vl_config}

    if method == "call":
        return call_skill_call(api_url, "locate-all-fields", params, timeout)
    else:
        return call_skill_standalone(api_url, "locate-all-fields", params, timeout)


# ========== 结果打印 ==========


def print_single_result(result: dict[str, Any]):
    """打印单字段定位结果"""
    logger.info("\n" + "=" * 60)
    logger.info("单字段定位结果")
    logger.info("=" * 60)
    logger.info(f"  success:          {result.get('success')}")
    logger.info(f"  error_code:       {result.get('error_code')}")
    logger.info(f"  error_message:    {result.get('error_message')}")

    if result.get("success"):
        data = result.get("data", result)
        bbox = data.get("bbox")
        if bbox:
            logger.info(f"  bbox:             {bbox}")
            logger.info(f"    x1={bbox[0]}, y1={bbox[1]}, x2={bbox[2]}, y2={bbox[3]}")
            w = bbox[2] - bbox[0]
            h = bbox[3] - bbox[1]
            logger.info(f"    宽度: {w / 10:.1f}% | 高度: {h / 10:.1f}%")
        else:
            logger.info("  bbox: 无")
    else:
        logger.info(f"  错误: {result.get('error_message') or result.get('error')}")


def print_batch_result(result: dict[str, Any]):
    """打印批量定位结果"""
    logger.info("\n" + "=" * 60)
    logger.info("批量定位结果")
    logger.info("=" * 60)
    logger.info(f"  success:          {result.get('success')}")
    logger.info(f"  error_code:       {result.get('error_code')}")
    logger.info(f"  error_message:    {result.get('error_message')}")

    if result.get("success"):
        data = result.get("data", result)
        bboxes = data.get("bboxes", {})
        if bboxes:
            logger.info(f"  找到 {len(bboxes)} 个字段坐标:")
            for field_name, bbox in bboxes.items():
                if len(bbox) == 5:
                    page, x1, y1, x2, y2 = bbox
                    logger.info(f"    {field_name}: page={page}, [{x1},{y1},{x2},{y2}]")
                    w = x2 - x1
                    h = y2 - y1
                    logger.info(f"             宽={w / 10:.1f}% 高={h / 10:.1f}%")
                elif len(bbox) == 4:
                    logger.info(f"    {field_name}: [{','.join(str(x) for x in bbox)}]")
                else:
                    logger.info(f"    {field_name}: {bbox}")
        else:
            logger.info("  未找到任何字段坐标")
    else:
        logger.info(f"  错误: {result.get('error_message') or result.get('error')}")


def print_raw_result(result: dict[str, Any]):
    """打印完整 JSON 原始响应"""
    logger.info("\n[原始响应]")
    logger.info(json.dumps(result, ensure_ascii=False, indent=2))


# ========== 主函数 ==========


def main():
    parser = argparse.ArgumentParser(
        description="图像字段边界框定位 HTTP API 测试脚本",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""
调用方式 (--method):
  call        - 统一入口 /skill/call + skill_name 参数
  standalone  - 独立端点 /skill/{skill_name}

示例:
  # 单字段定位（统一入口）
  python test_field_locator_http.py --mode single --method call \\
      --input voucher.jpg --field-name 收款人 --field-value 客户A \\
      --vl-api-key __YOUR_API_KEY__

  # 单字段定位（独立端点）
  python test_field_locator_http.py --mode single --method standalone \\
      --input voucher.jpg --field-name 收款人 --field-value 客户A \\
      --vl-api-key __YOUR_API_KEY__ --vl-model __YOUR_MODEL_NAME__

  # 批量定位（指定字段）
  python test_field_locator_http.py --mode batch \\
      --input voucher.jpg --fields "收款人=客户A,金额=10000.00,日期=2026-04-19" \\
      --vl-api-key __YOUR_API_KEY__


  # 批量定位（从 JSON 文件读取字段）
  python test_field_locator_http.py --mode batch \\
      --input voucher.jpg --fields-file tests/sample_fields.json \\
      --vl-api-key __YOUR_API_KEY__

  # 多页凭证批量定位
  python test_field_locator_http.py --mode batch \\
      --input ./pages/ --fields "信用证号=LC12345,开证行=示例银行" \\
      --vl-api-key __YOUR_API_KEY__ --vl-model __YOUR_MODEL_NAME__


  # 列出所有已注册的 Skill
  python test_field_locator_http.py --list-skills
""",
    )

    # 列出已注册 Skill
    parser.add_argument("--list-skills", action="store_true", help="列出所有已注册的 Skill 并退出")

    # 调用方式
    parser.add_argument(
        "--method",
        type=str,
        default="call",
        choices=["call", "standalone"],
        help="调用方式: call=/skill/call统一入口, standalone=/skill/{name}独立端点 (默认: call)",
    )

    # 模式选择
    parser.add_argument(
        "--mode",
        type=str,
        default="batch",
        choices=["single", "batch"],
        help="定位模式: single=单字段, batch=批量 (默认: batch)",
    )

    # 图片来源
    img_group = parser.add_mutually_exclusive_group()
    img_group.add_argument("--input", type=str, help="输入图片路径（单张或文件夹）")
    img_group.add_argument("--url", type=str, help="图片 URL")

    # 单字段模式参数
    parser.add_argument("--field-name", type=str, help="字段名称（single 模式必填）")
    parser.add_argument("--field-value", type=str, help="字段值（single 模式必填）")

    # 批量模式参数
    parser.add_argument("--fields", type=str, help="字段列表，格式: 字段1=值1,字段2=值2（batch 模式）")
    parser.add_argument("--fields-file", type=str, help="字段 JSON 文件路径（batch 模式，与 --fields 二选一）")

    # VL 模型配置
    parser.add_argument("--vl-api-key", type=str, required=True, help="VL 模型 API 密钥")
    parser.add_argument(
        "--vl-api-url", type=str, default="__YOUR_BASE_URL__", help="VL API 端点 (默认: __YOUR_BASE_URL__)"
    )
    parser.add_argument(
        "--vl-model", type=str, default="__YOUR_MODEL_NAME__", help="VL 模型名称 (默认: __YOUR_MODEL_NAME__)"
    )
    parser.add_argument("--vl-timeout", type=int, default=180, help="VL 模型请求超时秒数 (默认: 180)")

    # 通用参数
    parser.add_argument(
        "--api-url", type=str, default="http://localhost:8005", help="API 地址 (默认: http://localhost:8005)"
    )
    parser.add_argument("--timeout", type=int, default=300, help="HTTP 请求超时秒数 (默认: 300)")
    parser.add_argument("--output", type=str, default=None, help="输出 JSON 文件路径 (可选)")
    parser.add_argument("--raw", action="store_true", help="打印原始 JSON 响应")

    args = parser.parse_args()

    # ===== 列出 Skill =====
    if args.list_skills:
        resp = requests.get(f"{args.api_url}/skill/list", timeout=10)
        if resp.status_code == 200:
            data = resp.json()
            logger.info(f"\n已注册 {data.get('count', 0)} 个 Skill:")
            for s in data.get("skills", []):
                logger.info(f"  - {s['name']}: {s.get('description', '')}")
        else:
            logger.info(f"请求失败: HTTP {resp.status_code}: {resp.text}")
        sys.exit(0)

    # ===== 参数校验 =====
    if not args.input and not args.url:
        logger.info("错误: 必须指定 --input 或 --url")
        sys.exit(1)

    if args.mode == "single":
        if not args.field_name or not args.field_value:
            logger.info("错误: single 模式必须指定 --field-name 和 --field-value")
            sys.exit(1)
    elif args.mode == "batch":
        if not args.fields and not args.fields_file:
            logger.info("错误: batch 模式必须指定 --fields 或 --fields-file")
            sys.exit(1)

    # ===== 加载图片 =====
    logger.info("=" * 60)
    logger.info("图像字段边界框定位 HTTP API 测试")
    logger.info("=" * 60)
    logger.info(f"模式:   {args.mode}")
    logger.info(f"调用:   {args.method}")
    logger.info(f"端点:   {'/skill/call' if args.method == 'call' else '/skill/{skill_name}'}")

    images = []
    try:
        if args.url:
            images = [load_image_from_url(args.url)]
        elif args.input:
            input_path = Path(args.input)
            if input_path.is_file():
                images = [load_image_from_path(args.input)]
            elif input_path.is_dir():
                images = load_images_from_folder(args.input)
            else:
                raise FileNotFoundError(f"路径不存在: {args.input}")
    except Exception as e:
        logger.info(f"加载图片失败: {e}")
        sys.exit(1)

    # ===== 执行调用 =====
    vl_config = {
        "api_key": args.vl_api_key,
        "api_url": args.vl_api_url,
        "model": args.vl_model,
        "timeout": args.vl_timeout,
    }

    if args.mode == "single":
        result = call_locate_field(
            api_url=args.api_url,
            method=args.method,
            image_base64=images[0],
            field_name=args.field_name,
            field_value=args.field_value,
            vl_config=vl_config,
            timeout=args.timeout,
        )
        print_single_result(result)

    else:
        # 解析字段
        fields = {}
        if args.fields_file:
            fields_path = Path(args.fields_file)
            if not fields_path.exists():
                logger.info(f"字段文件不存在: {args.fields_file}")
                sys.exit(1)
            with open(fields_path, encoding="utf-8") as f:
                data = json.load(f)
            fields = data.get("fields", data)
            logger.info(f"从文件加载 {len(fields)} 个字段")
        else:
            for item in args.fields.split(","):
                item = item.strip()
                if "=" in item:
                    key, val = item.split("=", 1)
                    fields[key.strip()] = val.strip()
            logger.info(f"解析 {len(fields)} 个字段")

        result = call_locate_all_fields(
            api_url=args.api_url,
            method=args.method,
            images=images,
            fields=fields,
            vl_config=vl_config,
            timeout=args.timeout,
        )
        print_batch_result(result)

    # ===== 原始响应 =====
    if args.raw:
        print_raw_result(result)

    # ===== 保存结果 =====
    if args.output:
        output_file = Path(args.output)
        output_file.parent.mkdir(parents=True, exist_ok=True)
        with open(output_file, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        logger.info(f"\n结果已保存: {output_file}")

    # ===== 退出状态 =====
    if result.get("success"):
        logger.info("\n测试成功!")
        sys.exit(0)
    else:
        logger.info("\n测试失败!")
        sys.exit(1)


if __name__ == "__main__":
    main()
