#!/usr/bin/env python3
"""
测试脚本：测试 FAQ 服务
使用 rerank_env 虚拟环境运行
"""

import logging

logger = logging.getLogger(__name__)

import sys
import time

import requests

# API 基础配置
BASE_URL = "http://localhost:8003"
HEADERS = {"Content-Type": "application/json"}


def test_health_check():
    """测试健康检查接口"""
    logger.info("\n" + "=" * 50)
    logger.info("测试 1: 健康检查接口")
    logger.info("=" * 50)

    try:
        response = requests.get(f"{BASE_URL}/health", timeout=10)
        response.raise_for_status()
        data = response.json()

        logger.info(f"✓ 健康检查成功")
        logger.info(f"  状态码: {data['code']}")
        logger.info(f"  消息: {data['message']}")
        logger.info(f"  模型状态: {data['data']['model_status']}")
        logger.info(f"  模型路径: {data['data']['model_path']}")
        logger.info(f"  设备: {data['data']['device']}")
        logger.info(f"  服务版本: {data['data']['service_version']}")

        assert data["code"] == 200, "状态码应为 200"
        assert data["data"]["model_status"] == "loaded", "模型应已加载"

        return True
    except Exception as e:
        logger.info(f"✗ 健康检查失败: {str(e)}")
        return False


def test_faq_match_batch():
    """测试批量FAQ匹配接口"""
    logger.info("\n" + "=" * 50)
    logger.info("测试 2: 批量FAQ匹配接口")
    logger.info("=" * 50)

    # 准备测试数据
    request_data = {
        "query_set": ["如何开户？", "转账需要多久到账？"],
        "support_set": [
            {"text": "个人账户开户需要准备身份证和手机号", "label": "1"},
            {"text": "企业开户需要营业执照和法人身份证", "label": "2"},
            {"text": "行内转账实时到账", "label": "3"},
            {"text": "跨行转账通常在工作日24小时内到账", "label": "4"},
            {"text": "跨境转账需要3-5个工作日", "label": "5"},
        ],
    }

    try:
        logger.info(f"发送请求: {len(request_data['query_set'])} 个查询, {len(request_data['support_set'])} 个FAQ候选")
        response = requests.post(f"{BASE_URL}/faq/match", headers=HEADERS, json=request_data, timeout=60)
        response.raise_for_status()
        data = response.json()

        logger.info(f"✓ 批量匹配成功")
        logger.info(f"  状态码: {data['code']}")
        logger.info(f"  消息: {data['message']}")
        logger.info(f"  返回结果数: {len(data['data'])}")

        # 打印详细结果
        for i, result in enumerate(data["data"]):
            logger.info(f"\n  查询 {i + 1}: {result['query']}")
            logger.info(f"  匹配结果:")
            for j, label_score in enumerate(result["results"][:3]):  # 只显示前3个结果
                logger.info(f"    {j + 1}. 类别: {label_score['label']}, 得分: {label_score['score']:.4f}")
                logger.info(f"       相关FAQ: {label_score['related_faqs'][0][:50]}...")

        assert data["code"] == 200, "状态码应为 200"
        assert len(data["data"]) == 2, "应返回2个查询结果"
        assert len(data["data"][0]["results"]) > 0, "每个查询应有匹配结果"

        return True
    except Exception as e:
        logger.info(f"✗ 批量匹配失败: {str(e)}")
        if hasattr(e, "response") and e.response is not None:
            logger.info(f"  响应内容: {e.response.text}")
        return False


