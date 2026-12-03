import pytest
from fastapi.testclient import TestClient

from rag_embeddings.api import create_app
from rag_embeddings.engine import EmbeddingBatch, InputTooLong, ModelBusy

TOKEN = "test-internal-token-at-least-24-chars"
HEADERS = {"X-Internal-Token": TOKEN}


class ContractEngine:
    """Explicit test double; real-model tests are in test_model.py."""
    identity = {"model": "test-double", "revision": "test", "dimensions": 3}
    device = "test"

    def embed(self, texts, input_type):
        if texts == ["oversized"]:
            raise InputTooLong([0], [600])
        if texts == ["busy"]:
            raise ModelBusy()
        if texts == ["fail"]:
            raise RuntimeError("must-not-expose-internal-error")
        return EmbeddingBatch([[1.0, 0.0, 0.0] for _ in texts], len(texts))

    def chunks(self, text, token_limit, overlap):
        if overlap >= token_limit:
            raise ValueError()
        return [{"text": text, "start_char": 0, "end_char": len(text)}]


@pytest.fixture
def client():
    with TestClient(create_app(ContractEngine, TOKEN, reranker_factory=ContractReranker)) as client:
        yield client


class ContractReranker:
    identity = {"model": "test-reranker"}
    def rerank(self, query, documents):
        if query == "long":
            raise InputTooLong([0], [150])
        if query == "fail":
            raise RuntimeError("private-data")
        return [{"index": i, "score": 0.0, "truncated": False} for i in range(len(documents))]


def test_reranker_contract(client):
    response = client.post("/v1/rerank", headers=HEADERS, json={"query": "问题", "documents": ["文档"]})
    assert response.status_code == 200
    assert response.json()["results"][0]["index"] == 0
    for query, status in [("long", 422), ("fail", 503)]:
        response = client.post("/v1/rerank", headers=HEADERS, json={"query": query, "documents": ["文档"]})
        assert response.status_code == status
        assert "private-data" not in response.text


def test_auth_and_model_readiness(client):
    assert client.get("/health/live").status_code == 200
    assert client.get("/health/ready").status_code == 401
    assert client.get("/health/ready", headers=HEADERS).json()["revision"] == "test"
    assert client.post("/v1/embeddings", json={"input": ["x"], "input_type": "query"}).status_code == 401


def test_non_ascii_token_is_denied_not_internal_error(client):
    assert client.get("/health/ready", headers={b"X-Internal-Token": b"\xe9"}).status_code == 401


@pytest.mark.parametrize("payload", [
    {"input": [], "input_type": "query"},
    {"input": ["   "], "input_type": "query"},
    {"input": [1], "input_type": "query"},
    {"input": ["x"] * 33, "input_type": "query"},
    {"input": ["x"], "input_type": "other"},
    {"input": ["x"], "input_type": "query", "model": "other-model"},
    {"input": ["x"], "input_type": "query", "unknown_parameter": True},
])
def test_reject_invalid_inputs(client, payload):
    assert client.post("/v1/embeddings", headers=HEADERS, json=payload).status_code == 422


def test_no_silent_truncation(client):
    response = client.post("/v1/embeddings", headers=HEADERS,
                           json={"input": ["oversized"], "input_type": "document"})
    assert response.status_code == 422
    assert response.json()["detail"] == {"code": "INPUT_TOO_LONG", "indexes": [0],
                                          "token_counts": [600], "limit": 512}


def test_busy_and_failure_are_not_fake_vectors(client):
    for text in ["busy", "fail"]:
        response = client.post("/v1/embeddings", headers=HEADERS,
                               json={"input": [text], "input_type": "query"})
        assert response.status_code == 503
        assert "data" not in response.json()
        assert "must-not-expose" not in response.text


def test_batch_order_and_usage(client):
    result = client.post("/v1/embeddings", headers=HEADERS,
                         json={"input": ["甲", "乙"], "input_type": "document"}).json()
    assert [item["index"] for item in result["data"]] == [0, 1]
    assert result["usage"]["total_tokens"] == 2


def test_bounds_total_request_size(client):
    response = client.post("/v1/embeddings", headers=HEADERS,
                           content=b"x" * 1_048_577)
    assert response.status_code == 413


def test_invalid_chunk_window(client):
    assert client.post("/v1/chunks", headers=HEADERS,
                       json={"text": "说明", "token_limit": 32, "overlap": 32}).status_code == 422


def test_missing_credentials_prevent_startup():
    with pytest.raises(RuntimeError, match="RAG_INTERNAL_TOKEN"):
        with TestClient(create_app(ContractEngine, "short")):
            pass


def test_unloadable_model_prevents_readiness():
    def broken():
        raise RuntimeError("missing weights")
    with pytest.raises(RuntimeError, match="missing weights"):
        with TestClient(create_app(broken, TOKEN)):
            pass
