"""UT: 树构建与深度过滤测试"""

from app import _build_tree, _filter_tree_depth, _has_page_numbers

# ---- 章节树构建 ----


def test_build_flat_list():
    sections = [
        {"title": "第一节", "section_id": "s1", "start_page": 1, "end_page": 5, "level": 0},
        {"title": "第二节", "section_id": "s2", "start_page": 6, "end_page": 10, "level": 0},
    ]
    tree = _build_tree(sections)
    assert len(tree) == 2
    assert tree[0]["title"] == "第一节"
    assert tree[1]["title"] == "第二节"


def test_build_hierarchy():
    sections = [
        {"title": "第一节", "section_id": "s1", "start_page": 1, "end_page": 10, "level": 0},
        {"title": "一、概述", "section_id": "s2", "start_page": 1, "end_page": 5, "level": 1},
        {"title": "二、详情", "section_id": "s3", "start_page": 6, "end_page": 10, "level": 1},
    ]
    tree = _build_tree(sections)
    assert len(tree) == 1
    assert tree[0]["title"] == "第一节"
    assert len(tree[0]["nodes"]) == 2
    assert tree[0]["nodes"][0]["title"] == "一、概述"
    assert tree[0]["nodes"][1]["title"] == "二、详情"


def test_build_empty_sections():
    tree = _build_tree([])
    assert tree == []


def test_build_single_section():
    sections = [{"title": "第一节", "section_id": "s1", "start_page": 1, "end_page": 1, "level": 0}]
    tree = _build_tree(sections)
    assert len(tree) == 1


# ---- 深度过滤 ----


def test_depth_filtering():
    nodes = [
        {
            "title": "A",
            "node_id": "1",
            "start_page": 1,
            "end_page": 10,
            "level": 0,
            "nodes": [
                {
                    "title": "A1",
                    "node_id": "2",
                    "start_page": 2,
                    "end_page": 5,
                    "level": 1,
                    "nodes": [
                        {"title": "A1a", "node_id": "3", "start_page": 3, "end_page": 3, "level": 2, "nodes": []}
                    ],
                },
            ],
        }
    ]
    r1 = _filter_tree_depth(nodes, 1)
    assert len(r1) == 1
    assert r1[0]["title"] == "A"
    assert r1[0]["nodes"] == []

    r2 = _filter_tree_depth(nodes, 2)
    assert len(r2) == 1
    assert r2[0]["nodes"][0]["title"] == "A1"
    assert r2[0]["nodes"][0]["nodes"] == []


def test_physical_index_mapping():
    nodes = [{"title": "X", "node_id": "1", "physical_index": 5, "nodes": []}]
    r = _filter_tree_depth(nodes, 3)
    assert r[0]["start_page"] == 5
    assert r[0]["end_page"] == 5


# ---- 页码检测 ----


def test_no_pages():
    assert _has_page_numbers([{"title": "x", "node_id": "1", "nodes": []}]) is False


def test_has_start_page():
    assert _has_page_numbers([{"title": "x", "node_id": "1", "start_page": 3, "nodes": []}]) is True


def test_has_physical_index():
    assert _has_page_numbers([{"title": "x", "node_id": "1", "physical_index": 5, "nodes": []}]) is True


def test_child_has_page():
    node = {"title": "x", "node_id": "1", "nodes": [{"title": "y", "node_id": "2", "physical_index": 10, "nodes": []}]}
    assert _has_page_numbers([node]) is True
