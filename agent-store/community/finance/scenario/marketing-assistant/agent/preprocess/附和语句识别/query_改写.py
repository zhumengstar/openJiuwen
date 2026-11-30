# 车险场景口语核心主干提取（最终合并版）- 解决实体拆分/否定词/冗余问题
import logging

logger = logging.getLogger(__name__)

import re

from ltp import LTP

# -------------------------- 1. 模型加载（本地路径适配）--------------------------
try:
    # 加载本地LTP模型（路径根据实际情况调整，此处为用户提供的./base2）
    ltp = LTP("./base2")
    logger.info("✅ LTP本地模型加载成功")
except Exception as e:
    logger.info(f"❌ 模型加载失败: {str(e)}（请检查模型路径是否正确）")
    ltp = None

# -------------------------- 2. 核心配置（车险场景专属）--------------------------
# 保险领域关键实体（长实体优先，防止分词拆分）
INSURANCE_ENTITIES = {
    "某保险公司B车险",
    "某保险公司A车险",
    "保险公司",
    "报价单",  # 长实体优先
    "车损险",
    "三者险",
    "商业险",
    "交强险",
    "车船税",
    "某保险公司",
    "某保险公司A",
    "某保险公司B",
    "车险",
    "4s店",
    "报价",
}

# 需过滤的口语冗余词（寒暄/助词/无意义词）
REDUNDANT_WORDS = (
    r"嗯|啊|哦|呢|吧|啦|呀|呃|那个|这个|对了|还有|这样子|好吧|其实|真的|有点|大概|平时|后面|对|之前|现在|这两天|别|没有|月底"
    r"|就是|哈|因为|但是|所以|然后|他就说|让我|我也|不想|不敢|不好|不差钱|明白|无所谓|忙很|忘|哦对了|时候|先生|那你|东西|一下|起来|喂|你好"
    r"|我|你|您|他|它|这|那|的|了|吗|呢|吧|啊|哦|呃|呀|啦|就|也|只|太|多|好|一般|好多|点|下|过|来|前|后|台|块|钱|个"
    r"|一|二|三|四|五|六|七|八|九|十|百|千|万|亿|和|跟|或|还是|不管|这样|这样子"
)

# 需保留的否定词组合（避免丢失核心语义）
NEGATIVE_TERMS = {"不", "不需要", "不想", "不贵"}

# 需过滤的辅助动词（非核心动作）
AUXILIARY_VERBS = {"能", "帮", "想", "要", "给", "有", "是", "比", "差", "到", "办", "没", "完", "个"}


# -------------------------- 3. 预处理函数（实体保护+冗余过滤）--------------------------
def preprocess_insurance_text(text):
    # 步骤1：保护关键实体（用特殊标记避免分词拆分，长实体优先）
    for entity in sorted(INSURANCE_ENTITIES, key=lambda x: -len(x)):
        if entity in text:
            text = text.replace(entity, f"__{entity}__")  # 临时标记实体

    # 步骤2：移除口语冗余词
    text = re.sub(REDUNDANT_WORDS, "", text)

    # 步骤3：处理重复表达（如“算完算完”→“算完”，“贵一点贵一点”→“贵一点”）
    text = re.sub(r"(\w{2,})\1+", r"\1", text)  # 多字词去重
    text = re.sub(r"(\w)\1+", r"\1", text)  # 单字词去重

    # 步骤4：恢复实体标记（去掉临时__符号）
    text = text.replace("__", "")

    # 步骤5：处理否定词（避免“不”单独出现，如“不需要”保留完整）
    text = re.sub(r"不(\s+|$)", "不", text)

    # 步骤6：移除标点符号（只保留文字和否定词“不”）
    text = re.sub(r"[^\w不]", "", text)

    return text.strip()


