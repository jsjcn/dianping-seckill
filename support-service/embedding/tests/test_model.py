import math

import pytest

from rag_embeddings.engine import EmbeddingEngine, InputTooLong, MAX_TOKENS


@pytest.fixture(scope="module")
def engine():
    # Real cached weights, not a mock. Missing weights/dependencies must fail.
    return EmbeddingEngine()


def dot(left, right):
    return sum(a * b for a, b in zip(left, right, strict=True))


def test_real_vectors_and_chinese_paraphrase(engine):
    passages = ["使用团购券须提前一天电话预约，到店后出示券码核销。",
                "用户可以在个人资料页面修改昵称和头像。",
                "停车场位于商场地下二层，消费可兑换停车时长。"]
    documents = engine.embed(passages, "document").vectors
    query = engine.embed(["买了套餐，去吃之前要先订位吗？"], "query").vectors[0]
    for vector in documents + [query]:
        assert len(vector) == 512
        assert all(math.isfinite(x) for x in vector)
        assert math.sqrt(dot(vector, vector)) == pytest.approx(1, abs=1e-5)
    assert max(range(len(documents)), key=lambda i: dot(query, documents[i])) == 0


def test_real_long_text_is_rejected(engine):
    with pytest.raises(InputTooLong):
        engine.embed(["本券只限周一至周五使用。" * 100], "document")


def test_chunks_preserve_all_source_characters_and_fit_model(engine):
    text = "  周一至周五可使用。\n" * 70 + "\n例外：法定节假日不可使用。  "
    chunks = engine.chunks(text, token_limit=100, overlap=20)
    covered = [False] * len(text)
    for chunk in chunks:
        assert chunk["text"] == text[chunk["start_char"]:chunk["end_char"]]
        assert chunk["token_count"] <= MAX_TOKENS
        for position in range(chunk["start_char"], chunk["end_char"]):
            covered[position] = True
        assert len(engine.embed([chunk["text"]], "document").vectors[0]) == 512
    assert all(covered)
    assert "法定节假日不可使用" in chunks[-1]["text"]


def test_query_instruction_counts_toward_window(engine):
    text = "中" * 500
    assert len(engine.embed([text], "document").vectors) == 1
    with pytest.raises(InputTooLong):
        engine.embed([text], "query")