def test_faq_match_single():
    """测试单查询FAQ匹配接口"""
    logger.info("\n" + "=" * 50)
    logger.info("测试 3: 单查询FAQ匹配接口")
    logger.info("=" * 50)

    # 准备测试数据
    request_data = {
        "query": "如何办理信用卡？",
        "support_set": [
            {"text": "信用卡申请需要身份证和工作证明", "label": "A"},
            {"text": "信用卡额度根据个人信用评估", "label": "B"},
            {"text": "信用卡还款可以自动扣款", "label": "C"},
            {"text": "信用卡分期需要手续费", "label": "D"},
        ],
    }

    try:
        logger.info(f"发送请求: 查询 '{request_data['query']}'")
        response = requests.post(f"{BASE_URL}/faq/single-match", headers=HEADERS, json=request_data, timeout=60)
        response.raise_for_status()
        data = response.json()

        logger.info(f"✓ 单查询匹配成功")
        logger.info(f"  状态码: {data['code']}")
        logger.info(f"  消息: {data['message']}")
        logger.info(f"  返回结果数: {len(data['data'])}")

        # 打印详细结果
        result = data["data"][0]
        logger.info(f"\n  查询: {result['query']}")
        logger.info(f"  匹配结果:")
        for i, label_score in enumerate(result["results"][:3]):
            logger.info(f"    {i + 1}. 类别: {label_score['label']}, 得分: {label_score['score']:.4f}")
            logger.info(f"       相关FAQ: {label_score['related_faqs'][0]}")

        assert data["code"] == 200, "状态码应为 200"
        assert len(data["data"]) == 1, "应返回1个查询结果"

        return True
    except Exception as e:
        logger.info(f"✗ 单查询匹配失败: {str(e)}")
        if hasattr(e, "response") and e.response is not None:
            logger.info(f"  响应内容: {e.response.text}")
        return False


def test_performance():
    """测试性能（响应时间）"""
    logger.info("\n" + "=" * 50)
    logger.info("测试 4: 性能测试")
    logger.info("=" * 50)

    request_data = {
        "query": ["测试查询性能"] * 5,
        "support_set": [{"text": f"测试FAQ {i}", "label": str(i)} for i in range(10)],
    }

    try:
        logger.info(f"发送请求: 5个查询, 10个FAQ候选")
        start_time = time.time()
        response = requests.post(
            f"{BASE_URL}/faq/match",
            headers=HEADERS,
            json={"query_set": request_data["query"], "support_set": request_data["support_set"]},
            timeout=60,
        )
        end_time = time.time()

        response.raise_for_status()

        elapsed_time = end_time - start_time
        logger.info(f"✓ 性能测试完成")
        logger.info(f"  响应时间: {elapsed_time:.2f} 秒")
        logger.info(f"  平均每查询: {elapsed_time / 5:.2f} 秒")

        return True
    except Exception as e:
        logger.info(f"✗ 性能测试失败: {str(e)}")
        return False


def main():
    """主测试函数"""
    logger.info("=" * 60)
    logger.info("FAQ 服务测试套件")
    logger.info("=" * 60)
    logger.info(f"API 地址: {BASE_URL}")
    logger.info(f"Python 版本: {sys.version}")
    logger.info(f"Requests 版本: {requests.__version__}")

    # 等待服务启动
    logger.info("\n等待服务启动...")
    time.sleep(3)

    # 运行所有测试
    results = []

    try:
        results.append(("健康检查", test_health_check()))
        results.append(("批量FAQ匹配", test_faq_match_batch()))
        results.append(("单查询FAQ匹配", test_faq_match_single()))
        results.append(("性能测试", test_performance()))
    except KeyboardInterrupt:
        logger.info("\n\n测试被用户中断")
        return
    except Exception as e:
        logger.info(f"\n\n测试过程中发生错误: {str(e)}")
        import traceback

        traceback.print_exc()
        return

    # 汇总结果
    logger.info("\n" + "=" * 60)
    logger.info("测试结果汇总")
    logger.info("=" * 60)

    passed = sum(1 for _, result in results if result)
    total = len(results)

    for test_name, result in results:
        status = "✓ 通过" if result else "✗ 失败"
        logger.info(f"{test_name}: {status}")

    logger.info(f"\n总计: {passed}/{total} 测试通过")

    if passed == total:
        logger.info("\n🎉 所有测试通过！")
        sys.exit(0)
    else:
        logger.info(f"\n⚠️  {total - passed} 个测试失败")
        sys.exit(1)


if __name__ == "__main__":
    main()
