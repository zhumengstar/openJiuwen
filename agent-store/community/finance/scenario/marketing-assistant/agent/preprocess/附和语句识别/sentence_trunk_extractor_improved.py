#!/usr/bin/env python
"""
句子主干提取器
用于提取中文句子的核心主干，去除冗余信息
"""

import logging

logger = logging.getLogger(__name__)

import re

from ltp import LTP


class SentenceTrunkExtractor:
    """句子主干提取器类，用于提取中文句子的核心主干"""

    def __init__(self):
        # 加载LTP模型
        self.ltp = LTP("./附和语句识别/base2")

        # 定义核心词性列表
        # 名词、动词、形容词等表示核心语义的词性
        self.core_pos = {
            "n",
            "v",
            "a",
            "d",
            "r",
            "p",
            "c",  # 基础核心词性
            "ni",
            "nh",
            "ns",
            "nz",  # 专有名词
            "vn",
            "vd",
            "vi",
            "vl",
            "vu",  # 动词相关
            "an",
            "ad",  # 形容词相关
        }

        # 定义关键依存关系列表
        # 表示句子主干的核心依存关系
        self.core_dep_relations = {
            "SBV",  # 主谓关系
            "VOB",  # 动宾关系
            "POB",  # 介宾关系
            "ATT",  # 定中关系
            "ADV",  # 状中结构
            "CMP",  # 动补结构
            "COO",  # 并列关系
            "ROOT",  # 核心成分
        }

        # 优化：定义可移除的冗余词性
        self.redundant_pos = {
            "u",
            "w",
            "e",
            "y",
            "o",
            "h",  # 助词、标点、叹词、语气词、拟声词、前缀
            "ud",
            "uz",
            "ul",
            "uv",
            "uj",  # 各类助词
        }

        # 优化：定义可移除的冗余关系
        self.redundant_relations = {
            "IS",  # 独立结构
            "WP",  # 标点
            "LAD",
            "RAD",  # 左附加、右附加
            "IC",  # 独立分句
        }

        # 优化：常见冗余词语列表
        self.redundant_words = {
            "我",
            "你",
            "他",
            "她",
            "它",
            "我们",
            "你们",
            "他们",
            "这个",
            "那个",
            "这些",
            "那些",
            "这里",
            "那里",
            "的",
            "地",
            "得",
            "了",
            "着",
            "过",
            "啊",
            "呀",
            "吧",
            "呢",
            "嗯",
            "哦",
            "唉",
            "哎",
            "嘿",
            "喂",
            "嗨",
            "嚯",
            "现在",
            "目前",
            "最近",
            "刚才",
            "然后",
            "后来",
            "之前",
            "之后",
            "大概",
            "大约",
            "左右",
            "可能",
            "也许",
            "或许",
            "想",
            "觉得",
            "认为",
            "知道",
            "了解",
            "明白",
            "清楚",
            "非常",
            "很",
            "特别",
            "极其",
            "十分",
            "相当",
            "比较",
            "全部",
            "所有",
            "一切",
            "都",
            "全",
            "总",
            "一共",
            "其实",
            "实际上",
            "事实上",
            "原本",
            "本来",
            "根本",
            "还是",
            "仍然",
            "依然",
            "依旧",
            "仍旧",
            "仍然",
            "已经",
            "曾经",
            "刚刚",
            "方才",
            "才",
            "就",
            "又",
            "再",
            "因为",
            "所以",
            "因此",
            "因而",
            "于是",
            "但是",
            "可是",
            "不过",
            "如果",
            "假如",
            "假设",
            "要是",
            "倘若",
            "即使",
            "即便",
            "虽然",
            "尽管",
            "固然",
            "然而",
            "却",
            "而",
        }

    @staticmethod
    def clean_text(text: str) -> str:
        """清理文本，去除无意义的词和标点符号"""
        # 去除无意义的语气词和感叹词
        meaningless_words = {
            "嗯",
            "啊",
            "哦",
            "噢",
            "嗯哼",
            "哦豁",
            "哎",
            "哎哎",
            "呃",
            "呃呃",
            "哦嗯",
            "啊哦",
            "嗯啊",
            "哦哦",
            "嗯嗯",
            "唉",
            "唉唉",
        }

        # 去除标点符号和空白字符
        # 保留中文、英文、数字和一些关键标点
        cleaned_text = re.sub(r"[^一-龥a-zA-Z0-9，。？！,.;?!]", " ", text)

        # 移除无意义的词
        for word in meaningless_words:
            cleaned_text = cleaned_text.replace(word, " ")

        # 合并多个空格为一个
        cleaned_text = re.sub(r"\s+", " ", cleaned_text).strip()

        return cleaned_text

    def extract_trunk(self, text: str) -> str:
        """提取句子的核心主干，优化版本更加精简

        Args:
            text: 输入文本

        Returns:
            提取的精简句子主干
        """
        # 清理文本
        cleaned_text = self.clean_text(text)
        if not cleaned_text:
            return ""

        try:
            # 使用LTP进行分词、词性标注和依存句法分析
            # LTP 4.x版本使用pipeline方法一次性获取所有分析结果
            result = self.ltp.pipeline([cleaned_text], tasks=["cws", "pos", "dep"])

            # 获取分词结果、词性和依存关系
            words = result.cws[0]
            pos_tags = result.pos[0]

            # LTP 4.x版本的依存关系格式是：(head, relation)
            # 修复解包错误，仅获取需要的信息
            dep_results = result.dep[0]
            # 转换为我们需要的格式：(head, relation)
            dep_relations = [(item[0], item[1]) for item in dep_results]

            # 基于依存语法分析提取核心主干
            core_words = self._extract_core_words_based_on_dependency_improved(words, pos_tags, dep_relations)

            # 如果基于依存语法没有提取到足够的核心词，回退到基于词性的方法
            if len(core_words) < 2 and len(words) > 1:
                core_words = self._extract_core_words_based_on_pos_improved(list(zip(words, pos_tags)))

            # 重新组合核心词为句子主干，使用空格连接
            trunk = " ".join(core_words)

            # 进一步精简句子
            trunk = self._further_simplify(trunk)

            # 如果精简后结果太短，返回原始清理后的文本
            if len(trunk) < 2:
                return cleaned_text

            return trunk
        except Exception as e:
            logger.info(f"提取句子主干时出错: {e}")
            # 出错时返回原始清理后的文本
            return cleaned_text

    def _extract_core_words_based_on_pos_improved(self, word_pos_map: list[tuple[str, str]]) -> list[str]:
        """基于词性分析提取核心词的优化版本"""
        core_words = []

        for word, pos in word_pos_map:
            # 如果词性是核心词性，并且不是冗余词语，则保留
            if pos in self.core_pos and word not in self.redundant_words:
                core_words.append(word)

        return core_words

    def _extract_core_words_based_on_dependency_improved(
        self, words: list[str], pos_tags: list[str], dep_relations: list[tuple[int, str]]
    ) -> list[str]:
        """基于依存语法分析提取核心词的优化版本"""
        # 保存核心词的索引
        core_indices = set()

        # 提取核心关系的词
        for i, (head, relation) in enumerate(dep_relations):
            # 如果关系是核心关系，且不是冗余词性
            if relation in self.core_dep_relations and relation not in self.redundant_relations:
                # 添加当前词和依存头词
                core_indices.add(i)
                if head > 0 and head <= len(words):  # 确保head在有效范围内
                    core_indices.add(head - 1)  # 注意索引从0开始

        # 构建核心词列表，按照原顺序
        core_words = []
        for i in sorted(core_indices):
            word = words[i]
            pos = pos_tags[i]
            # 过滤冗余词语和词性
            if word not in self.redundant_words and pos not in self.redundant_pos:
                core_words.append(word)

        return core_words

    def _further_simplify(self, text: str) -> str:
        """进一步精简句子"""
        # 移除冗余词语
        simplified = text
        for word in self.redundant_words:
            # 替换冗余词为空字符串
            simplified = simplified.replace(word, "")

        # 清理多余的空格，但保留单词之间的单个空格
        simplified = " ".join(simplified.split()).strip()

        return simplified

    def batch_extract_trunks(self, texts: list[str]) -> list[str]:
        """批量提取句子主干

        Args:
            texts: 文本列表

        Returns:
            提取的句子主干列表
        """
        result = []
        for text in texts:
            result.append(self.extract_trunk(text))

        return result


