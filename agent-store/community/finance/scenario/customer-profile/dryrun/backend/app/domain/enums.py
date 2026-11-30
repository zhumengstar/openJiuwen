"""领域枚举：状态、生命周期、核验、决策、关系治理、同意、行动（等）。"""

from __future__ import annotations

from enum import StrEnum


class SubjectType(StrEnum):
    PERSON = "PERSON"
    HOUSEHOLD = "HOUSEHOLD"
    LEGAL_ENTITY = "LEGAL_ENTITY"
    LEGAL_ARRANGEMENT = "LEGAL_ARRANGEMENT"
    ORGANIZATION = "ORGANIZATION"
    # Account/Asset/Contract/ContactPoint 为连接到
    # 主体（人/组织角色）的对象类型——不是独立 OneID 合并主体；经谓词
    # owns_account/holds_asset/party_to_contract/reachable_at 与主体连接。
    ACCOUNT = "ACCOUNT"
    ASSET = "ASSET"
    CONTRACT = "CONTRACT"
    CONTACT_POINT = "CONTACT_POINT"


class StateStatus(StrEnum):
    ACTIVE = "active"
    REVIEW_DUE = "review_due"
    REVOKED = "revoked"
    EXPIRED = "expired"
    CORRECTED = "corrected"  # 纠错专属，区别于客户撤销


class VerificationStatus(StrEnum):
    """核验维度独立于生命周期：active ≠ confirmed。"""

    UNVERIFIED = "unverified"
    INFERRED_VALID = "inferred_valid"  # 有效推断
    CONFIRMED = "confirmed"  # 有独立核验信息
    UNKNOWN = "unknown"  # 未知（缺失，不是 0）


class AssertionType(StrEnum):
    """意图语义候选类别。"""

    ASSERT_NEED = "ASSERT_NEED"
    WITHDRAW_NEED = "WITHDRAW_NEED"
    REJECT_PRESENTATION = "REJECT_PRESENTATION"
    CONDITIONAL_CHANGE = "CONDITIONAL_CHANGE"
    UNCERTAIN_CHANGE = "UNCERTAIN_CHANGE"
    THIRD_PARTY_REPORT = "THIRD_PARTY_REPORT"
    NO_RELEVANT_ASSERTION = "NO_RELEVANT_ASSERTION"
    UNRESOLVED = "UNRESOLVED"


class Polarity(StrEnum):
    POSITIVE = "positive"
    NEGATIVE = "negative"
    UNKNOWN = "unknown"


class DecisionType(StrEnum):
    """纯 Reducer 输出。"""

    UPSERT_ACTIVE = "UPSERT_ACTIVE"
    REVOKE_EXPLICIT = "REVOKE_EXPLICIT"
    MARK_REVIEW_DUE = "MARK_REVIEW_DUE"
    EXPIRE = "EXPIRE"
    CORRECT_INVALID = "CORRECT_INVALID"
    NO_CHANGE = "NO_CHANGE"


class ExtractionStatus(StrEnum):
    COMPLETE = "complete"
    PARTIAL = "partial"
    FAILED = "failed"


class ExtractionQuality(StrEnum):
    """覆盖/失败原因分类，不混用 []。"""

    OK = "ok"
    EMPTY_VALID = "empty_valid"  # 合法空结果
    NOT_CONFIGURED = "not_configured"
    TIMEOUT = "timeout"
    REFUSED = "refused"
    BAD_JSON = "bad_json"
    TRUNCATED = "truncated"
    ABSTAINED = "abstained"
    PARTIAL_COVERAGE = "partial_coverage"  # 部分候选校验失败被隔离，覆盖不完整


class ClaimStatus(StrEnum):
    """关系治理状态机。"""

    DRAFT = "DRAFT"
    PENDING_VERIFICATION = "PENDING_VERIFICATION"
    ACTIVE = "ACTIVE"
    DISPUTED = "DISPUTED"
    REJECTED = "REJECTED"
    RETRACTED = "RETRACTED"
    EXPIRED = "EXPIRED"
    SUPERSEDED = "SUPERSEDED"


class ConsentStatus(StrEnum):
    """Consent 六态，不布尔化。"""

    GRANTED = "granted"
    UNCONFIRMED = "unconfirmed"
    NOT_YET_VALID = "not_yet_valid"
    EXPIRED = "expired"
    REVOKED = "revoked"
    CONFLICT = "conflict"


class Purpose(StrEnum):
    CUSTOMER_SERVICE = "customer_service"
    KYC_UBO = "kyc_ubo"
    FAMILY_GOVERNANCE = "family_governance"
    ENTERPRISE_SERVICE = "enterprise_service"
    RISK = "risk"
    ALL = "all"  # 用户可选“全部”，但不越过用途或读取全库


class ActionStatus(StrEnum):
    PENDING = "pending"
    CONTACTED = "contacted"
    CONVERTED = "converted"
    LOST = "lost"
    CANCELLED = "cancelled"


class JobStatus(StrEnum):
    PENDING = "pending"
    RUNNING = "running"
    SUCCEEDED = "succeeded"
    FAILED = "failed"
    DEAD = "dead"


class BoundaryKind(StrEnum):
    STATE_TTL = "state_ttl"
    CONSENT_EXPIRY = "consent_expiry"
    REVIEW_DUE = "review_due"


class MemoryMode(StrEnum):
    DISABLED = "disabled"
    SHADOW = "shadow"
    MAIN_READ = "main_read"


class RelationDirection(StrEnum):
    DIRECTED = "directed"
    UNDIRECTED = "undirected"


class InformationClass(StrEnum):
    FACT = "fact"
    INFERENCE = "inference"
    TESTIMONY = "testimony"  # 转述/陈述
    DISPUTED = "disputed"


class Severity(StrEnum):
    LOW = "low"
    MEDIUM = "medium"
    HIGH = "high"
    SENSITIVE = "sensitive"
