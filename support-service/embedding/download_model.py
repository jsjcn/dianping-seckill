"""Explicit setup step; the serving process itself never downloads model code/weights."""
from huggingface_hub import snapshot_download

from rag_embeddings.engine import MODEL_ID, REVISION

if __name__ == "__main__":
    snapshot = snapshot_download(
        repo_id=MODEL_ID, revision=REVISION,
        allow_patterns=["*.json", "*.txt", "*.safetensors", "README.md", "LICENSE*"],
    )
    print(f"Ready: {MODEL_ID}@{REVISION}")
    print(snapshot)
