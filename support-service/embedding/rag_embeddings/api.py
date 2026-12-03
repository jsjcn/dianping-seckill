from __future__ import annotations

import hmac
import logging
import os
from contextlib import asynccontextmanager
from typing import Annotated, Literal

from fastapi import Depends, FastAPI, Header, HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .engine import EmbeddingEngine, InputTooLong, ModelBusy, MODEL_ID
from .reranker import RerankingEngine

logger = logging.getLogger("rag_embeddings")
MAX_BODY_BYTES = 1_048_576


class LimitedBodyMiddleware:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        # Bound the complete body, including chunked requests, before JSON parsing.
        pieces = []
        total = 0
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            body = message.get("body", b"")
            total += len(body)
            if total > MAX_BODY_BYTES:
                await send({"type": "http.response.start", "status": 413,
                            "headers": [(b"content-type", b"application/json")]})
                await send({"type": "http.response.body", "body": b'{"detail":"BODY_TOO_LARGE"}'})
                return
            pieces.append(body)
            if not message.get("more_body", False):
                break
        replayed = False

        async def replay():
            nonlocal replayed
            if not replayed:
                replayed = True
                return {"type": "http.request", "body": b"".join(pieces), "more_body": False}
            return await receive()

        await self.app(scope, replay, send)


class EmbedRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    model: Literal[MODEL_ID] = MODEL_ID
    input: list[Annotated[str, Field(min_length=1, max_length=16000)]] = Field(min_length=1, max_length=32)
    input_type: Literal["query", "document"]

    @field_validator("input")
    @classmethod
    def nonblank(cls, values):
        if any(not value.strip() for value in values):
            raise ValueError("Inputs must contain text")
        return values


class ChunkRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    text: str = Field(min_length=1, max_length=100000)
    token_limit: int = Field(default=400, ge=32, le=510)
    overlap: int = Field(default=64, ge=0, le=509)


class RerankRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    query: str = Field(min_length=1, max_length=4000)
    documents: list[Annotated[str, Field(min_length=1, max_length=16000)]] = Field(min_length=1, max_length=32)


def create_app(engine_factory=EmbeddingEngine, token: str | None = None, reranker_factory=RerankingEngine) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app):
        app.state.token = token or os.getenv("RAG_INTERNAL_TOKEN", "")
        if len(app.state.token) < 24:
            raise RuntimeError("RAG_INTERNAL_TOKEN must have at least 24 characters")
        # Startup fails if the real model cannot load; there is no fake-vector fallback.
        app.state.engine = engine_factory()
        app.state.reranker = reranker_factory()
        yield

    app = FastAPI(title="Dianping local embedding service", version="1.0.0", lifespan=lifespan,
                  docs_url=None, redoc_url=None, openapi_url=None)
    app.add_middleware(LimitedBodyMiddleware)

    def authenticate(x_internal_token: Annotated[str | None, Header()] = None):
        if not x_internal_token or not hmac.compare_digest(
            x_internal_token.encode("utf-8"), app.state.token.encode("utf-8")
        ):
            raise HTTPException(401, detail="UNAUTHORIZED")

    @app.get("/health/live")
    def live():
        return {"status": "UP"}

    @app.get("/health/ready", dependencies=[Depends(authenticate)])
    def ready():
        return {"status": "UP", **app.state.engine.identity, "device": app.state.engine.device,
                "reranker": app.state.reranker.identity}

    @app.post("/v1/embeddings", dependencies=[Depends(authenticate)])
    def embed(request: EmbedRequest):
        try:
            batch = app.state.engine.embed(request.input, request.input_type)
        except InputTooLong as exc:
            raise HTTPException(422, detail={"code": "INPUT_TOO_LONG", "indexes": exc.indexes,
                                            "token_counts": exc.counts, "limit": 512}) from None
        except ModelBusy:
            raise HTTPException(503, detail="MODEL_BUSY", headers={"Retry-After": "1"}) from None
        except Exception:
            # Do not log policy text, authorization tokens or raw provider errors.
            logger.error("Embedding inference failed")
            raise HTTPException(503, detail="MODEL_UNAVAILABLE") from None
        return {"object": "list", **app.state.engine.identity,
                "input_type": request.input_type,
                "data": [{"object": "embedding", "index": i, "embedding": vector}
                         for i, vector in enumerate(batch.vectors)],
                "usage": {"prompt_tokens": batch.token_count, "total_tokens": batch.token_count}}

    @app.post("/v1/chunks", dependencies=[Depends(authenticate)])
    def chunks(request: ChunkRequest):
        try:
            values = app.state.engine.chunks(request.text, request.token_limit, request.overlap)
        except ModelBusy:
            raise HTTPException(503, detail="MODEL_BUSY", headers={"Retry-After": "1"}) from None
        except ValueError:
            raise HTTPException(422, detail="INVALID_CHUNK_WINDOW") from None
        return {**app.state.engine.identity, "chunks": values}

    @app.post("/v1/rerank", dependencies=[Depends(authenticate)])
    def rerank(request: RerankRequest):
        try:
            values = app.state.reranker.rerank(request.query, request.documents)
        except InputTooLong:
            raise HTTPException(422, detail={"code": "QUERY_TOO_LONG", "limit": 128}) from None
        except ModelBusy:
            raise HTTPException(503, detail="MODEL_BUSY", headers={"Retry-After": "1"}) from None
        except Exception:
            logger.error("Reranking inference failed")
            raise HTTPException(503, detail="MODEL_UNAVAILABLE") from None
        return {**app.state.reranker.identity, "results": values}

    return app


app = create_app()
