"""Dialogue 治理层公开稳定错误码。

所有拒绝与失败都以稳定 code 对外，message 面向操作者，不携带宿主路径、
凭据或模型内部推理；失败关闭是本 Builder 的核心语义。
"""

from __future__ import annotations

from typing import Optional

# 存储与版本治理
IMMUTABLE_VIOLATION = "IMMUTABLE_VIOLATION"      # 已存在版本不可重新登记/原地修改
DUPLICATE_VERSION = "DUPLICATE_VERSION"          # 同 id+version 重复登记
UNKNOWN_REF = "UNKNOWN_REF"                      # 引用的流程/节点/资产不存在
RESOLUTION_FAILED = "RESOLUTION_FAILED"          # 绑定依赖损坏或无法完整解析
PUBLISH_VALIDATION_FAILED = "PUBLISH_VALIDATION_FAILED"
CYCLIC_REF = "CYCLIC_REF"

# 审核状态门禁
NOT_APPROVED = "NOT_APPROVED"                    # 草稿/待审核内容不可发布或播放
RETIRED = "RETIRED"                              # 已停用资产不可播放
OUT_OF_MANIFEST = "OUT_OF_MANIFEST"              # 引用不在运行绑定的依赖快照内

# 受控变量校验
VAR_MISSING = "VAR_MISSING"                      # 缺少必填变量
VAR_UNKNOWN = "VAR_UNKNOWN"                      # 出现未声明变量
VAR_TYPE_MISMATCH = "VAR_TYPE_MISMATCH"          # 变量类型不符
VAR_FORMAT_INVALID = "VAR_FORMAT_INVALID"        # 变量格式约束不满足

# 语音资产
VOICE_MISSING = "VOICE_MISSING"                  # 可播放话术缺少语音绑定
VOICE_MISMATCH = "VOICE_MISMATCH"                # 语音版本与文本版本不匹配

ALL_CODES = (
    IMMUTABLE_VIOLATION, DUPLICATE_VERSION, UNKNOWN_REF, RESOLUTION_FAILED,
    PUBLISH_VALIDATION_FAILED, CYCLIC_REF, NOT_APPROVED, RETIRED,
    OUT_OF_MANIFEST, VAR_MISSING, VAR_UNKNOWN, VAR_TYPE_MISMATCH,
    VAR_FORMAT_INVALID, VOICE_MISSING, VOICE_MISMATCH,
)


class DialogueGovernanceError(Exception):
    """治理层稳定错误：code 对外可审计，message 可操作，不携带敏感信息。"""

    def __init__(self, code: str, message: str,
                 field: Optional[str] = None, retryable: bool = False) -> None:
        super().__init__(f"[{code}] {message}")
        self.code = code
        self.message = message
        self.field = field
        self.retryable = retryable

    def as_dict(self) -> dict:
        return {"code": self.code, "message": self.message,
                "field": self.field, "retryable": self.retryable}
