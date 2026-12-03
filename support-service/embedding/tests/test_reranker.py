import pytest

from rag_embeddings.engine import InputTooLong
from rag_embeddings.reranker import RerankingEngine


@pytest.fixture(scope="module")
def engine():
    return RerankingEngine()


def test_real_reranker_prefers_booking_policy(engine):
    scores = engine.rerank("去吃之前要先订位吗？", ["请提前一天电话预约。", "在个人页面修改头像。", "地下二层有停车场。"])
    assert max(scores, key=lambda item: item["score"])["index"] == 0
    assert all(not item["truncated"] for item in scores)


def test_query_conditions_not_silently_truncated(engine):
    with pytest.raises(InputTooLong):
        engine.rerank("工作日需要预约，周末不可使用。" * 100, ["说明"])


def test_ranking_excerpt_truncation_is_explicit(engine):
    result = engine.rerank("是否需要预约", ["请提前预约。" * 300])
    assert result[0]["truncated"]
