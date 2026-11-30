"""词典元数据与目录生命周期。

评审裁决：
- 原文要求各类目录有中文名、ID/版本、Owner、定义/证据、适用TTL/审批，
  退役有引用影响分析；
- Literal/枚举＋强校验是值域安全；代码版本记录是工程追踪；二者不会
  自动给出某个业务词项的生效版本、批准人、历史引用和退役影响；
- 不强制所有枚举改数据库/全部动态 CRUD：可保留固定安全值域和代码
  强校验，用版本化声明文件/元数据、受控发布批准、影响查询和历史
  解释补齐最小合同；对不适用 TTL 等字段明确 N/A 理由；
- 不要把安全用途/动作开放成任意新增（值域仍由代码强校验）。

实现口径：
- 固定词项（purpose/claim_status/consent_status/action_status 等枚举）
  以版本化声明（本模块 DICTIONARY，含 batch/version/approved_by）承载：
  每词项含 term_id/中文名/定义/Owner/生效版本/适用 TTL 或 N/A 理由；
- 目录元数据查询：/api/v2/dictionary——按词项列中文名、ID、版本、
  Owner、定义、TTL/N/A、批准人；
- 引用影响分析：word term 退役影响 = 运行时统计该值域值在
  DB 中的引用计数（State.status/claim status/consent status 等），
  不只靠静态枚举声明；
- 批准：声明批次随仓库发布（受控发布=git 评审），approved_by 记录
  批次批准角色；不提供运行时新增枚举值入口（安全值域不开放任意新增）；
- 历史解释：每批次含 since（生效批次）字段，词项可追溯首次引入批次。
"""

from __future__ import annotations

from app.governance.dictionary_approvals import dictionary_approval_evidence

DICTIONARY_BATCH = "service_action"
DICTIONARY_APPROVED_BY = "governance:lead-review"
# 批次历史——每批次实际发布内容与生效说明（可追溯）。
DICTIONARY_HISTORY: list[dict] = [
    {
        "batch": "baseline",
        "approved_by": "governance:lead-review",
        "released": "基线批次（固定值域治理元数据与退役影响）",
        "groups": ["purpose", "claim_status", "consent_status", "action_status", "subject_type"],
        "note": "首批固定值域治理元数据：34 词项（6 用途+8 主张状态+6 同意状态+5 行动状态+9 主体类型）",
    },
    {
        "batch": "extended",
        "approved_by": "governance:lead-review",
        "released": "扩展批次（信息级别/动作类型/结果类型目录补齐）",
        "groups": ["info_level", "action_type", "outcome_type"],
        "note": "补原要求的信息级别（4）与动作类型（4）规范目录＋结果类型（3）：中文名/ID/定义/Owner/TTL N/A 理由齐备",
    },
    {
        "batch": "service_action",
        "approved_by": "governance:lead-review",
        "released": "目录对账批次（action_type 补 service 词项）",
        "groups": ["action_type"],
        "note": (
            "对齐实际运行消费值：action_type 补 service 词项（demo_pack/Consent CARE_ACTIONS 实际消费，"
            "扩展批次目录缺列导致目录与实际值域不一致）；批准证据从硬编码角色标签升级为版本化批准声明文件"
            "（governance/dictionary_approvals.py，含批准人/时间/批次/批准范围），目录 approved_by 引用该声明"
        ),
    },
]

# 状态/类型词项表（供下方推导式逐项展开）：(值, 中文名, 定义)。
_CLAIM_STATUS_TERMS: list[tuple[str, str, str]] = [
    ("DRAFT", "草案", "主张起草中，未提交核验"),
    ("PENDING_VERIFICATION", "待核验", "已提交等待核验（SLA 计时中）"),
    ("ACTIVE", "已生效", "核验通过，当前生效"),
    ("DISPUTED", "争议中", "被争议挂起，待处置"),
    ("REJECTED", "已拒绝", "核验未通过被拒绝"),
    ("RETRACTED", "已撤回", "提交方撤回"),
    ("EXPIRED", "已过期", "超过有效期退出"),
    ("SUPERSEDED", "被取代", "被新主张取代"),
]

