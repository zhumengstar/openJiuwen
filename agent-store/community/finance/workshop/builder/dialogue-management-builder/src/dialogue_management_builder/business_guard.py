"""配置的输出边界；客户意图由模型结合完整语境理解。"""

from __future__ import annotations

import re


def validate_reply(reply: str, scenario: dict, identity_confirmed: bool) -> None:
    if not reply.strip() or len(reply) > 1200:
        raise ValueError("invalid-customer-reply")
    for pattern in scenario["prohibited_output_patterns"]:
        if re.search(pattern, reply):
            raise ValueError("business-boundary-denied")
    if not identity_confirmed:
        for term in scenario["sensitive_terms"]:
            if term in reply:
                raise ValueError("identity-not-confirmed")
