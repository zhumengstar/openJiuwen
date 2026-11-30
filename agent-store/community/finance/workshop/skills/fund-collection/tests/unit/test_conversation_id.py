from datetime import datetime

from runtime.conversation_id import new_conversation_id


def test_conversation_id_format():
    cid = new_conversation_id(datetime(2026, 7, 12, 4, 8, 30))
    assert cid.startswith("20260712040830")
    assert len(cid) == 28
    assert cid[14:].isdigit()
    assert len(cid[14:]) == 14


def test_conversation_id_unique():
    a = new_conversation_id()
    b = new_conversation_id()
    assert a != b
