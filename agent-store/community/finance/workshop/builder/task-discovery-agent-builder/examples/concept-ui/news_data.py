# -*- coding: utf-8 -*-
"""网讯样例数据与检索源（概念机演示用，脱敏）。

预留 SPI 位：本模块的 `MockNewsSource` 实现了「检索 → 资讯条目列表」的
最小接口语义（list_all / search / get）。FEAT-003 统一资讯平台 SPI 落地时，
以同一接口语义替换本实现（对接真实网讯检索 API），server.py 装配处单点换装。

脱敏约定（数据/代码分离，见 route_matrix 同款模式）：真实地名与银行名
不入仓库——行别用「某行/我行」，机构用「某分行」，人名为虚构样例名。
"""

from __future__ import annotations

# 全部为合成脱敏样例；日期对齐概念机冻结时钟（2026-09-01）与既有叙事，
# 部分条目与个人事务域条目互证（如启动会网讯 ↔ CAL-902 ↔ TODO-902）。
NEWS_ITEMS: list[dict] = [
    {
        "news_id": "NW-2026-001", "date": "2026-08-19", "column": "网点动态",
        "title": "某分行与客户X公司签署战略合作协议",
        "content": "8月19日，某分行与客户X公司签署战略合作协议，双方将围绕"
                   "数字化服务、数据协同等领域开展深度合作。分行相关负责人"
                   "表示，将以此次签约为契机组建专项服务团队。",
    },
    {
        "news_id": "NW-2026-002", "date": "2026-08-22", "column": "科技动态",
        "title": "智能找事专项启动会顺利召开",
        "content": "8月22日上午，智能找事专项启动会召开。AI应用部部长"
                   "员工015代表承建部门汇报了专项目标与分工安排，会议要求"
                   "工作组成员按时提交立项材料，确保专项按期推进。",
    },
    {
        "news_id": "NW-2026-003", "date": "2026-08-25", "column": "风险合规",
        "title": "全行安全测评工作部署会议召开",
        "content": "8月25日，全行安全测评工作部署会议召开，要求相关部门"
                   "对照测评清单逐项自查，安全测评报告须于9月20日前完成"
                   "报送。",
    },
    {
        "news_id": "NW-2026-004", "date": "2026-08-29", "column": "人才队伍",
        "title": "我行聘任大模型领域首席专家",
        "content": "为加快大模型能力体系建设，我行聘任员工014为大模型领域"
                   "首席专家（算法工程部），负责重点场景的技术路线把关"
                   "与团队培养。",
    },
    {
        "news_id": "NW-2026-005", "date": "2026-08-15", "column": "科技动态",
        "title": "智能办公助手试点上线 助力基层减负",
        "content": "智能办公助手在某分行试点上线，覆盖会议纪要整理、待办"
                   "提醒等高频场景，切实为基层减负赋能。",
    },
    {
        "news_id": "NW-2026-006", "date": "2026-08-10", "column": "员工风采",
        "title": "某分行组织客户回访专项活动",
        "content": "某分行近日组织客户回访专项活动，要求客户经理在回访后"
                   "及时补齐客户回访记录，确保服务闭环。",
    },
]

COLUMNS = ("科技动态", "网点动态", "风险合规", "人才队伍", "员工风采")


class MockNewsSource:
    """网讯检索源（预留 SPI 位）：「检索 → 资讯条目列表」最小接口语义。

    FEAT-003 统一资讯平台 SPI 落地时，以真实检索实现替换本类
    （server.py 装配处单点换装），接口语义保持 list_all/search/get。
    """

    def __init__(self, items: list[dict] | None = None) -> None:
        self._items = list(items if items is not None else NEWS_ITEMS)

    def list_all(self) -> list[dict]:
        """全部资讯，按发布日期倒序（新的在前）。"""
        return sorted(self._items, key=lambda item: item["date"], reverse=True)

    def search(self, keyword: str) -> list[dict]:
        """关键词检索：命中标题或正文即返回（命中词在返回前不过滤）。"""
        keyword = (keyword or "").strip()
        if not keyword:
            return self.list_all()
        hits = [item for item in self._items
                if keyword in item["title"] or keyword in item["content"]]
        return sorted(hits, key=lambda item: item["date"], reverse=True)

    def get(self, news_id: str) -> dict | None:
        for item in self._items:
            if item["news_id"] == news_id:
                return item
        return None