# -------------------------- 4. 核心提取函数（实体合并+语义聚焦）--------------------------
def extract_insurance_core(text):
    if ltp is None:
        return "❌ 模型未加载，无法提取核心"

    # 预处理文本
    processed_text = preprocess_insurance_text(text)
    if not processed_text:
        return "（无有效核心信息）"

    try:
        # 调用LTP获取分词、词性、依存分析结果
        results = ltp([processed_text])
        words = results[0][0] if (results and results[0]) else []  # 分词结果
        dep_relations = results[2][0] if (results and results[2]) else []  # 依存关系

    except Exception as ex:
        return f"❌ 分析失败: {str(ex)}"

    # 步骤1：合并被拆分的关键实体（如“人”+“保”→“某保险公司”）
    merged_words = []
    i = 0
    while i < len(words):
        # 优先匹配2字实体（如“某保险公司”“车险”）
        if i + 1 < len(words):
            two_word_comb = f"{words[i]}{words[i + 1]}"
            if two_word_comb in INSURANCE_ENTITIES:
                merged_words.append(two_word_comb)
                i += 2
                continue
        # 匹配单字实体或否定词
        if words[i] in INSURANCE_ENTITIES or words[i] in NEGATIVE_TERMS:
            merged_words.append(words[i])
        else:
            merged_words.append(words[i])
        i += 1
    words = merged_words  # 更新为合并后的分词列表

    # 步骤2：寻找核心动词（ROOT节点，排除辅助动词）
    root_idx = -1
    for idx, rel in enumerate(dep_relations):
        if len(rel) == 2:
            head_idx, dep_type = rel
            # 核心动词需满足：是ROOT节点 + 非辅助动词
            if dep_type == "ROOT" and (idx < len(words) and words[idx] not in AUXILIARY_VERBS):
                root_idx = idx
                break

    # 步骤3：若ROOT是辅助动词，替换为其关联的实义动词（如“帮我算”→核心“算”）
    if root_idx != -1 and root_idx < len(words) and words[root_idx] in AUXILIARY_VERBS:
        for idx, rel in enumerate(dep_relations):
            if len(rel) == 2:
                head_idx, dep_type = rel
                # 找到辅助动词的动宾宾语（实义动词）
                is_aux_verb_obj = (head_idx - 1 == root_idx) and dep_type == "VOB"
                is_valid_replacement = idx < len(words) and words[idx] not in AUXILIARY_VERBS
                if is_aux_verb_obj and is_valid_replacement:
                    root_idx = idx
                    break

    # 步骤4：收集核心词（核心动词+主谓宾成分+实体+否定词）
    core_indices = set()
    if root_idx != -1 and root_idx < len(words):
        core_indices.add(root_idx)  # 加入核心动词
        # 收集核心动词的主语（SBV）、宾语（VOB/FOB）
        for idx, rel in enumerate(dep_relations):
            if len(rel) == 2:
                head_idx, dep_type = rel
                if (head_idx - 1 == root_idx) and dep_type in {"SBV", "VOB", "FOB"}:
                    # 过滤辅助动词，保留实体/否定词/实义词
                    if (idx < len(words)) and (words[idx] not in AUXILIARY_VERBS or words[idx] in NEGATIVE_TERMS):
                        core_indices.add(idx)
    # 兜底：无ROOT时，保留实体、否定词、非辅助动词
    else:
        for idx, word in enumerate(words):
            if word in INSURANCE_ENTITIES or word in NEGATIVE_TERMS or word not in AUXILIARY_VERBS:
                core_indices.add(idx)

    # 步骤5：去重+按原顺序排列（避免重复核心词）
    seen = set()
    core_words = []
    for idx in sorted(core_indices):
        if 0 <= idx < len(words):
            word = words[idx]
            # 过滤条件：未重复 + 非辅助动词 或 是否定词
            if word not in seen and (word not in AUXILIARY_VERBS or word in NEGATIVE_TERMS):
                seen.add(word)
                core_words.append(word)
    core_words = [c for c in core_words if c != "_"]
    return " ".join(core_words)


# -------------------------- 5. 测试运行（车险场景用例）--------------------------
if __name__ == "__main__":
    # 车险场景口语测试用例（用户提供完整集合）
    spoken_cases = [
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
        "现在不需要现在这两天不要给我打电话忙很现在不需要办",
        "别贵结婚没有月底前买车险就月底",
        "是有点贵平时我之前也买我之前那台邮资也是买某保险公司后面我也改买那个某保险公司A",
        "八九千块钱大概八千五然后他觉得价格有点高他不想起来给我打电话报保险您这车损险因为某保险公司它是",
        "对某保险公司之前加微信给您报个价",
    ]

    # 输出结果
    logger.info("\n" + "=" * 60)
    logger.info("          车险场景口语核心提取结果（最终合并版）")
    logger.info("=" * 60)
    for idx, case in enumerate(spoken_cases, 1):
        core_content = extract_insurance_core(case)
        # 格式化输出（长文本截断，保持整洁）
        logger.info(f"\n{idx:2d}. 原始口语：{case[:50]}{'...' if len(case) > 50 else ''}")
        logger.info(f"    核心主干：{core_content}")
    logger.info("\n" + "=" * 60)
