"""固定值域词典的版本化批准声明。

业务背景：值域词典（purpose / claim_status / consent_status / action_status /
subject_type / info_level / action_type / outcome_type）面向业务发布，发布
前需业务 Owner 对词项范围真实签批。当前三组词项均无签批事实，故如实登记
为 pending；运行时只读，records=[] 表示没有可引用的已批准记录。

结构（pending 条目）：
- record_id：稳定记录身份；
- key：词项集合标识；
- reviewed_at：最近一次评估发生日（不是批准日）；
- status："pending"（固定）；
- pending_reason：为什么不是批准（开发交付授权 ≠ 业务词项签审）；
- scope：涉及的词项组与词项数量（供未来批准人核对）；
- consumption：实际运行消费位置（代码引用，与批准状态无关）。

升级路径：未来批次若获业务 Owner 真实签批（明确批准人 / 时间 / 词项范围 /
可核验批准依据），把对应 pending 条目升级为批准记录（新增 approved_by /
approved_at / decided_scope / authorization 字段），不补写虚构历史。
"""

from __future__ import annotations

# 当前不存在真实业务词项批准事实：已批准记录为空，三组如实标 pending
# （不虚列已批准历史）；未来真实签审后才升为批准记录。
DICTIONARY_APPROVALS: list[dict] = []

DICTIONARY_PENDING: list[dict] = [
    {
        "record_id": "dict-pending-baseline",
        "key": "baseline",
        "reviewed_at": "2026-10-28",
        "status": "pending",
        "pending_reason": (
            "该组词项仅有开发交付授权（按交付批次一次性开发），"
            "未见有权批准者对词项范围的真实签批记录"
        ),
        "scope": {
            "groups": ["purpose", "claim_status", "consent_status", "action_status", "subject_type"],
            "terms": 34,
        },
        "consumption": {
            "value_source": "app/domain/enums.py（值域代码强校验）",
            "metadata_api": "/api/v2/dictionary groups 五组",
        },
    },
    {
        "record_id": "dict-pending-extended",
        "key": "extended",
        "reviewed_at": "2026-10-28",
        "status": "pending",
        "pending_reason": (
            "该组词项仅有开发交付授权（按交付批次一次性开发），"
            "未见有权批准者对词项范围的真实签批记录"
        ),
        "scope": {
            "groups": ["info_level", "action_type", "outcome_type"],
            "terms": 11,
        },
        "consumption": {
            "value_source": "app/services/dictionary.py DICTIONARY 三组（扩展组）",
            "metadata_api": "/api/v2/dictionary groups info_level/action_type/outcome_type",
        },
    },
    {
        "record_id": "dict-pending-service-action",
        "key": "service_action",
        "reviewed_at": "2026-10-28",
        "status": "pending",
        "pending_reason": (
            "该词项仅有开发交付授权（一次性修复计划交付），"
            "未见有权批准者对词项范围的真实签批记录"
        ),
        "scope": {
            "groups": ["action_type"],
            "terms": ["action_type.service"],
        },
        "consumption": {
            "value_source": "app/services/demo_pack.py 正式行动 action_type='service'（4 条存量实际消费值）",
            "scope_mapping": "app/security/consent.py ACTION_SCOPE_ALIASES/CARE_ACTIONS（service→care scope 裁决）",
            "dto_validation": "app/schemas/dto.py ActionCreate.action_type 值域校验与目录对齐",
        },
    },
]


def dictionary_approval_evidence() -> dict:
    """当前批次的批准证据（/api/v2/dictionary 消费）。

    如实返回：records=[]（当前无真实业务词项批准）、pending=三组待批准
    条目、current_batch_record=None。批准记录只有在业务 Owner 真实签批后
    才会出现；pending 不可被运行时当作已批准消费（records 为空即无批准可引用）。
    """
    return {
        "current_batch_record": None,
        "records": DICTIONARY_APPROVALS,
        "pending": DICTIONARY_PENDING,
        "note": (
            "版本化批准声明（governance/dictionary_approvals.py，受控发布=git 评审）："
            "开发授权/修复评审与业务词项批准分清——三组词项仅有开发交付授权，"
            "不构成业务词项发布签审，如实标 pending；"
            "records=[] 无已批准记录（不虚列批准历史）；未来业务 Owner 真实签批后"
            "升级为批准记录；运行时只读，不开放新增批准"
        ),
    }
