#!/usr/bin/env python3
"""
测试在openjiuwen Sandbox容器中调用外部大模型API（OpenAI兼容接口）
"""

import logging

logger = logging.getLogger(__name__)

import json
import os
import urllib.request


def test_external_api():
    # pylint: disable=invalid-name
    # 配置（从环境变量读取，勿硬编码）
    ext_api_key = os.getenv("EXT_LLM_API_KEY", "")
    ext_base_url = os.getenv("EXT_LLM_BASE_URL", "")  # OpenAI兼容接口地址
    ext_model = os.getenv("EXT_LLM_MODEL", "")  # 模型名称

    # 配置SSRF代理
    logger.info("=" * 50)
    logger.info("1. 配置SSRF代理...")
    proxy_url = os.getenv("SSRF_PROXY_URL", "https://ssrf_proxy:3128")  # nosec B310
    logger.info(f"代理地址: {proxy_url}")

    # 设置代理环境变量
    os.environ["http_proxy"] = proxy_url
    os.environ["https_proxy"] = proxy_url

    # 使用代理
    proxy_handler = urllib.request.ProxyHandler({"http": proxy_url, "https": proxy_url})
    opener = urllib.request.build_opener(proxy_handler)
    urllib.request.install_opener(opener)
    logger.info("✓ SSRF代理已配置")

    # SSL：使用 Python 默认证书验证（不手动操作 SSL 上下文）
    # 如测试环境代理无有效证书，可设环境变量 PYTHONHTTPSVERIFY=0
    logger.info("使用默认SSL证书验证")

    # 构建请求
    logger.info("\n" + "=" * 50)
    logger.info("3. 构建API请求...")
    api_url = f"{ext_base_url}/chat/completions"
    logger.info(f"API URL: {api_url}")

    headers = {"Authorization": f"Bearer {ext_api_key}", "Content-Type": "application/json"}

    data = {
        "model": ext_model,
        "messages": [{"role": "user", "content": "你好，请简单介绍一下你自己"}],
        "temperature": 0.7,
        "enable_thinking": False,  # 关闭深度思考模式，简化响应
    }

    logger.info(f"请求数据: {json.dumps(data, ensure_ascii=False)}")

    # 发送请求
    logger.info("\n" + "=" * 50)
    logger.info("4. 发送API请求...")
    try:
        data_bytes = json.dumps(data, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(api_url, data=data_bytes, headers=headers, method="POST")

        logger.info(f"开始请求，超时时间: 15秒...")
        with urllib.request.urlopen(req, timeout=15) as r:
            logger.info(f"✓ 连接成功，状态码: {r.status}")
            logger.info(f"响应头: {dict(r.headers)}")

            res = json.load(r)
            logger.info(f"\n✓ 响应数据: {json.dumps(res, ensure_ascii=False, indent=2)}")

            # 提取回答
            answer = res.get("choices", [{}])[0].get("message", {}).get("content", "")
            logger.info(f"\n{'=' * 50}")
            logger.info(f"模型回答:")
            logger.info(f"{answer}")
            logger.info(f"{'=' * 50}")
            return True

    except urllib.error.HTTPError as e:
        logger.info(f"✗ HTTP错误: {e.code} - {e.reason}")
        try:
            error_body = e.read().decode("utf-8")
            logger.info(f"  响应内容: {error_body}")
        except Exception:
            logger.info(f"  响应: {e.read()}")
        return False
    except urllib.error.URLError as e:
        logger.info(f"✗ URL错误: {e}")
        logger.info(f"  原因: {e.reason if hasattr(e, 'reason') else 'Unknown'}")
        return False
    except Exception as e:
        logger.info(f"✗ 其他错误: {type(e).__name__}: {e}")
        import traceback

        traceback.print_exc()
        return False


if __name__ == "__main__":
    logger.info("开始测试外部大模型API...")
    logger.info(f"当前工作目录: {os.getcwd()}")

    success = test_external_api()

    logger.info("\n" + "=" * 50)
    if success:
        logger.info("✓ 测试成功！")
    else:
        logger.info("✗ 测试失败！")
    logger.info("=" * 50)
