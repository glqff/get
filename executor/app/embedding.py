"""
向量化（可插拔）：
- bge   ：本地 BGE（BAAI/bge-small-zh-v1.5，512 维），fastembed + ONNX Runtime，不需要 PyTorch；
- openai：任意 OpenAI 兼容的 /embeddings 接口（GET_EMBEDDING_BASE_URL / GET_EMBEDDING_API_KEY / GET_EMBEDDING_MODEL）；
- hash  ：字符 n-gram 哈希向量，只用于没有模型时的离线联调，语义效果有限。
"""
from __future__ import annotations

import hashlib
import math
import threading

from . import config

QUERY_INSTRUCTION = "为这个句子生成表示以用于检索相关文章："

_model = None
_lock = threading.Lock()
_load_error: str | None = None


def info() -> dict:
    return {"provider": config.EMBEDDING_PROVIDER, "model": config.EMBEDDING_MODEL, "dim": config.EMBEDDING_DIM,
            "loaded": _model is not None or config.EMBEDDING_PROVIDER != "bge", "error": _load_error}


def _bge():
    global _model, _load_error
    if _model is None:
        with _lock:
            if _model is None:
                try:
                    from fastembed import TextEmbedding
                    config.MODEL_DIR.mkdir(parents=True, exist_ok=True)
                    _model = TextEmbedding(model_name=config.EMBEDDING_MODEL, cache_dir=str(config.MODEL_DIR))
                    _load_error = None
                except Exception as e:
                    _load_error = f"{type(e).__name__}: {e}"
                    raise RuntimeError(f"加载向量模型 {config.EMBEDDING_MODEL} 失败：{e}") from e
    return _model


def _normalize(v: list[float]) -> list[float]:
    n = math.sqrt(sum(x * x for x in v)) or 1.0
    return [x / n for x in v]


def _hash_embed(text: str) -> list[float]:
    dim = config.EMBEDDING_DIM
    v = [0.0] * dim
    t = (text or "").lower()
    grams = [t[i:i + n] for n in (1, 2, 3) for i in range(max(0, len(t) - n + 1))]
    for g in grams:
        h = int.from_bytes(hashlib.blake2b(g.encode("utf-8"), digest_size=8).digest(), "big")
        v[h % dim] += 1.0 if (h >> 63) & 1 else -1.0
    return _normalize(v)


def _openai_embed(texts: list[str]) -> list[list[float]]:
    import httpx
    base = config.EMBEDDING_BASE_URL.rstrip("/")
    r = httpx.post(base + "/embeddings", json={"model": config.EMBEDDING_MODEL, "input": texts},
                   headers={"Authorization": f"Bearer {config.EMBEDDING_API_KEY}"}, timeout=60)
    if r.status_code >= 400:
        raise RuntimeError(f"embedding 接口返回 {r.status_code}: {r.text[:300]}")
    data = sorted(r.json().get("data") or [], key=lambda d: d.get("index", 0))
    return [_normalize(d["embedding"]) for d in data]


def embed(texts: list[str], is_query: bool = False) -> list[list[float]]:
    """返回归一化后的向量（余弦相似度 = 内积）"""
    if not texts:
        return []
    provider = config.EMBEDDING_PROVIDER
    if provider == "hash":
        return [_hash_embed(t) for t in texts]
    if provider == "openai":
        out: list[list[float]] = []
        for i in range(0, len(texts), 32):
            out += _openai_embed(texts[i:i + 32])
        return out
    model = _bge()
    if is_query:
        texts = [QUERY_INSTRUCTION + t for t in texts]
    with _lock:
        vecs = list(model.embed(texts, batch_size=32))
    return [_normalize([float(x) for x in v]) for v in vecs]


def embed_query(text: str) -> list[float]:
    return embed([text], is_query=True)[0]
