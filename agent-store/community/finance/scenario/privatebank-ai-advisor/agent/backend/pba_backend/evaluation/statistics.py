# -*- coding: utf-8 -*-
"""统计产物严格合同（R13 §5.3 / R03-F09，REQ-0053—0060/0065；R14 §5.3 升级）。

发布消费侧必填合同：completed 分析的 report_payload.statistical_artifact 必须能
解析为完整 StatisticalArtifact——缺失/类型错误/空值一律不合格（"必须声明且可验证"，
不是"若声明则检查"）。任意非空结论文字不再构成统计证据。

R14 §5.3 升级（内容可验证，不只形状）：
- pair_manifest：逐 Pair 清单（pair_id/revision/content_hash），服务端按库内
  权威 PairRevisionRow 重算比对——混合修订集合（A r2/B r1）可合法表达；
- pair_content_hash：语义升级为 manifest 整体 canonical hash（服务端重算比对）；
  仅验格式不再采信（全 0 hash 反例关闭）；
- trial_id/metrics/value/verdict 的一致性由发布守卫按权威数据核对（reports.py），
  本模型只承载合同形状。
"""
from __future__ import annotations

from pydantic import BaseModel, Field, field_validator, model_validator

STATISTICAL_ARTIFACT_SCHEMA_VERSION = "pba-stat-artifact-2"


class PairManifestEntry(BaseModel):
    """样本 manifest 条目：pair_id + revision + content_hash（逐条绑定，R14 §5.3.1）。"""

    pair_id: str = Field(min_length=1)
    revision: int = Field(ge=1)
    content_hash: str = Field(min_length=1)

    @field_validator("revision", mode="before")
    @classmethod
    def _strict_int(cls, v):
        if isinstance(v, bool):
            raise ValueError("revision 必须是严格整数，收到布尔值")
        if isinstance(v, float):
            raise ValueError(f"revision 必须是严格整数，收到浮点 {v}")
        if isinstance(v, str):
            raise ValueError(f"revision 必须是严格整数，收到字符串 {v!r}")
        return v


class StatisticalArtifactMetric(BaseModel):
    """单个预注册指标结果：名称 + 数值 + 判定（improved/non_inferior/not_improved/inconclusive）。"""

    name: str = Field(min_length=1)
    value: float
    verdict: str = Field(pattern="^(improved|non_inferior|not_improved|inconclusive)$")

    @field_validator("value", mode="before")
    @classmethod
    def _finite_value(cls, v):
        """R14 §5.3.3：数值须有限——inf/nan 不能作为统计结果（且 pydantic 默认拒绝）。"""
        if isinstance(v, float) and (v != v or v in (float("inf"), float("-inf"))):
            raise ValueError(f"指标数值必须是有限数值，收到 {v!r}")
        return v