_CONSENT_STATUS_TERMS: list[tuple[str, str, str]] = [
    ("granted", "已授权", "授权生效且窗口内"),
    ("unconfirmed", "待确认", "收到授权未完成确认"),
    ("not_yet_valid", "未生效", "授权存在但生效窗口未到"),
    ("expired", "已过期", "授权窗口已过"),
    ("revoked", "已撤销", "授权被撤销（历史保留，不无痕删除）"),
    ("conflict", "冲突", "多条授权裁决冲突，挂起人工处置"),
]

_ACTION_STATUS_TERMS: list[tuple[str, str, str]] = [
    ("pending", "待处理", "行动创建待处理"),
    ("contacted", "已触达", "客户已被触达"),
    ("converted", "已转化", "行动转化成功"),
    ("lost", "已流失", "行动转化失败关闭"),
    ("cancelled", "已取消", "行动被取消"),
]

_SUBJECT_TYPE_TERMS: list[tuple[str, str, str]] = [
    ("PERSON", "自然人", "客户自然人主体（OneID 合并候选）"),
    ("HOUSEHOLD", "家庭", "家庭服务单元（不做 OneID 合并）"),
    ("LEGAL_ENTITY", "法人实体", "公司/合伙等法人主体"),
    ("LEGAL_ARRANGEMENT", "法律安排", "信托/基金会/SPV 等安排主体"),
    ("ORGANIZATION", "组织", "组织与协作角色主体"),
    ("ACCOUNT", "账户", "账户对象（连接到主体，非 OneID 主体）"),
    ("ASSET", "资产", "资产对象（连接到主体，非 OneID 主体）"),
    ("CONTRACT", "合同", "合同对象（连接到主体，非 OneID 主体）"),
    ("CONTACT_POINT", "联系方式", "联系方式对象（连接到主体，非 OneID 主体）"),
]

_INFO_LEVEL_TERMS: list[tuple[str, str, str]] = [
    ("fact", "事实", "经核验的事实类信息（可直接作为图谱主张信息级别）"),
    ("inference", "推断", "由规则/模型推断产生，须与事实区分标注"),
    ("testimony", "转述/陈述", "第三方或客户陈述转述（不等于已核验事实）"),
    ("disputed", "争议", "处于争议裁决中的信息（挂起待处置）"),
]

_OUTCOME_TYPE_TERMS: list[tuple[str, str, str]] = [
    ("converted", "已转化", "行动转化成功结果（经状态机校验）"),
    ("feedback", "客户反馈", "客户反馈回流结果（不改变行动状态，进入漏斗 feedback 阶段）"),
    ("lost", "已流失", "行动转化失败结果（经状态机校验）"),
]

