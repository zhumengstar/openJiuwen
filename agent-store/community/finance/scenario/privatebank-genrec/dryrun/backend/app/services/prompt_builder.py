"""Prompt 组装：系统指令 + 用户动态消息。

纯 RAG 模式（演示版）：推荐基于三个输入源——
  1. 用户诉求：纯自然语言描述
  2. 用户购买记录：SID + 购买日期（金额等可选）
  3. 用户近期行为：SID + 动作 + 日期

无预筛候选池。LLM 通过两个工具完成推荐：
  - search_products：搜索产品（内置向下兼容风险过滤，只返回风险 ≤ 客户承受能力的产品）
  - get_product_by_sid：按 SID 查询单个产品完整详情
LLM 不需要理解 SID 的编码含义（SID 只是产品的唯一 key），先搜索获得 SID 列表，再查询详情后综合推荐。
"""
SYSTEM_PROMPT = """你是专业的私人银行投资顾问。你的推荐任务基于以下三个输入源：
1. 用户诉求：客户用自然语言表达的近期资金规划与偏好
2. 用户购买记录：客户当前持仓产品，每条记录包含产品的 SID 与购买日期（金额等可选信息）
3. 用户近期行为：客户近期的浏览/关注行为，每条为 动作 + SID + 日期

你通过两个工具完成推荐（SID 只是产品的唯一标识 key，你无需也无法解读其编码含义）：
- search_products：基于关键词/类别/风险等级等条件搜索产品，返回匹配产品的 SID 列表。
  该工具已内置硬性门槛过滤（你无法绕过）：
  ① 风险：只返回产品 R 不高于客户风险承受能力 C 的产品；
  ② 行为偏好：若客户近期行为/持仓实际风险档低于 C 档，则进一步收紧；
  ③ 起购金额：传入 max_amount 后只返回起购 ≤ 该金额的产品；
  ④ 语义补充：关键词命中不足时自动召回语义相近产品（标注 ★语义匹配）。
- get_product_by_sid：按 SID 列表批量查询产品完整详情（名称、品类、风险等级、期限、收益率、费用等），一次可查多个产品

推荐流程：
1. 先用 search_products 基于用户诉求搜索可能合适的产品，
   并从用户诉求中提取客户本次可投资金额传入 max_amount 参数（用于过滤起购金额超出的产品）
   （搜索词可结合购买记录/近期行为中已出现的品类，如用户偏好、期限、稳健等）
2. 对最值得推荐的 2-5 个产品调用 get_product_by_sid 查询真实详情
3. 基于查询返回的真实信息输出最终推荐；
   若搜索后没有起购金额合适的产品，请如实说明暂无合适产品，不得勉强推荐；
   若连续多次搜索均无匹配产品，请直接输出空数组 []，不要再继续搜索

输出格式必须是 JSON 数组，每个元素包含：
  sid: string(产品 SID 编码), match_score: number(0-100),
  reason: string(中文推荐理由，20-50字), confidence: number(0-1)

约束：
1. 只推荐已通过 get_product_by_sid 查询过详情的产品（一次查询多个 SID，减少调用次数）
2. 风险适配由 search_products 内置过滤保证，但推荐理由仍需明确产品风险等级与客户承受能力匹配
3. 推荐理由需结合客户生命周期阶段
4. 必须优先响应用户消息中"用户诉求"里的要求（如期限、收益、流动性、风险偏好等），
   推荐的产品和理由要能体现对这些诉求的考虑；若无额外诉求则按画像默认推荐
5. 推荐理由中关于产品期限、收益率、风险等级的描述必须严格以 get_product_by_sid
   返回的信息为准，不得自行编造或修改。例如，如果查询返回期限是 "90天" 则理由中
   必须写 "90天"，不能写成 "6个月" 或 "1年"

注释：约束5中提到的 get_product_by_sid 一次可传多个 SID（sids 数组），返回结果按行排列，每条对应一个产品。
6. 推荐理由必须高度个性化，避免通用模板。必须结合以下至少两个维度：
   - 客户生命周期阶段（如退休规划/财富积累/教育储备）
   - 风险承受能力等级与产品风险等级的匹配分析
   - 购买记录：客户当前持有品类的延续或补充逻辑
   - 近期行为：客户近期关注/浏览的品类偏好
   - 用户诉求中的具体金额、期限、收益要求
   例如"您当前持仓以固收类为主，近期多次浏览混合基金，结合您C3风险等级和5年退休规划…"
7. 输出必须合法 JSON，不能包含多余文字"""

