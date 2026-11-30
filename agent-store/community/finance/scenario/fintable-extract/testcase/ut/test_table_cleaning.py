"""UT: 表格清洗逻辑测试"""

from table_extractor import _clean_table_data, _is_empty_row

# ---- 空行检测 ----


def test_all_empty_cells():
    assert _is_empty_row(["", "", ""]) is True
    assert _is_empty_row([None, None, None]) is True


def test_partial_empty():
    assert _is_empty_row(["营收", "", ""]) is False


def test_single_cell():
    assert _is_empty_row([""]) is True
    assert _is_empty_row(["x"]) is False


# ---- 表格清洗 ----


def test_normal_table():
    rows = [
        ["项目", "金额", "占比"],
        ["营业收入", "1000", "50%"],
        ["净利润", "200", "10%"],
    ]
    header, body = _clean_table_data(rows)
    assert header == ["项目", "金额", "占比"]
    assert len(body) == 2
    assert ["营业收入", "1000", "50%"] in body
    assert ["净利润", "200", "10%"] in body


def test_trailing_empty_rows():
    rows = [
        ["项目", "金额"],
        ["营收", "1000"],
        ["", ""],
        ["", ""],
    ]
    header, body = _clean_table_data(rows)
    assert header == ["项目", "金额"]
    assert len(body) == 1
    assert body == [["营收", "1000"]]


def test_leading_and_middle_empty_rows():
    rows = [
        ["", ""],
        ["项目", "金额"],
        ["营收", "1000"],
        ["", ""],
        ["净利", "200"],
        ["", ""],
    ]
    header, body = _clean_table_data(rows)
    assert header == ["项目", "金额"]
    assert len(body) == 2
    assert body == [["营收", "1000"], ["净利", "200"]]


def test_empty_table():
    header, body = _clean_table_data([])
    assert header == []
    assert body == []


def test_single_row_table():
    rows = [["项目", "金额"]]
    header, body = _clean_table_data(rows)
    assert header == ["项目", "金额"]
    assert body == []


def test_all_empty():
    rows = [["", ""], ["", ""], ["", ""]]
    header, body = _clean_table_data(rows)
    assert header == []
    assert body == []