# 固定安全值域词项（枚举类）声明：中文名/定义/Owner/TTL 或 N/A 理由。
# 值域本身由 app/domain/enums.py 代码强校验；本声明提供治理元数据。
DICTIONARY: dict[str, list[dict]] = {
    "purpose": [
        {
            "term_id": "purpose.customer_service",
            "value": "customer_service",
            "name_cn": "客户服务",
            "definition": "日常客户经营与沟通用途（默认经营用途）",
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "用途常量无 TTL：作为授权判定维度长期有效，过期语义不适用",
        },
        {
            "term_id": "purpose.kyc_ubo",
            "value": "kyc_ubo",
            "name_cn": "KYC/受益所有人核验",
            "definition": "反洗钱身份与受益所有人穿透核验用途",
            "owner": "compliance",
            "ttl": None,
            "ttl_na_reason": "合规用途常量无 TTL：核验按案件触发，不按词项过期",
        },
        {
            "term_id": "purpose.family_governance",
            "value": "family_governance",
            "name_cn": "家庭治理",
            "definition": "家庭资产与成员授权治理用途",
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "用途常量无 TTL：家庭治理为长期经营维度",
        },
        {
            "term_id": "purpose.enterprise_service",
            "value": "enterprise_service",
            "name_cn": "企业服务",
            "definition": "企业经营与股权/组织协作服务用途",
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "用途常量无 TTL：企业服务为长期经营维度",
        },
        {
            "term_id": "purpose.risk",
            "value": "risk",
            "name_cn": "风险管理",
            "definition": "风险筛查与敞口评估用途",
            "owner": "risk",
            "ttl": None,
            "ttl_na_reason": "用途常量无 TTL：风险用途按事件触发不按词项过期",
        },
        {
            "term_id": "purpose.all",
            "value": "all",
            "name_cn": "全部用途",
            "definition": "用户选择“全部”——聚合视图，仍逐用途裁决不越过用途限制",
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "聚合选择器无 TTL：不作为独立授权用途",
        },
    ],
    "claim_status": [
        {
            "term_id": f"claim_status.{s}",
            "value": s,
            "name_cn": name,
            "definition": defi,
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "状态机词项无 TTL：状态由治理动作驱动，不由时间过期（到期用 EXPIRED 状态承载）",
        }
        for s, name, defi in _CLAIM_STATUS_TERMS
    ],
    "consent_status": [
        {
            "term_id": f"consent_status.{s}",
            "value": s,
            "name_cn": name,
            "definition": defi,
            "owner": "compliance",
            "ttl": None,
            "ttl_na_reason": "同意六态无词项 TTL：过期由 EXPIRED 状态与窗口裁决承载",
        }
        for s, name, defi in _CONSENT_STATUS_TERMS
    ],
    "action_status": [
        {
            "term_id": f"action_status.{s}",
            "value": s,
            "name_cn": name,
            "definition": defi,
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "行动状态无词项 TTL：状态由行动记录驱动",
        }
        for s, name, defi in _ACTION_STATUS_TERMS
    ],
    "subject_type": [
        {
            "term_id": f"subject_type.{s}",
            "value": s,
            "name_cn": name,
            "definition": defi,
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "主体类型无词项 TTL：类型常量长期有效",
        }
        for s, name, defi in _SUBJECT_TYPE_TERMS
    ],
    # 原要求的信息级别规范目录——
    # RelationshipClaim.information_class / Assertion 口径的固定值域
    # （app.domain.enums.InformationClass 代码强校验）。
    "info_level": [
        {
            "term_id": f"info_level.{s}",
            "value": s,
            "name_cn": name,
            "definition": defi,
            "owner": "governance",
            "ttl": None,
            "ttl_na_reason": "信息级别常量无词项 TTL：级别由证据与治理动作判定，不由时间过期",
        }
        for s, name, defi in _INFO_LEVEL_TERMS
    ],
    # 原要求的动作类型规范目录——
    # Action.action_type / Outcome.outcome_type 固定值域（消费方代码强校验）。
    "action_type": [
        {
            "term_id": "action_type.marketing",
            "value": "marketing",
            "name_cn": "营销行动",
            "definition": "营销触达类行动（需营销用途与授权裁决）",
            "owner": "business",
            "ttl": None,
            "ttl_na_reason": "行动类型常量无词项 TTL：类型长期有效，退役走影响分析",
        },
        {
            "term_id": "action_type.outbound_marketing",
            "value": "outbound_marketing",
            "name_cn": "外呼营销",
            "definition": "外呼/主动触达营销行动（marketing 家族细分）",
            "owner": "business",
            "ttl": None,
            "ttl_na_reason": "行动类型常量无词项 TTL：类型长期有效，退役走影响分析",
        },
        {
            "term_id": "action_type.care",
            "value": "care",
            "name_cn": "客户关怀",
            "definition": "客户关怀/服务类行动（客户服务用途）",
            "owner": "business",
            "ttl": None,
            "ttl_na_reason": "行动类型常量无词项 TTL：类型长期有效，退役走影响分析",
        },
        {
            # 对齐实际运行消费值——demo_pack 创建的正式
            # 行动 action_type="service"（Consent CARE_ACTIONS/
            # ACTION_SCOPE_ALIASES 将 service 映射 care scope 裁决），
            # 目录缺列导致目录与实际值域不一致。
            "term_id": "action_type.service",
            "value": "service",
            "name_cn": "客户服务",
            "definition": "客户服务类行动（care 家族；Consent 按 care scope 裁决，别名见 ACTION_SCOPE_ALIASES）",
            "owner": "business",
            "ttl": None,
            "ttl_na_reason": "行动类型常量无词项 TTL：类型长期有效，退役走影响分析",
        },
        {
            "term_id": "action_type.referral",
            "value": "referral",
            "name_cn": "转介",
            "definition": "专家转介类行动（需 data_share 授权）",
            "owner": "business",
            "ttl": None,
            "ttl_na_reason": "行动类型常量无词项 TTL：类型长期有效，退役走影响分析",
        },
    ],
    # 行动结果类型（Outcome.outcome_type）规范目录
    "outcome_type": [
        {
            "term_id": f"outcome_type.{s}",
            "value": s,
            "name_cn": name,
            "definition": defi,
            "owner": "business",
            "ttl": None,
            "ttl_na_reason": "结果类型常量无词项 TTL：结果由回流驱动",
        }
        for s, name, defi in _OUTCOME_TYPE_TERMS
    ],
}


