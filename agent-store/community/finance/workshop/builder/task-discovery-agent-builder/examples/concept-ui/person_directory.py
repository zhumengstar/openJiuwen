# -*- coding: utf-8 -*-
"""人物目录（FEAT-002 找人切片，演示 SPI 位）。

数据与代码分离：人物记录来自 `person_directory.json`（由示例科技组织关系表
转换生成：200 人 / 5 专业中心 / 15 部门 / 30 小组，虚构脱敏样例；数据更新 =
重转换该表，转换需 openpyxl，属开发期工具不随包分发）。
FEAT-002 正式找人 SPI 落地时，以真实检索实现替换本类（server.py 装配处
单点换装），接口语义保持 `search(question, entity) → {"persons": [...]}`。

检索口径（演示级关键词匹配）：
- 问句点名组织（部门/中心/小组名子串，最长匹配）→ 定位该组织；
- 角色词（负责人/分管/领导/总经理/主管/组长）→ 返回该组织负责人；
- 角色词（成员/组员/有哪些人/人员）→ 返回该组织成员；
- 问句直接点名人名 → 返回该人卡片；
- 零命中 → {"persons": []}（调用方显式说明，不虚构）。
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from pathlib import Path
from types import MappingProxyType

_DATA_FILE = Path(__file__).resolve().parent / "person_directory.json"


class MockPersonDirectory:
    """人物目录（演示 SPI 位）：数据面样例构建，关键词检索。"""

    def __init__(self, data_path: str | Path | None = None) -> None:
        path = Path(data_path) if data_path is not None else _DATA_FILE
        payload = json.loads(path.read_text(encoding="utf-8"))
        self.people = payload.get("人员", [])
        self.departments = payload.get("部门", [])
        self.groups = payload.get("小组", [])
        self.source_note = payload.get("说明", "")
        self._name_index = {p["姓名"]: p for p in self.people}
        # 组织名索引（最长优先）：部门名 > 中心名 > 小组名
        self._org_names: list[tuple[str, str, dict]] = []
        for dept in self.departments:
            self._org_names.append((dept["部门"], "dept", dept))
        seen_centers: set[str] = set()
        for dept in self.departments:
            if dept["中心"] not in seen_centers:
                seen_centers.add(dept["中心"])
                self._org_names.append((dept["中心"], "center", dept))
        for grp in self.groups:
            self._org_names.append((grp["小组"], "group", grp))
        self._org_names.sort(key=lambda pair: len(pair[0]), reverse=True)

    @property
    def people_by_name(self) -> Mapping[str, dict]:
        """Expose a read-only index for callers that need exact-name matching."""
        return MappingProxyType(self._name_index)

    def search(self, question: str, entity: str = "") -> dict:
        question = str(question)
        entity = (entity or "").strip()

        # 1) 直接点名姓名 → 该人卡片
        for name, person in self._name_index.items():
            if name and name in question:
                return {"persons": [self._card(person)],
                        "source_note": self.source_note}

        # 2) 问句点名组织（最长匹配），槽位实体兜底
        org, org_kind = None, ""
        for name, kind, dept_row in self._org_names:
            if name in question:
                org, org_kind = dept_row, kind
                break
        if org is None and entity:
            for name, kind, dept_row in self._org_names:
                if entity in name or name in entity:
                    org, org_kind = dept_row, kind
                    break

        cards: list[dict] = []
        if org is not None:
            leader_terms = ("负责人", "分管", "领导", "总经理", "主管", "组长")
            wants_leader = any(word in question for word in leader_terms)
            wants_group_leader = "组长" in question
            member_terms = ("成员", "组员", "有哪些人", "人员", "都有谁")
            wants_members = any(word in question for word in member_terms)
            if org_kind == "group":
                cards.extend(self._group_cards(org, question, wants_leader,
                                               wants_group_leader, wants_members))
            else:
                cards.extend(self._dept_cards(org, question, wants_leader,
                                              wants_members))

        if not cards and entity:
            # 槽位作为属性词（领域/部门）匹配人员记录
            for person in self.people:
                blob = " ".join([person.get("职务", ""), person.get("部门", ""),
                                 person.get("中心", ""), person.get("小组", "")])
                if entity in blob:
                    cards.append(self._card(person))

        return {"persons": cards, "source_note": self.source_note}

    def _group_cards(self, grp: dict, question: str, wants_leader: bool,
                     wants_group_leader: bool, wants_members: bool) -> list[dict]:
        cards: list[dict] = []
        leader = grp.get("组长", "").strip()
        if wants_group_leader or wants_leader:
            if leader:
                cards.append(self._card_by_name(leader, grp["小组"]))
        if wants_members or not cards:
            for name in self._split(grp.get("组员", "")):
                cards.append(self._card_by_name(name, grp["小组"]))
        return cards

    def _dept_cards(self, dept: dict, question: str, wants_leader: bool,
                    wants_members: bool) -> list[dict]:
        cards: list[dict] = []
        if wants_leader:
            center_leader = dept.get("中心分管领导", "").strip()
            dept_leader = dept.get("部门主要负责人", "").strip()
            if center_leader:
                cards.append(self._card_by_name(center_leader, dept["中心"]))
            if dept_leader:
                cards.append(self._card_by_name(dept_leader, dept["部门"]))
            for name in self._split(dept.get("部门其他负责人", "")):
                cards.append(self._card_by_name(name, dept["部门"]))
        if wants_members or not cards:
            for person in self.people:
                if person["部门"] == dept.get("部门"):
                    cards.append(self._card(person))
        return cards

    def _card_by_name(self, name: str, org_note: str) -> dict:
        person = self._name_index.get(name)
        if person is not None:
            return self._card(person)
        return {"人名": name, "职务": "", "部门": org_note, "小组": "—",
                "分管领导": "—", "来源": "示例科技组织关系表"}

    @staticmethod
    def _card(person: dict) -> dict:
        return {
            "人名": person["姓名"],
            "职务": person["职务"],
            "部门": person["部门"],
            "小组": person.get("小组") or "—",
            "分管领导": person.get("分管领导") or "—",
            "来源": "示例科技组织关系表",
        }

    @staticmethod
    def _split(text: str) -> list[str]:
        return [n.strip() for n in str(text).replace("、", ",").split(",") if n.strip()]
