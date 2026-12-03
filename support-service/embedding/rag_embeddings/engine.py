from __future__ import annotations

import hashlib
import os
import threading
from dataclasses import dataclass
from pathlib import Path

import torch
import torch.nn.functional as functional
from huggingface_hub import snapshot_download
from transformers import AutoModel, AutoTokenizer


MODEL_ID = "BAAI/bge-small-zh-v1.5"
REVISION = "7999e1d3359715c523056ef9478215996d62a620"
QUERY_PREFIX = "为这个句子生成表示以用于检索相关文章："
MAX_TOKENS = 512
DIMENSIONS = 512
PIPELINE_VERSION = "bge-cls-l2-query-prefix-v1"


class InputTooLong(ValueError):
    def __init__(self, indexes: list[int], counts: list[int]):
        self.indexes = indexes
        self.counts = counts
        super().__init__("Input exceeds model token limit; split documents before embedding")


class ModelBusy(RuntimeError):
    pass


@dataclass(frozen=True)
class EmbeddingBatch:
    vectors: list[list[float]]
    token_count: int


class EmbeddingEngine:
    def __init__(self, device: str | None = None):
        # A pinned, local snapshot prevents downloads or executing repository code
        # inside a serving request. Fetch explicitly with the setup script first.
        self.snapshot = Path(snapshot_download(MODEL_ID, revision=REVISION, local_files_only=True))
        self.device = device or os.getenv("RAG_DEVICE", "cuda" if torch.cuda.is_available() else "cpu")
        if self.device not in {"cpu", "cuda"}:
            raise ValueError("RAG_DEVICE must be cpu or cuda")
        self.tokenizer = AutoTokenizer.from_pretrained(
            self.snapshot, local_files_only=True, trust_remote_code=False,
        )
        self.model = AutoModel.from_pretrained(
            self.snapshot, local_files_only=True, trust_remote_code=False, use_safetensors=True,
        ).to(self.device).eval()
        if self.model.config.hidden_size != DIMENSIONS:
            raise RuntimeError("Unexpected embedding dimensions")
        with (self.snapshot / "model.safetensors").open("rb") as weights:
            self.weights_sha256 = hashlib.file_digest(weights, "sha256").hexdigest()
        self._gate = threading.BoundedSemaphore(1)
        self.embed(["模型就绪检查"], "document")

    @property
    def identity(self) -> dict:
        return {
            "model": MODEL_ID, "revision": REVISION,
            "pipeline_version": PIPELINE_VERSION, "dimensions": DIMENSIONS,
            "max_tokens": MAX_TOKENS, "normalized": True,
            "weights_sha256": self.weights_sha256,
        }

    def embed(self, texts: list[str], input_type: str) -> EmbeddingBatch:
        if input_type not in {"query", "document"}:
            raise ValueError("Unknown input type")
        if not self._gate.acquire(timeout=2):
            raise ModelBusy("Embedding worker busy")
        try:
            inputs = [QUERY_PREFIX + text if input_type == "query" else text for text in texts]
            encoded = self.tokenizer(inputs, padding=True, truncation=False, return_tensors="pt")
            counts = encoded["attention_mask"].sum(dim=1).tolist()
            oversized = [i for i, count in enumerate(counts) if count > MAX_TOKENS]
            if oversized:
                raise InputTooLong(oversized, [counts[i] for i in oversized])
            encoded = {name: value.to(self.device) for name, value in encoded.items()}
            with torch.inference_mode():
                output = self.model(**encoded)
                vectors = functional.normalize(output.last_hidden_state[:, 0].float(), p=2, dim=1)
            if not torch.isfinite(vectors).all().item():
                raise RuntimeError("Model produced non-finite embeddings")
            return EmbeddingBatch(vectors.cpu().tolist(), sum(counts))
        finally:
            self._gate.release()

    def chunks(self, text: str, token_limit: int = 400, overlap: int = 64) -> list[dict]:
        """Preserve source character offsets; never replace the authoritative parent policy."""
        if not self._gate.acquire(timeout=2):
            raise ModelBusy("Embedding worker busy")
        try:
            return self._chunks(text, token_limit, overlap)
        finally:
            self._gate.release()

    def _chunks(self, text: str, token_limit: int, overlap: int) -> list[dict]:
        if not 32 <= token_limit <= MAX_TOKENS - 2 or not 0 <= overlap < token_limit:
            raise ValueError("Invalid chunk window")
        encoded = self.tokenizer(text, add_special_tokens=False, return_offsets_mapping=True,
                                 truncation=False)
        offsets = encoded["offset_mapping"]
        if not offsets:
            return []
        result = []
        token_start = 0
        while token_start < len(offsets):
            token_end = min(token_start + token_limit, len(offsets))
            char_start = 0 if token_start == 0 else offsets[token_start][0]
            char_end = len(text) if token_end == len(offsets) else offsets[token_end][0]
            chunk_text = text[char_start:char_end]
            # Re-tokenizing an offset slice can change WordPiece boundaries. Check
            # the actual model input rather than assuming the original token count.
            actual_count = len(self.tokenizer(chunk_text, add_special_tokens=True)["input_ids"])
            while actual_count > MAX_TOKENS and token_end > token_start + 1:
                token_end -= 1
                char_end = offsets[token_end][0]
                chunk_text = text[char_start:char_end]
                actual_count = len(self.tokenizer(chunk_text, add_special_tokens=True)["input_ids"])
            if actual_count > MAX_TOKENS:
                raise ValueError("Source span cannot fit model window")
            result.append({"index": len(result), "text": chunk_text,
                           "start_char": char_start, "end_char": char_end,
                           "token_count": actual_count})
            if token_end == len(offsets):
                break
            token_start = max(token_start + 1, token_end - overlap)
        return result
