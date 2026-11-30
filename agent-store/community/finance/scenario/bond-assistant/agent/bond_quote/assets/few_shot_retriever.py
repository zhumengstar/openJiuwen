"""
Few-shot 示例检索工具

根据输入消息特征，从案例库中检索最相关的示例，用于构建动态提示词。
"""

import json
import logging
import os
import re
from difflib import SequenceMatcher
from typing import Any

logger = logging.getLogger(__name__)


class FewShotRetriever:
    """Few-shot 示例检索器"""

    def __init__(self, examples_file: str = None):
        """
        初始化检索器

        Args:
            examples_file: 案例库文件路径（可选，默认为config/bond_examples.data）
        """
        if examples_file is None:
            _here = os.path.dirname(os.path.abspath(__file__))
            examples_file = os.path.join(_here, "bond_examples.data")
        self.examples_file = examples_file
        self.examples = []
        self.load_examples()

    def load_examples(self) -> None:
        """从JSON文件加载案例库"""
        try:
            # 直接使用当前目录下的文件
            full_path = self.examples_file

            with open(full_path, encoding="utf-8") as f:
                data = json.load(f)
                self.examples = data.get("examples", [])

            logger.info(f"FewShotRetriever - 成功加载 {len(self.examples)} 个案例")
        except FileNotFoundError:
            logger.warning(f"FewShotRetriever - 案例库文件不存在: {self.examples_file}")
            self.examples = []
        except Exception as exc:
            logger.error("FewShotRetriever - 加载案例库失败: %s", exc)
            self.examples = []

    @staticmethod
    def calculate_similarity(text1: str, text2: str) -> float:
        """
        计算两个文本的相似度（基于简单的字符串匹配）

        Args:
            text1: 文本1
            text2: 文本2

        Returns:
            相似度分数（0-1）
        """
        return SequenceMatcher(None, text1, text2).ratio()

    @staticmethod
    def extract_features(message: str) -> dict[str, Any]:
        """
        从消息中提取特征，用于匹配

        Args:
            message: 消息文本

        Returns:
            特征字典
        """
        features = {
            "has_limit_ratio": False,  # 是否有限比
            "has_multiple_bonds": False,  # 是否多债券
            "has_modify": False,  # 是否改单
            "has_direct_invest": False,  # 是否直投
            "has_cancel": False,  # 是否不投了
            "has_add_to": False,  # 是否"增加到"
            "has_submitted": False,  # 是否"单子已发"
            "has_percentage_bid": False,  # 是否比例投标
            "has_account_level": False,  # 是否账户层级
            "has_allocation": False,  # 是否分仓
            "has_tenor_match": False,  # 是否期限匹配
            "has_holding_type": False,  # 是否有持有类型
            "has_bond_code": False,  # 是否有债券代码
            "has_amount": False,  # 是否有金额
            "has_rate": False,  # 是否有利率
            "has_upper_limit": False,  # 是否有"上限"关键词
            "has_independent_limit": False,  # 是否有独立型限比（各/均/都/分别/每个）
            "has_aggregate_limit": False,  # 是否有聚合型限比（合计/共/总计/整体）
            "has_bracket_modify": False,  # 是否有【改】标记
        }

        # 限比关键词
        limit_ratio_keywords = ["不超%", "不超", "%", "合计", "以上"]
        features["has_limit_ratio"] = any(kw in message for kw in limit_ratio_keywords)

        # 多债券判断（通过识别多个债券简称）
        bond_pattern = r"\d{2}[^\d]{1,3}\d{2}"
        bonds = re.findall(bond_pattern, message)
        features["has_multiple_bonds"] = len(set(bonds)) > 1
        features["has_bond_code"] = len(bonds) > 0

        # 改单关键词
        modify_keywords = ["【改】", "改", "更新", "调整"]
        features["has_modify"] = any(kw in message for kw in modify_keywords)

        # 直投关键词
        features["has_direct_invest"] = "直投" in message

        # 不投了关键词
        features["has_cancel"] = "不投了" in message

        # "增加到"关键词
        features["has_add_to"] = "增加到" in message

        # "单子已发"关键词
        features["has_submitted"] = "单子已发" in message or "单子已报" in message

        # 比例投标关键词
        features["has_percentage_bid"] = "投标量" in message or "%投标" in message

        # 账户层级关键词
        account_keywords = ["账户", "account"]
        features["has_account_level"] = any(kw in message for kw in account_keywords)

        # 分仓关键词
        allocation_keywords = ["分仓", "分配"]
        features["has_allocation"] = any(kw in message for kw in allocation_keywords)

        # 期限匹配关键词
        tenor_keywords = ["年期", "年", "+2年", "+N年", "3+N", "5+N"]
        features["has_tenor_match"] = any(kw in message for kw in tenor_keywords)

        # 持有类型关键词
        holding_type_keywords = ["上市", "代持"]
        features["has_holding_type"] = any(kw in message for kw in holding_type_keywords)

        # 金额关键词
        amount_patterns = [
            r"\d+(\.\d+)?[eE]",
            r"\d+(\.\d+)?[wW]",
            r"\d+(\.\d+)?亿",
            r"\d+k",
        ]
        for pattern in amount_patterns:
            if re.search(pattern, message):
                features["has_amount"] = True
                break

        # 利率关键词
        rate_pattern = r"\d+(\.\d+)?%"
        features["has_rate"] = bool(re.search(rate_pattern, message))

        # "上限"关键词
        features["has_upper_limit"] = "上限" in message

        # 独立型限比关键词（各/均/都/分别/每个）
        independent_limit_keywords = ["各", "均", "都", "分别", "每个"]
        features["has_independent_limit"] = any(kw in message for kw in independent_limit_keywords)

        # 聚合型限比关键词（合计/共/总计/整体）
        aggregate_limit_keywords = ["合计", "共", "总计", "整体"]
        features["has_aggregate_limit"] = any(kw in message for kw in aggregate_limit_keywords)

        # 【改】标记
        features["has_bracket_modify"] = "【改】" in message

        return features

    @staticmethod
    def calculate_feature_similarity(features1: dict[str, Any], features2: dict[str, Any]) -> float:
        """
        计算特征相似度

        Args:
            features1: 特征1
            features2: 特征2

        Returns:
            特征相似度分数（0-1）
        """
        matches = 0
        total = 0

        # 为不同特征设置不同权重
        feature_weights = {
            "has_cancel": 1.5,  # 不投了场景权重更高
            "has_direct_invest": 1.5,  # 直投场景权重更高
            "has_upper_limit": 1.5,  # 上限处理是重要规则
            "has_add_to": 1.2,  # 增加到场景权重较高
            "has_submitted": 1.2,  # 单子已发场景权重较高
            "has_account_level": 1.2,  # 账户层级场景权重较高
            "has_allocation": 1.2,  # 分仓场景权重较高
            "has_tenor_match": 1.2,  # 期限匹配场景权重较高
            "has_independent_limit": 1.3,  # 独立型限比需要拆分
            "has_aggregate_limit": 1.3,  # 聚合型限比需要保持1条
            "has_bracket_modify": 1.2,  # 【改】标记影响状态
        }

        weighted_total = 0
        weighted_matches = 0

        for key in features1:
            weight = feature_weights.get(key, 1.0)
            weighted_total += weight
            if features1.get(key, False) == features2.get(key, False):
                weighted_matches += weight

        return weighted_matches / weighted_total if weighted_total > 0 else 0

    def retrieve(self, message: str, top_k: int = 5, use_feature_match: bool = True) -> list[dict[str, Any]]:
        """
        从案例库中检索最相关的示例

        Args:
            message: 输入消息
            top_k: 返回的示例数量
            use_feature_match: 是否使用特征匹配

        Returns:
            排序后的示例列表
        """
        if not self.examples:
            logger.warning("FewShotRetriever - 案例库为空，返回空列表")
            return []

        # 提取输入消息的特征
        input_features = self.extract_features(message)

        # 计算每个示例的相似度
        scored_examples = []
        for example in self.examples:
            example_message = example.get("input_message", "")

            if use_feature_match:
                # 特征匹配
                example_features = self.extract_features(example_message)
                feature_score = self.calculate_feature_similarity(input_features, example_features)

                # 字符串相似度
                text_score = self.calculate_similarity(message, example_message)

                # 综合分数（特征匹配权重更高）
                combined_score = 0.7 * feature_score + 0.3 * text_score
            else:
                # 仅使用字符串相似度
                combined_score = self.calculate_similarity(message, example_message)

            scored_examples.append({"example": example, "score": combined_score})

        # 按分数降序排序
        scored_examples.sort(key=lambda x: x["score"], reverse=True)

        # 返回top_k个示例
        top_examples = [item["example"] for item in scored_examples[:top_k]]

        logger.info(f"FewShotRetriever - 检索到 {len(top_examples)} 个最相关示例")
        for i, example in enumerate(top_examples):
            logger.info(f"  示例{i + 1}: score={scored_examples[i]['score']:.3f}, tags={example.get('tags', [])}")

        return top_examples

    def retrieve_with_boost(self, message: str, top_k: int = 5, boost_tags: list[str] = None) -> list[dict[str, Any]]:
        """
        从案例库中检索最相关的示例，支持标签加权

        Args:
            message: 输入消息
            top_k: 返回的示例数量
            boost_tags: 需要加权的标签列表（如 ["上限", "期限匹配"]）

        Returns:
            排序后的示例列表
        """
        if not self.examples:
            logger.warning("FewShotRetriever - 案例库为空，返回空列表")
            return []

        # 提取输入消息的特征
        input_features = self.extract_features(message)

        # 计算每个示例的相似度
        scored_examples = []
        for example in self.examples:
            example_message = example.get("input_message", "")
            example_tags = example.get("tags", [])

            # 特征匹配
            example_features = self.extract_features(example_message)
            feature_score = self.calculate_feature_similarity(input_features, example_features)

            # 字符串相似度
            text_score = self.calculate_similarity(message, example_message)

            # 综合分数
            combined_score = 0.7 * feature_score + 0.3 * text_score

            # 标签加权
            if boost_tags:
                for boost_tag in boost_tags:
                    if boost_tag in example_tags:
                        combined_score *= 1.2  # 加权20%
                        logger.debug(
                            "  标签加权: %s, 分数从 %.3f 提升到 %.3f",
                            boost_tag,
                            combined_score / 1.2,
                            combined_score,
                        )

            scored_examples.append({"example": example, "score": combined_score})

        # 按分数降序排序
        scored_examples.sort(key=lambda x: x["score"], reverse=True)

        # 返回top_k个示例
        top_examples = [item["example"] for item in scored_examples[:top_k]]

        logger.info(f"FewShotRetriever - 检索到 {len(top_examples)} 个最相关示例（带标签加权）")
        for i, example in enumerate(top_examples):
            logger.info(f"  示例{i + 1}: score={scored_examples[i]['score']:.3f}, tags={example.get('tags', [])}")

        return top_examples

    @staticmethod
    def format_examples(examples: list[dict[str, Any]]) -> str:
        """
        将示例格式化为字符串，用于填充到提示词中

        Args:
            examples: 示例列表

        Returns:
            格式化后的示例字符串
        """
        if not examples:
            return ""

        formatted = []
        for i, example in enumerate(examples, 1):
            formatted.append(f"## 示例 {i}")
            formatted.append(f"【输入】: {example.get('input_message', '')}")
            formatted.append(f"【当时的债券数据】: {example.get('text_content', '')}")
            formatted.append(f"【输出】: {example.get('expected_output', '')}")
            formatted.append(f"【标签】: {', '.join(example.get('tags', []))}")
            formatted.append("")  # 空行

        return "\n".join(formatted)