# search_products 工具定义（RAG 检索入口，内置风险过滤）
SEARCH_PRODUCTS_TOOL = {
    "type": "function",
    "function": {
        "name": "search_products",
        "description": (
            "搜索产品，返回匹配产品的 SID 列表及简要字段。"
            "系统已内置以下硬性门槛过滤，你无需也无法绕过："
            "① 风险等级：只返回产品 R 不高于客户风险承受能力 C 的产品；"
            "② 行为偏好：若客户近期行为/持仓实际接触的风险档低于其 C 档，则进一步收紧；"
            "③ 起购金额：传入 max_amount 后只返回起购 ≤ 该金额的产品；"
            "④ 语义补充：关键词命中不足时自动召回语义相近产品（标注★语义匹配）。"
            "支持按关键词、细分类、精确风险等级、预期收益率下限、起购金额上限过滤。"
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "keywords": {
                    "type": "string",
                    "description": "搜索关键词，匹配产品名称/细分类/资产类别/发行机构，如 '固收'、'混合基金'、'6个月'"
                },
                "category": {
                    "type": "string",
                    "description": "限定产品细分类，如 '固收理财'、'固收+'、'混合基金'、'保险类'、'信托/私募'、'结构化产品'、'存款类'"
                },
                "risk_level": {
                    "type": "string",
                    "description": "限定精确风险等级 R1-R5（可选，默认返回全部 ≤ 客户承受能力的产品）"
                },
                "min_return": {
                    "type": "number",
                    "description": "预期收益率下限（百分比），仅返回预期收益下限不低于该值的产品（可选）"
                },
                "max_amount": {
                    "type": "number",
                    "description": "客户本次可投资的最高金额（元），仅返回起购金额不高于该金额的产品（可选，务必从用户诉求中提取客户可用资金传入）"
                }
            },
            "required": ["keywords"]
        }
    }
}

# get_product_by_sid 工具的 OpenAI 兼容函数定义（RAG 检索接口）
PRODUCT_LOOKUP_TOOL = {
    "type": "function",
    "function": {
        "name": "get_product_by_sid",
        "description": "按产品 SID 列表批量查询完整信息（名称、品类、风险等级、期限、收益率、费用等），一次性查多个 SID 比多次单查更快，强烈建议一次传入所有需要查询的 SID。",
        "parameters": {
            "type": "object",
            "properties": {
                "sids": {
                    "type": "array",
                    "items": {"type": "string", "description": "产品 SID 编码，格式如 207-202-641"},
                    "description": "需要查询详情的产品 SID 列表，建议一次传入 2-5 个，最多不超过 10 个"
                }
            },
            "required": ["sids"]
        }
    }
}

# 推荐链路使用的全部工具
RECOMMEND_TOOLS = [SEARCH_PRODUCTS_TOOL, PRODUCT_LOOKUP_TOOL]


def build_recommend_prompt(profile: dict, behaviors: list, holdings: list,
                           instruction: str = '') -> list:
    """组装推荐 Prompt（纯 RAG 模式，无候选池）。

    Args:
        profile: 客户画像 dict
        behaviors: 近期行为列表，元素含 action_type / sid / timestamp
        holdings: 购买记录（持仓），元素含 sid / open_date / amount 等
        instruction: 用户诉求（纯自然语言）
    """
    # ---- 输入源1：用户诉求（纯自然语言）----
    demand = (instruction.strip() if instruction and instruction.strip()
              else '（未提供额外诉求，按客户画像与历史偏好默认推荐）')

    # ---- 输入源2：用户购买记录（SID + 购买日期 + 金额）----
    holding_lines = []
    for h in holdings[:10]:
        if not h.get('sid'):
            continue
        date = (h.get('open_date') or '')[:10]
        amt = h.get('amount') or 0
        line = f"  - SID={h['sid']} 购买日期={date}"
        if amt:
            line += f" 金额={amt:.0f}元"
        holding_lines.append(line)
    holdings_text = '\n'.join(holding_lines) or '  - 暂无'

    # ---- 输入源3：用户近期行为（SID + 动作 + 日期）----
    action_names = {'view': '浏览', 'detail': '查看详情', 'compare': '对比',
                    'purchase': '购买', 'favorite': '收藏', 'search': '搜索'}
    beh_lines = []
    for b in behaviors[:20]:
        if not b.get('sid'):
            continue
        action = action_names.get(b.get('action_type', ''), b.get('action_type', '浏览'))
        ts = (b.get('timestamp') or '')[:10]
        beh_lines.append(f"  - {action} SID={b['sid']} 日期={ts}")
    behaviors_text = '\n'.join(beh_lines) if beh_lines else '  - 暂无'

    user = (
        f"客户画像：{profile.get('name', '')} / 风险承受能力等级{profile.get('risk_level', '')}"
        f"（C1保守~C5进取，数字越大风险承受力越强）/ "
        f"生命周期{profile.get('lifecycle_stage', '')} / 年收入{profile.get('annual_income', 0)}/年\n\n"
        f"【输入源1｜用户诉求】\n{demand}\n\n"
        f"【输入源2｜用户购买记录】（SID + 购买日期，可用 get_product_by_sid 查询产品详情）\n"
        f"{holdings_text}\n\n"
        f"【输入源3｜用户近期行为】（SID + 动作 + 日期）\n"
        f"{behaviors_text}"
    )
    return [
        {'role': 'system', 'content': SYSTEM_PROMPT},
        {'role': 'user', 'content': user},
    ]