class StatisticalArtifact(BaseModel):
    """试点效果声称的统计证据合同（必填字段全量、类型严格、无隐式转换）。

    - pairs：样本 Pair 清单（严格字符串列表，非空；元素为库内 pair_id）
    - pair_manifest：逐 Pair 清单（R14 §5.3.1——pair_id/revision/content_hash 逐条
      绑定；服务端按权威存储重算比对，单一 pair_revision 无法表达混合修订集合）
    - pair_revision：legacy 字段（历史修订值），不再单独采信——资格以 manifest 逐条为准
    - pair_content_hash：样本 manifest 整体 canonical hash（服务端重算比对）
    - independent_units：独立单元数（与服务端 client_mapping 去重计算一致）
    - protocol_ref：协议引用（protocol_id@revision，与报告证据声明协议一致）
    - trial_id：试点标识（与统计结论引用的分析行 trial_id 一致）
    - metrics：预注册指标结果（非空；指标 id 须在批准协议 primary+secondary 内；
      value/verdict 由服务端按权威数据重算核对）
    - conclusion：统计结论（非空；允许"未证实改善/结果不确定"，不强行正向）
    - schema_version：合同版本
    """

    schema_version: str = STATISTICAL_ARTIFACT_SCHEMA_VERSION
    pairs: list[str] = Field(min_length=1)
    pair_manifest: list[PairManifestEntry] = Field(min_length=1)
    pair_revision: int = Field(ge=1)
    pair_content_hash: str = Field(min_length=1)
    independent_units: int = Field(ge=1)
    protocol_ref: str = Field(min_length=1)
    trial_id: str = Field(min_length=1)
    metrics: dict[str, StatisticalArtifactMetric] = Field(min_length=1)
    conclusion: str = Field(min_length=1)

    @field_validator("pairs", mode="before")
    @classmethod
    def _pairs_strict(cls, v):
        """严格字符串列表：字符串/对象/null/含非字符串元素均拒绝（无隐式转换）。"""
        if isinstance(v, str):
            raise ValueError("pairs 必须是字符串列表，收到字符串")
        if not isinstance(v, list):
            raise ValueError(f"pairs 必须是字符串列表，收到 {type(v).__name__}")
        for item in v:
            if not isinstance(item, str) or not item.strip():
                raise ValueError(f"pairs 元素必须是非空字符串，收到 {item!r}")
        if len(set(v)) != len(v):
            raise ValueError("pairs 含重复样本（同一 Pair 不能重复计入样本清单）")
        return v

    @field_validator("pair_manifest", mode="before")
    @classmethod
    def _manifest_strict(cls, v):
        """manifest 必须是列表（字符串/对象/null 拒绝）；条目结构由 PairManifestEntry 校验。"""
        if v is None:
            raise ValueError("pair_manifest 必填（R14 §5.3.1 逐 Pair 清单，缺省即不合格）")
        if isinstance(v, str):
            raise ValueError("pair_manifest 必须是逐 Pair 清单列表，收到字符串")
        if not isinstance(v, list):
            raise ValueError(f"pair_manifest 必须是列表，收到 {type(v).__name__}")
        return v

    @field_validator("pair_revision", "independent_units", mode="before")
    @classmethod
    def _strict_int(cls, v, info):
        """严格整数：布尔/浮点/字符串不隐式转换（与 min_n 同口径）。"""
        if isinstance(v, bool):
            raise ValueError(f"{info.field_name} 必须是严格整数，收到布尔值")
        if isinstance(v, float):
            raise ValueError(f"{info.field_name} 必须是严格整数，收到浮点 {v}")
        if isinstance(v, str):
            raise ValueError(f"{info.field_name} 必须是严格整数，收到字符串 {v!r}")
        return v

    @field_validator("protocol_ref")
    @classmethod
    def _protocol_ref_form(cls, v: str) -> str:
        v = v.strip()
        pid, _, rev = v.rpartition("@")
        if not pid or not rev.isdigit() or int(rev) < 1:
            raise ValueError(f"protocol_ref 必须形如 protocol_id@revision，收到 {v!r}")
        return v

    @model_validator(mode="after")
    def _check(self) -> "StatisticalArtifact":
        if self.schema_version != STATISTICAL_ARTIFACT_SCHEMA_VERSION:
            raise ValueError(f"schema_version 必须是 {STATISTICAL_ARTIFACT_SCHEMA_VERSION}，收到 {self.schema_version!r}")
        # manifest 与 pairs 样本集一致（逐条绑定同一组 Pair）
        manifest_ids = [e.pair_id for e in self.pair_manifest]
        if set(manifest_ids) != set(self.pairs):
            raise ValueError(
                f"pair_manifest 与 pairs 样本集不一致（manifest {
                    sorted(
                        set(manifest_ids))[
                        :3]} vs pairs {
                    sorted(
                        set(
                            self.pairs))[
                        :3]}，R14 §5.3.1）"
            )
        if len(set(manifest_ids)) != len(manifest_ids):
            raise ValueError("pair_manifest 含重复 Pair（同一 Pair 不能重复计入）")
        # 指标名与 metrics 键一致（防止 name 与 key 脱节）
        for k, m in self.metrics.items():
            if m.name != k:
                raise ValueError(f"metrics[{k!r}].name={m.name!r} 与键不一致（指标身份脱节，R14 §5.3.3）")
        return self
