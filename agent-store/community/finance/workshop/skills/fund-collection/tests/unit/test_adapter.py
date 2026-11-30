from runtime.adapter import MockAdapter, VersatileMockAdapter


def test_mock_adapter_transfer():
    adapter = MockAdapter()
    before = adapter.query_wealth_balance("U10001", "conv-1")["balance"]
    cards, _ = adapter.fetch_all_cards_with_balances("U10001", "conv-1")
    card3 = next(c for c in cards if c.card_id == "card3")
    result = adapter.transfer_to_wealth("U10001", "conv-1", card3.full_card_no, 5000)
    assert result["success"]
    assert result["wealthBalance"] == before + 5000


def test_versatile_mock_adapter_records_calls():
    adapter = VersatileMockAdapter(trace=None)
    adapter.query_wealth_balance("U10001", "2026071204083000119841920551")
    records = adapter.get_call_records()
    assert len(records) >= 2
    assert records[0].command == "GET_MYCARD_NO"
    assert records[1].command == "GET_ACCOUNT_BALANCE"
    assert "__YOUR_VERSATILE_HOST__:__YOUR_PORT__" in records[0].versatile_url
    assert records[0].raw_response.get("queryStatus") == "1"
    assert records[1].raw_response.get("bankCardBalanceList")
