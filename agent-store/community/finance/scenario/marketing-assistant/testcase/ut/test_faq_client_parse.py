# pylint: disable=protected-access
from llm_rerank_util import FAQServiceClient, SupportItem


def test_support_item_to_dict():
    item = SupportItem(text="退保", label="1")
    assert item.to_dict() == {"text": "退保", "label": "1"}


def test_parse_response_normal():
    client = FAQServiceClient(base_url="https://test.invalid")
    data = {
        "code": 200,
        "data": [
            {
                "query": "退保",
                "results": [
                    {"label": "1", "score": 0.9, "related_faqs": ["faq1"]},
                    {"label": "2", "score": 0.3, "related_faqs": []},
                ],
            }
        ],
    }
    results = client._parse_response(data)
    assert len(results) == 1
    assert results[0].query == "退保"
    assert len(results[0].results) == 2
    assert results[0].results[0].label == "1"
    assert results[0].results[0].score == 0.9
    assert results[0].results[0].related_faqs == ["faq1"]


def test_parse_response_error_code_returns_empty():
    client = FAQServiceClient(base_url="https://test.invalid")
    assert client._parse_response({"code": 500, "message": "err"}) == []


def test_parse_response_empty_data():
    client = FAQServiceClient(base_url="https://test.invalid")
    assert client._parse_response({"code": 200, "data": []}) == []
