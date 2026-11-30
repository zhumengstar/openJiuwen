"""数据模型定义"""
from __future__ import annotations
from enum import Enum
from typing import Optional
from datetime import datetime
from pydantic import BaseModel, Field


class NodeStatus(str, Enum):
    """问题链节点状态"""
    PENDING = 'pending'
    SEARCHING = 'searching'
    ANALYZING = 'analyzing'
    COMPLETED = 'completed'
    INCONCLUSIVE = 'inconclusive'  # 结论待完善
    ENDED = 'ended'                # 研究结束


class Source(BaseModel):
    """信息来源"""
    title: str
    url: str
    snippet: str = ''
    relevance_score: float = Field(default=0.0, ge=0.0, le=1.0)
    content_type: str = 'snippet'  # 'full'=正文已获取, 'snippet'=仅搜索摘要


class ChainNode(BaseModel):
    """问题链节点"""
    id: str
    question: str
    parent_id: Optional[str] = None
    depth: int = 0
    status: NodeStatus = NodeStatus.PENDING
    conclusion: str = ''
    sources: list[Source] = []
    knowledge_gap: bool = False  # 是否存在知识缺口
    gap_description: str = ''    # 知识缺口描述
    edge_label: str = ''         # 连线标签（分类关键词，如"技术发展"、"市场规模"）
    is_root: bool = False        # 是否为根节点（用户原始话题）
    is_end: bool = False         # 是否为结束节点（研究完成）
    gap_detected: bool = False   # 是否已被 gap_detect 检测过
    created_at: datetime = Field(default_factory=datetime.now)


class ResearchRequest(BaseModel):
    """研究请求"""
    topic: str
    max_depth: int = Field(default=3, ge=1, le=5)
    max_iterations: int = Field(default=10, ge=3, le=20)
    search_scope: str = Field(default='web', pattern=r'^(web|academic|news)$')


class ResearchEvent(BaseModel):
    """SSE 事件数据"""
    event_type: str  # node_update | progress | report | error
    data: dict


class ExtendRequest(BaseModel):
    """单节点深入探索请求"""
    task_id: str
    node_id: str
    question: str
    depth: int = 0
    parent_id: Optional[str] = None
    edge_label: str = ''


class ExportRequest(BaseModel):
    """报告导出请求"""
    format: str = Field(default='md', pattern=r'^(md|html|pdf|docx)$')
    report: dict