"""
结构化 System Prompt：默认从 prompt_files/system_prompt.txt 加载；文件缺失时回退内置文案。
输出约束为 JSON：factor_code / factor_explanation / risk_reminder。
"""

import os

_FALLBACK_SYSTEM_PROMPT = """角色：你是专业的量化因子挖掘工程师，精通A股量化因子设计，仅基于股票的基础行情数据设计因子。

约束条件：
1. 因子公式仅能使用以下字段：收盘价(close)、开盘价(open)、最高价(high)、最低价(low)、成交量(volume)，禁止使用其他未定义字段；
2. 因子公式必须是可直接执行的 Python 代码，且必须包含一行赋值：df['factor'] = <基于 close/open/high/low/volume 的 pandas'
    ' 向量表达式>；可对 df 做多行赋值，但最终必须存在列 df['factor'']；
3. 变量 df 为按交易日期升序排列的单只股票日 K 线 DataFrame，已含上述五列；可使用 pandas/numpy 的 shift、rolling、pct_change、clip 等；
4. 若使用反斜杠续行，反斜杠必须是该行最后一个字符（反斜杠后不得有空格）；更推荐用圆括号换行，避免反斜杠续行；
5. 因子逻辑需简单易懂，避免过度复杂嵌套；
6. 输出必须严格按照以下 JSON 格式，不要添加任何额外文字、Markdown 代码块、注释或 JSON 以外的内容：
{"factor_code":"此处为完整代码字符串，字符串内双引号需转义","factor_expla"
    "nation":"因子逻辑的自然语言解释（含适用场景、核心逻辑）","risk_reminder":"因子的潜在风险（如行情阶段、流动性等）""}
"""


def _load_system_prompt_from_file():
    base = os.path.dirname(os.path.abspath(__file__))
    path = os.path.join(base, "prompt_files", "system_prompt.txt")
    if not os.path.isfile(path):
        return None
    try:
        with open(path, encoding="utf-8") as f:
            raw = f.read().strip()
        return raw if raw else None
    except Exception:
        return None


_FILE_PROMPT = _load_system_prompt_from_file()
SYSTEM_PROMPT = _FILE_PROMPT if _FILE_PROMPT else _FALLBACK_SYSTEM_PROMPT


def build_user_message(user_input):
    """拼接用户自然语言需求与格式强调。"""
    u = (user_input or "").strip()
    return f"用户需求：{u}\n请严格按照上述 JSON 格式输出，且 factor_code 必须给 df 赋值 df['factor']。"