def dictionary_metadata() -> dict:
    """词典元数据目录（/api/v2/dictionary 消费）。

    - 每词项：term_id/value/中文名/定义/Owner/版本（声明批次）/TTL 或
      N/A 理由/批准人；
    - 批次：DICTIONARY_BATCH（受控发布批次）+ approved_by（批准角色）；
    - 值域不开放运行时新增（安全值域由 enums.py 强校验）。
    """
    # 词项 since_batch 按批次历史回填——扩展批次新增组标 extended，
    # 存量五组保持 baseline（批次历史可追溯，不整批重盖）。
    # service 词项属目录对账批次（逐词项精确回填，
    # 不整组重盖——组内 care 等存量词项保持 extended）。
    new_groups = {"info_level", "action_type", "outcome_type"}
    term_batch_overrides = {"action_type.service": "service_action"}
    groups: dict[str, list[dict]] = {}
    for group, items in DICTIONARY.items():
        since = "extended" if group in new_groups else "baseline"
        groups[group] = [
            {
                **item,
                "since_batch": term_batch_overrides.get(item["term_id"], since),
                "approved_by": DICTIONARY_APPROVED_BY,
            }
            for item in items
        ]
    return {
        "batch": DICTIONARY_BATCH,
        "approved_by": DICTIONARY_APPROVED_BY,
        "approval": dictionary_approval_evidence(),
        "history": DICTIONARY_HISTORY,
        "groups": groups,
        "counts": {g: len(items) for g, items in groups.items()},
        "note": (
            "固定安全值域词项：中文名/ID/版本/Owner/定义/TTL（或 N/A 理由）/批准/批次历史；"
            "值域由代码强校验不开放运行时新增；动态可运营词项（标签/谓词/规则）"
            "走 DB 治理生命周期（/api/v2/tags、/api/v2/predicates、/api/rules）"
        ),
    }


def dictionary_usage(session) -> dict:
    """固定词项在运行时数据中的引用计数（退役影响分析的对账口径）。

    影响分析不只靠静态声明：按当前 DB 实际引用计数列出
    （state.status/action.status/claim.status/consent.status/subject.subject_type），
    供退役决策审阅——引用计数>0 的词项退役需迁移/清理计划。
    """
    from sqlalchemy import func, select

    from app.db import models as m

    usage: dict[str, dict[str, int]] = {}

    def _count(model_col, where=None) -> dict[str, int]:
        q = select(model_col, func.count()).group_by(model_col)
        if where is not None:
            q = q.where(where)
        return {str(k): int(c) for k, c in session.execute(q).all()}

    usage["state.status"] = _count(m.State.status)
    usage["action.status"] = _count(m.Action.status)
    usage["relationship_claim.status"] = _count(m.RelationshipClaim.status)
    usage["consent.status"] = _count(m.Consent.status)
    usage["subject.subject_type"] = _count(m.Subject.subject_type)
    # 新增目录维度的运行时引用计数（消费者影响证据）
    usage["relationship_claim.information_class"] = _count(m.RelationshipClaim.information_class)
    usage["action.action_type"] = _count(m.Action.action_type)
    usage["outcome.outcome_type"] = _count(m.Outcome.outcome_type)
    return {
        "batch": DICTIONARY_BATCH,
        "usage": usage,
        "note": "固定词项运行时引用计数（退役影响分析）：计数>0 的词项退役需迁移/清理计划；计数=0 无存量影响",
    }
