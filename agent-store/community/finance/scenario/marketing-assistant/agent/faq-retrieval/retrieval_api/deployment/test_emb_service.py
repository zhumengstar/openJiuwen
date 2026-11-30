#!/usr/bin/env python3
"""
测试 BGE-M3 嵌入服务
"""

import logging

logger = logging.getLogger(__name__)

import json
import sys

import requests

# 服务配置
EMB_SERVICE_URL = "http://localhost:8004"


def print_separator():
    logger.info("\n" + "=" * 80 + "\n")


def test_health_check():
    """测试健康检查接口"""
    logger.info("测试 1: 健康检查接口")
    logger.info("-" * 40)

    try:
        response = requests.get(f"{EMB_SERVICE_URL}/health", timeout=30)
        result = response.json()

        logger.info(f"状态码: {response.status_code}")
        logger.info(f"响应内容:")
        logger.info(json.dumps(result, indent=2, ensure_ascii=False))

        if result.get("code") == 200:
            logger.info("✅ 健康检查通过")
            return True
        else:
            logger.info("❌ 健康检查失败")
            return False

    except Exception as e:
        logger.info(f"❌ 请求失败: {str(e)}")
        return False


def test_single_text_embedding():
    """测试单文本嵌入"""
    logger.info("测试 2: 单文本嵌入")
    logger.info("-" * 40)

    text = "这是一个测试文本，用于验证BGE-M3模型的嵌入功能。"

    try:
        response = requests.post(f"{EMB_SERVICE_URL}/emb/single-embed", json={"text": text}, timeout=60)
        result = response.json()

        logger.info(f"输入文本: {text}")
        logger.info(f"状态码: {response.status_code}")
        logger.info(f"嵌入维度: {result.get('embedding_dim')}")
        logger.info(f"嵌入向量前5个值: {result['data'][0]['embedding'][:5]}")
        logger.info(f"完整嵌入向量长度: {len(result['data'][0]['embedding'])}")

        if result.get("code") == 200:
            logger.info("✅ 单文本嵌入成功")
            return True
        else:
            logger.info(f"❌ 单文本嵌入失败: {result.get('message')}")
            return False

    except Exception as e:
        logger.info(f"❌ 请求失败: {str(e)}")
        return False


def test_batch_text_embedding():
    """测试批量文本嵌入"""
    logger.info("测试 3: 批量文本嵌入")
    logger.info("-" * 40)

    texts = [
        "BGE-M3是一个强大的多语言嵌入模型",
        "文本嵌入技术在自然语言处理中非常重要",
        "机器学习模型需要大量的训练数据",
    ]

    try:
        response = requests.post(f"{EMB_SERVICE_URL}/emb/embed", json={"texts": texts}, timeout=60)
        result = response.json()

        logger.info(f"输入文本数量: {len(texts)}")
        logger.info(f"状态码: {response.status_code}")
        logger.info(f"嵌入维度: {result.get('embedding_dim')}")

        for i, item in enumerate(result["data"]):
            logger.info(f"\n文本 {i + 1}: {item['text'][:50]}...")
            logger.info(f"  向量前5个值: {item['embedding'][:5]}")

        if result.get("code") == 200:
            logger.info("✅ 批量文本嵌入成功")
            return True
        else:
            logger.info(f"❌ 批量文本嵌入失败: {result.get('message')}")
            return False

    except Exception as e:
        logger.info(f"❌ 请求失败: {str(e)}")
        return False


def test_text_similarity():
    """测试文本相似度计算"""
    logger.info("测试 4: 文本相似度计算")
    logger.info("-" * 40)

    text1 = "人工智能正在改变世界"
    text2 = "AI技术正在改变我们的生活"

    try:
        response = requests.post(
            f"{EMB_SERVICE_URL}/emb/similarity", params={"text1": text1, "text2": text2}, timeout=60
        )
        result = response.json()

        logger.info(f"文本1: {text1}")
        logger.info(f"文本2: {text2}")
        logger.info(f"状态码: {response.status_code}")
        logger.info(f"相似度: {result['data']['similarity']:.6f}")

        if result.get("code") == 200:
            logger.info("✅ 相似度计算成功")
            return True
        else:
            logger.info(f"❌ 相似度计算失败: {result.get('message')}")
            return False

    except Exception as e:
        logger.info(f"❌ 请求失败: {str(e)}")
        return False


def main():
    """主测试函数"""
    logger.info("=" * 80)
    logger.info("BGE-M3 嵌入服务测试")
    logger.info("=" * 80)

    results = []

    # 运行所有测试
    results.append(("健康检查", test_health_check()))
    print_separator()

    results.append(("单文本嵌入", test_single_text_embedding()))
    print_separator()

    results.append(("批量文本嵌入", test_batch_text_embedding()))
    print_separator()

    results.append(("文本相似度", test_text_similarity()))
    print_separator()

    # 汇总结果
    logger.info("=" * 80)
    logger.info("测试结果汇总")
    logger.info("=" * 80)

    passed = 0
    for test_name, result in results:
        status = "✅ 通过" if result else "❌ 失败"
        logger.info(f"{test_name}: {status}")
        if result:
            passed += 1

    logger.info(f"\n总计: {passed}/{len(results)} 个测试通过")

    if passed == len(results):
        logger.info("\n🎉 所有测试通过！")
        return 0
    else:
        logger.info(f"\n⚠️  {len(results) - passed} 个测试失败")
        return 1


if __name__ == "__main__":
    sys.exit(main())
