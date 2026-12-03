"""Fetch pinned official files with content verification, including behind HEAD-stripping proxies."""
import hashlib
from pathlib import Path

import requests
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry
from huggingface_hub.constants import HF_HUB_CACHE

MODEL = "BAAI/bge-reranker-base"
REVISION = "2cfc18c9415c912f9d8155881c133215df768a70"
FILES = {"README.md", "config.json", "model.safetensors", "tokenizer.json",
         "tokenizer_config.json", "special_tokens_map.json", "sentencepiece.bpe.model"}
SESSION = requests.Session()
SESSION.mount("https://", HTTPAdapter(max_retries=Retry(total=3, backoff_factor=0.5, allowed_methods=["GET"], status_forcelist=[429,502,503,504])))


def valid(path, metadata):
    if not path.is_file():
        return False
    if metadata.get("size") != path.stat().st_size:
        return False
    lfs = metadata.get("lfs")
    if lfs:
        with path.open("rb") as file:
            return hashlib.file_digest(file, "sha256").hexdigest() == lfs["sha256"]
    digest = hashlib.sha1(f"blob {path.stat().st_size}\0".encode())
    with path.open("rb") as file:
        while block := file.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest() == metadata["blobId"]


def main():
    response = SESSION.get(f"https://huggingface.co/api/models/{MODEL}/revision/{REVISION}",
                            params={"blobs": "true"}, timeout=30)
    response.raise_for_status()
    data = response.json()
    assert data["sha"] == REVISION
    destination = Path(HF_HUB_CACHE) / "models--BAAI--bge-reranker-base" / "snapshots" / REVISION
    destination.mkdir(parents=True, exist_ok=True)
    for metadata in data["siblings"]:
        name = metadata["rfilename"]
        if name not in FILES:
            continue
        target = destination / name
        if valid(target, metadata):
            print(f"Verified cached {name}", flush=True)
            continue
        temporary = target.with_suffix(target.suffix + ".partial")
        with SESSION.get(f"https://huggingface.co/{MODEL}/resolve/{REVISION}/{name}",
                          stream=True, timeout=(15, 60)) as download:
            download.raise_for_status()
            with temporary.open("wb") as file:
                for block in download.iter_content(64 * 1024):
                    file.write(block)
        if not valid(temporary, metadata):
            raise RuntimeError(f"Checksum mismatch: {name}")
        temporary.replace(target)
        print(f"Verified download {name} ({target.stat().st_size} bytes)", flush=True)
    if not all((destination / name).is_file() for name in FILES):
        raise RuntimeError("Incomplete official model snapshot")
    print(f"Ready: {MODEL}@{REVISION}", flush=True)


if __name__ == "__main__":
    main()
