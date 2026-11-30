"""
使用哈工大LTP 4.2.14包提取句子的核心主干
从词性分析和依存语法分析上，对句子主干做抽取
用于处理车险电销场景电话中的客户口语，提取核心信息用于搜索引擎
"""

import logging

logger = logging.getLogger(__name__)


from ltp import LTP


# 初始化LTP模型
class SentenceTrunkExtractor:
    """句子主干提取器"""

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
        import re

        # 保留中文、英文、数字和一些关键标点
        cleaned_text = re.sub(r"[^一-龥a-zA-Z0-9，。？！,.;?!]", " ", text)

        # 移除无意义的词
        for word in meaningless_words:
            cleaned_text = cleaned_text.replace(word, " ")

        # 合并多个空格为一个
        cleaned_text = re.sub(r"\s+", " ", cleaned_text).strip()

        return cleaned_text

    def extract_trunk(self, text: str) -> str:
        """提取句子的核心主干

        Args:
            text: 输入文本

        Returns:
            提取的句子主干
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
            dep_relations = result.dep[0]

            # 构建词语-词性映射
            word_pos_map = list(zip(words, pos_tags))

            # 基于依存语法分析提取核心主干
            core_words = self._extract_core_words_based_on_dependency(words, dep_relations)

            # 如果基于依存语法没有提取到足够的核心词，回退到基于词性的方法
            if len(core_words) < 2 and len(word_pos_map) > 1:
                core_words = self._extract_core_words_based_on_pos(word_pos_map)

            # 重新组合核心词为句子主干
            # 这里简单地按出现顺序组合，可以根据需要优化
            trunk = "".join(core_words)

            return trunk
        except Exception as e:
            logger.info(f"提取句子主干时出错: {e}")
            # 出错时返回原始清理后的文本
            return cleaned_text

    def _extract_core_words_based_on_pos(self, word_pos_map: list[tuple[str, str]]) -> list[str]:
        """基于词性分析提取核心词"""
        core_words = []

        for word, pos in word_pos_map:
            # 如果词性是核心词性，则保留
            if pos in self.core_pos:
                core_words.append(word)

        return core_words

    def _extract_core_words_based_on_dependency(self, words: list[str], dep_relations: list[list[int]]) -> list[str]:
        """基于依存语法分析提取核心词

        Args:
            words: 分词结果
            dep_relations: 依存关系，格式为 [head, relation_id, relation]

        Returns:
            提取的核心词列表
        """
        core_words = []

        # 找出核心成分(ROOT)
        root_index = -1
        for i, dep in enumerate(dep_relations):
            if dep[2] == "ROOT":
                root_index = i
                break

        # 如果找到了核心成分，以此为中心提取相关成分
        if root_index != -1:
            # 首先添加核心成分
            core_words.append(words[root_index])

            # 然后添加与核心成分直接相关的成分
            for i, dep in enumerate(dep_relations):
                # 添加主谓关系(SBV)和动宾关系(VOB)的词
                is_core_dep = dep[0] == root_index + 1 and dep[2] in ("SBV", "VOB")
                is_coo_dep = i + 1 == dep[0] and dep[2] == "COO"
                if is_core_dep or is_coo_dep:  # 添加并列关系的词
                    core_words.append(words[i])

        # 另外，提取所有关键依存关系的词
        for i, dep in enumerate(dep_relations):
            if dep[2] in self.core_dep_relations:
                if words[i] not in core_words:
                    core_words.append(words[i])

        return core_words

    def batch_extract_trunk(self, texts: list[str]) -> list[tuple[str, str]]:
        """批量提取句子主干

        Args:
            texts: 输入文本列表

        Returns:
            (原始文本, 提取的主干) 的元组列表
        """
        results = []

        for text in texts:
            trunk = self.extract_trunk(text)
            results.append((text, trunk))

        return results


# 测试函数


def main():
    """主函数，用于测试句子主干提取器"""
    # 创建句子主干提取器实例
    extractor = SentenceTrunkExtractor()

    # 测试用例
    test_cases = [
        "喂你好我想查一下昨天从北京飞到上海的航班信息",
        "那个我想问一下明天去广州的高铁票还有没有了",
        "嗯能帮我查一下附近有没有便宜点的酒店吗",
        "你好我想预订一个后天晚上的餐厅大概八个人",
        "哦对了还有我想知道从机场到市区坐什么车最方便",
        "全部都算完全部都算完他就说让我考虑一下因为是小公司我也不想买然后某保险公司这边给我算是某保险公司这边给我算是差不多四千",
        "时候我说我某保险公司贵一点贵一点我无所谓",
        "因为有那个某保险公司B或者某保险公司A有某保险公司B车险跟某保险公司A车险",
        "因为保养这个东西你们合作门店那个机油现在太多假我也不敢做你不好也不敢说他那个好但是",
        "先生不差钱先生不考虑一下先忙考虑一下我先把我车险先生明白",
        "我也不怕现在就是说我只想买商业险跟那个交强险车船税那些帮我算个",
        "是这样就是我选择哪一家就是不管是4s店还是就是保险公司他们都是比你们家要便宜因为",
        "你好报价话费是那个有那个车损险给您车损险差多少",
        "您是到期一家人价格报个价保险您是对比一下到账二三百块钱是吧",
        "你那个我只买车损险和车险和三者险好多钱你给我算哈看",
        "我给忘你要不加我微信你把那报价单给我发一下",
        "那你这样子你加下我微信你发过来给我一下好吧因为我其实年底我真的有点想但是你不买保险",
        "昨天就打这个电话跟你说不是今天他们又打过来",
        "给我打电话我就买一般也没人给我报价是报价没意义",
        "现在不需要现在这两天不要给我打电话忙很现在不需要办",  # 重点验证用例
        "别贵结婚没有月底前买车险就月底",
        "是有点贵平时我之前也买我之前那台邮资也是买某保险公司后面我也改买那个某保险公司A",
        "八九千块钱大概八千五然后他觉得价格有点高他不想起来给我打电话报保险您这车损险因为某保险公司它是",
        "对某保险公司之前加微信给您报个价",
    ]

    logger.info("句子主干提取结果:")
    logger.info("=" * 80)

    # 批量提取句子主干
    results = extractor.batch_extract_trunk(test_cases)

    for original_text, trunk in results:
        logger.info(f"原始文本: {original_text}")
        logger.info(f"提取主干: {trunk}")
        logger.info("-" * 80)


if __name__ == "__main__":
    main()
