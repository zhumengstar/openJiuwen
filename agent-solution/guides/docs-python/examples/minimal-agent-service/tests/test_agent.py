from notes_agent.agent.text_stats import execute


def test_text_stats() -> None:
    assert execute("hello world\nnext") == {"chars": 16, "words": 3, "lines": 2}
    assert execute("") == {"chars": 0, "words": 0, "lines": 0}