def main():
    """主函数，用于测试句子主干提取功能"""
    # 创建句子主干提取器实例
    extractor = SentenceTrunkExtractor()

    # 测试文本
    test_texts = [
        "喂你好我想查一下昨天从北京飞到上海的航班信息",
        "那个我想问一下明天去广州的高铁票还有没有了",
        "嗯能帮我查一下附近有没有便宜点的酒店吗",
        "你好我想预订一个后天晚上的餐厅大概八个人",
        "哦对了还有我想知道从机场到市区坐什么车最方便",
        "全部都算完全部都算完他就说让我考虑一下因为是小公司我也不想买然后某保险公司这边给我算是某保险公司这边给我算是差不多四千",
        "时候我说我某保险公司贵一点贵一点我无所谓",
        "因为有那个某保险公司B或者某保险公司A有某保险公司B车险跟某保险公司A车险",
        "那你这样子你加我微信你发过来给我好吧因为其实我真的有点想但是你不买保险",
        "昨天就打这个电话跟你说不是今天他们又打过来",
        "给我打电话我就买一般也没人给我报价是报价没意义",
        "现在不需要现在这两天不要给我打电话忙很现在不需要办",
        "别贵结婚没有月底前买车险就月底",
        "是有点贵平时我之前也买我之前那台邮资也是买某保险公司后面我也改买那个某保险公司A",
        "八九千块钱大概八千五然后他觉得价格有点高他不想起来给我打电话报保险您这车损险因为某保险公司它是",
        "对某保险公司之前加微信给您报个价",
    ]

    logger.info("句子主干提取结果:")
    logger.info("=" * 80)

    # 批量提取句子主干
    trunks = extractor.batch_extract_trunks(test_texts)

    # 输出结果
    for text, trunk in zip(test_texts, trunks):
        logger.info(f"原始文本: {text}")
        logger.info(f"提取主干: {trunk}")
        logger.info("-" * 80)


if __name__ == "__main__":
    main()
