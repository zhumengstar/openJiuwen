import logging

logger = logging.getLogger(__name__)

import json
from dataclasses import dataclass
from datetime import datetime, timezone

import requests

# 服务基础地址（根据实际部署情况修改）
BASE_URL = "http://localhost:8000"


# 数据模型（与服务端对应）
@dataclass
class SupportItem:
    """FAQ候选项"""

    text: str
    label: str

    def to_dict(self) -> dict[str, str]:
        """转换为字典格式（适配服务端请求）"""
        return {"text": self.text, "label": self.label}


@dataclass
class LabelScoreResult:
    """单个类别的匹配结果"""

    label: str
    score: float
    related_faqs: list[str]


@dataclass
class QueryResponse:
    """单个查询的响应结果"""

    query: str
    results: list[LabelScoreResult]


class FAQServiceClient:
    """FAQ服务客户端"""

    def __init__(self, base_url: str = BASE_URL):
        self.base_url = base_url
        self.session = requests.Session()
        self.session.headers.update({"Content-Type": "application/json"})

    def health_check(self) -> bool:
        """健康检查：验证服务是否可用"""
        try:
            response = self.session.get(f"{self.base_url}/health", timeout=5)
            if response.status_code == 200:
                data = response.json()
                logger.info(f"✅ 服务健康状态：{data['message']}")
                logger.info(f"📊 模型状态：{data['data']['model_status']}")
                logger.info(f"🔖 服务版本：{data['data']['service_version']}")
                return True
            else:
                logger.info(f"❌ 健康检查失败：状态码 {response.status_code}")
                return False
        except Exception as e:
            logger.info(f"❌ 健康检查异常：{str(e)}")
            return False

    def batch_match(self, query_set: list[str], support_set: list[SupportItem]) -> list[QueryResponse] | None:
        """
        批量查询匹配（推荐，支持多个查询同时请求）
        :param query_set: 查询语句列表
        :param support_set: FAQ候选列表
        :return: 匹配结果列表
        """
        url = f"{self.base_url}/faq/match"

        # 构造请求数据
        request_data = {"query_set": query_set, "support_set": [item.to_dict() for item in support_set]}

        try:
            logger.info(f"\n📤 发送批量查询请求：查询数={len(query_set)}, FAQ候选数={len(support_set)}")
            start_time = datetime.now(tz=timezone.utc)

            # 发送请求
            response = self.session.post(
                url=url,
                data=json.dumps(request_data),
                timeout=30,  # 超时时间（根据查询量调整）
            )

            # 计算响应时间
            response_time = (datetime.now(tz=timezone.utc) - start_time).total_seconds()
            logger.info(f"⏱️  响应时间：{response_time:.2f} 秒")

            if response.status_code == 200:
                return self._parse_response(response.json())
            else:
                logger.info(f"❌ 请求失败：状态码 {response.status_code}")
                logger.info(f"错误信息：{response.text}")
                return None

        except requests.exceptions.Timeout:
            logger.info(f"❌ 请求超时（超过30秒）")
            return None
        except requests.exceptions.ConnectionError:
            logger.info(f"❌ 连接失败：请检查服务是否正在运行（{self.base_url}）")
            return None
        except Exception as e:
            logger.info(f"❌ 请求异常：{str(e)}")
            return None

    def single_match(self, query: str, support_set: list[SupportItem]) -> list[QueryResponse] | None:
        """
        单查询匹配（适用于单个查询场景）
        :param query: 单个查询语句
        :param support_set: FAQ候选列表
        :return: 匹配结果列表（仅包含一个查询的结果）
        """
        url = f"{self.base_url}/faq/single-match"

        # 修复：单查询接口也用JSON格式，与批量接口保持一致
        request_data = {"query": query, "support_set": [item.to_dict() for item in support_set]}

        try:
            # logger.info(f"\n📤 发送单查询请求：查询='{query}', FAQ候选数={len(support_set)}")
            start_time = datetime.now(tz=timezone.utc)

            # 发送JSON格式请求
            response = self.session.post(
                url=url,
                data=json.dumps(request_data),
                timeout=30,
            )

            response_time = (datetime.now(tz=timezone.utc) - start_time).total_seconds()
            # logger.info(f"⏱️  响应时间：{response_time:.2f} 秒")

            if response.status_code == 200:
                return self._parse_response(response.json())
            else:
                logger.info(f"❌ 请求失败：状态码 {response.status_code}")
                logger.info(f"错误信息：{response.text}")
                return None

        except Exception as e:
            logger.info(f"❌ 请求异常：{str(e)}")
            return None

    @staticmethod
    def _parse_response(response_data: dict) -> list[QueryResponse]:
        """解析服务端响应数据"""
        if response_data.get("code") != 200:
            logger.info(f"❌ 服务返回错误：{response_data.get('message')}")
            return []

        results = []
        for item in response_data.get("data", []):
            query = item.get("query")
            label_scores = []

            for result in item.get("results", []):
                label_scores.append(
                    LabelScoreResult(
                        label=result.get("label"),
                        score=result.get("score"),
                        related_faqs=result.get("related_faqs", []),
                    )
                )

            results.append(QueryResponse(query=query, results=label_scores))

        return results

    @staticmethod
    def print_results(results: list[QueryResponse] | None):
        """格式化打印结果"""
        if not results:
            logger.info("📭 无有效结果返回")
            return

        logger.info("\n" + "=" * 80)
        logger.info("📊 FAQ 匹配结果")
        logger.info("=" * 80)

        for i, query_result in enumerate(results, 1):
            logger.info(f"\n【查询{i}】：{query_result.query}")
            logger.info("-" * 60)

            for j, label_result in enumerate(query_result.results, 1):
                logger.info(f"{j}. 类别{label_result.label}")
                logger.info(f"   得分：{label_result.score:.6f}")
                logger.info(f"   相关FAQ：")
                for faq in label_result.related_faqs:
                    logger.info(f"     - {faq}")
            logger.info("-" * 60)


if __name__ == "__main__":
    # 初始化客户端
    client = FAQServiceClient(base_url=BASE_URL)

    # 1. 先进行健康检查
    if not client.health_check():
        exit(1)

    # 2. 准备测试数据（FAQ候选列表）
    support_set = [
        SupportItem(text="附加险是什么意思", label="1"),
        SupportItem(text="什么是附加险", label="1"),
        SupportItem(text="保险金额指什么", label="2"),
        SupportItem(text="保单上有保额是什么意思", label="2"),
        SupportItem(text="解释一下期初自留风险保额", label="3"),
        SupportItem(text="期初自留风险保额指什么", label="3"),
        SupportItem(text="重疾险的等待期是多久", label="4"),
        SupportItem(text="什么是重疾险等待期", label="4"),
    ]

    # 3. 测试批量查询
    logger.info("\n" + "=" * 50)
    logger.info("🎯 测试批量查询接口")
    logger.info("=" * 50)
    query_set = ["如何理解附加险", "保额是什么意思", "重疾险等待期规则"]
    batch_results = client.batch_match(query_set=query_set, support_set=support_set)
    client.print_results(batch_results)

    # 4. 测试单查询（现在可以正常工作）
    logger.info("\n" + "=" * 50)
    logger.info("🎯 测试单查询接口")
    logger.info("=" * 50)
    single_results = client.single_match(query="什么是期初自留风险保额", support_set=support_set)
    client.print_results(single_results)

    logger.info("\n" + "=" * 80)
    logger.info("✅ 测试完成")
    logger.info("=" * 80)
