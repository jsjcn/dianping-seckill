import threading
from pathlib import Path

import torch
from huggingface_hub import snapshot_download
from transformers import AutoModelForSequenceClassification, AutoTokenizer

from .engine import InputTooLong, ModelBusy

MODEL_ID = "BAAI/bge-reranker-base"
REVISION = "2cfc18c9415c912f9d8155881c133215df768a70"


class RerankingEngine:
    def __init__(self, device=None):
        import os
        path = Path(snapshot_download(MODEL_ID, revision=REVISION, local_files_only=True))
        self.device = device or os.getenv("RAG_DEVICE", "cuda" if torch.cuda.is_available() else "cpu")
        self.tokenizer = AutoTokenizer.from_pretrained(path, local_files_only=True, trust_remote_code=False)
        self.model = AutoModelForSequenceClassification.from_pretrained(
            path, local_files_only=True, trust_remote_code=False, use_safetensors=True,
        ).to(self.device).eval()
        self._gate = threading.BoundedSemaphore(1)
        self.rerank("需要预约吗？", ["提前一天预约。"])

    @property
    def identity(self):
        return {"model": MODEL_ID, "revision": REVISION, "score_type": "raw_logit_not_probability"}

    def rerank(self, query, documents):
        if not self._gate.acquire(timeout=2):
            raise ModelBusy("Reranker busy")
        try:
            query_length = len(self.tokenizer(query, add_special_tokens=False)["input_ids"])
            if query_length > 128:
                raise InputTooLong([0], [query_length])
            pairs = [(query, document) for document in documents]
            lengths = [len(value) for value in self.tokenizer(pairs, truncation=False)["input_ids"]]
            # Only the ranking excerpt may be shortened. The Java evidence result
            # expands to the complete authoritative parent document, including exceptions.
            encoded = self.tokenizer(pairs, padding=True, truncation="only_second", max_length=512,
                                     return_tensors="pt")
            encoded = {key: value.to(self.device) for key, value in encoded.items()}
            with torch.inference_mode():
                scores = self.model(**encoded).logits.reshape(-1).float()
            if scores.numel() != len(documents) or not torch.isfinite(scores).all().item():
                raise RuntimeError("Invalid reranker scores")
            return [{"index": i, "score": score, "truncated": lengths[i] > 512}
                    for i, score in enumerate(scores.cpu().tolist())]
        finally:
            self._gate.release()
