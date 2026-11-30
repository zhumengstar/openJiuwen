"""端到端测试共享夹具。

将 `agent/`（mktrisk_engine）加入 sys.path（append 追加方式，不做前插），
并清除大模型相关环境变量，保证智能分析场景走内置规则回退。
"""

import os
import sys

AGENT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "agent")
if AGENT_DIR not in sys.path:
    sys.path.append(AGENT_DIR)

# 清除大模型环境变量 → generate_analysis_suggestions 必走规则回退
for _var in ("MAAS_API_KEY", "LLM_API_KEY", "MAAS_BASE_URL", "LLM_API_BASE", "MAAS_MODEL", "LLM_MODEL"):
    os.environ.pop(_var, None)
