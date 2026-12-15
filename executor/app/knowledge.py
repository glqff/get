"""
向量库：指标 / 数据表 / Skill / 记忆条目统一写入 Milvus 集合（默认 get_knowledge）。
字段：kind = memory | metric | table | skill；owner = user | llm | system；status = active | candidate。
记忆条目会切块，并在记忆库目录生成 _index/keywords.md 关键词索引（与 CloudAI 一致）。
"""
from __future__ import annotations

import json
import os
import re
import threading
from pathlib import Path

from . import config, embedding

_client = None
_lock = threading.RLock()
OUTPUT_FIELDS = ["kind", "store_id", "owner", "ref_id", "title", "path", "chunk_index", "text", "status", "meta"]


def client():
    global _client
    if _client is None:
        with _lock:
            if _client is None:
                from pymilvus import DataType, MilvusClient
                uri = config.MILVUS_URI
                if not re.match(r"^https?://", uri):
                    Path(uri).parent.mkdir(parents=True, exist_ok=True)
                c = MilvusClient(uri=uri, token=config.MILVUS_TOKEN) if config.MILVUS_TOKEN else MilvusClient(uri=uri)
                name = config.MILVUS_COLLECTION
                if not c.has_collection(name):
                    schema = MilvusClient.create_schema(auto_id=False, enable_dynamic_field=False)
                    schema.add_field("id", DataType.VARCHAR, is_primary=True, max_length=200)
                    schema.add_field("space_id", DataType.VARCHAR, max_length=64)
                    schema.add_field("kind", DataType.VARCHAR, max_length=16)
                    schema.add_field("store_id", DataType.VARCHAR, max_length=64)
                    schema.add_field("owner", DataType.VARCHAR, max_length=16)
                    schema.add_field("ref_id", DataType.VARCHAR, max_length=64)
                    schema.add_field("title", DataType.VARCHAR, max_length=1024)
                    schema.add_field("path", DataType.VARCHAR, max_length=2048)
                    schema.add_field("chunk_index", DataType.INT64)
                    schema.add_field("text", DataType.VARCHAR, max_length=16384)
                    schema.add_field("status", DataType.VARCHAR, max_length=16)
                    schema.add_field("meta", DataType.VARCHAR, max_length=32768)
                    schema.add_field("vector", DataType.FLOAT_VECTOR, dim=config.EMBEDDING_DIM)
                    idx = c.prepare_index_params()
                    idx.add_index(field_name="vector", index_type="AUTOINDEX", metric_type="COSINE")
                    c.create_collection(name, schema=schema, index_params=idx)
                try:
                    c.load_collection(name)
                except Exception:
                    pass
                _client = c
    return _client


def status() -> dict:
    try:
        c = client()
        stats = c.get_collection_stats(config.MILVUS_COLLECTION)
        return {"ok": True, "uri": config.MILVUS_URI, "collection": config.MILVUS_COLLECTION, "rows": stats.get("row_count"),
                "mode": "standalone" if re.match(r"^https?://", config.MILVUS_URI) else "lite"}
    except Exception as e:
        return {"ok": False, "uri": config.MILVUS_URI, "collection": config.MILVUS_COLLECTION, "error": str(e)[:300]}


def _esc(s) -> str:
    return str(s).replace("\\", "\\\\").replace('"', '\\"')


def _in(field: str, values: list) -> str:
    return f"{field} in [" + ",".join(f'"{_esc(v)}"' for v in values) + "]"


# ------------------------------------------------------------------ 切块 / 关键词

def chunk_text(text: str, title: str, size: int = 600, overlap: int = 80) -> list[str]:
    """按 Markdown 标题/段落切块，每块带上条目标题和最近的小标题作为上下文"""
    text = (text or "").replace("\r\n", "\n")
    blocks: list[tuple[str, str]] = []
    heading = ""
    for para in re.split(r"\n\s*\n", text):
        p = para.strip()
        if not p:
            continue
        m = re.match(r"^(#{1,6})\s+(.*)", p)
        if m and "\n" not in p:
            heading = m.group(2).strip()
        blocks.append((heading, p))
    chunks: list[str] = []
    cur, cur_head = "", ""
    for head, p in blocks:
        while len(p) > size:
            piece, p = p[:size], p[size - overlap:]
            chunks.append(_ctx(title, head, piece))
        if len(cur) + len(p) + 1 > size and cur:
            chunks.append(_ctx(title, cur_head, cur))
            cur = cur[-overlap:] if overlap else ""
        if not cur:
            cur_head = head
        cur = (cur + "\n" + p).strip()
    if cur.strip():
        chunks.append(_ctx(title, cur_head, cur))
    return chunks or ([_ctx(title, "", text[:size])] if text.strip() else [])


def _ctx(title: str, head: str, body: str) -> str:
    ctx = f"[{title}]" + (f" {head}" if head and head != title else "")
    return (ctx + "\n" + body)[:8000]


def strip_ctx(t: str) -> str:
    return t.split("\n", 1)[1] if t.startswith("[") and "\n" in t else t


def extract_keywords(text: str, top_k: int = 15) -> list[str]:
    def ok(w: str) -> bool:
        w = w.strip()
        return len(w) > 1 and re.search(r"[A-Za-z一-龥]", w) is not None
    try:
        import jieba.analyse
        return [w for w in jieba.analyse.extract_tags(text or "", topK=top_k * 2) if ok(w)][:top_k]
    except Exception:
        words = re.findall(r"[A-Za-z_][A-Za-z0-9_]{2,}|[一-龥]{2,6}", text or "")
        freq: dict[str, int] = {}
        for w in words:
            freq[w] = freq.get(w, 0) + 1
        return [w for w, _ in sorted(freq.items(), key=lambda x: -x[1])[:top_k]]


def update_keyword_index(store_dir: str, path: str, keywords: list[str] | None):
    """维护 <store_dir>/_index/keywords.json 并重新生成 keywords.md（文档→关键词 + 关键词→文档倒排）"""
    d = Path(store_dir) / "_index"
    d.mkdir(parents=True, exist_ok=True)
    jf = d / "keywords.json"
    data: dict[str, list[str]] = {}
    if jf.exists():
        try:
            data = json.loads(jf.read_text("utf-8"))
        except Exception:
            data = {}
    if keywords is None:
        data.pop(path, None)
    else:
        data[path] = keywords
    _atomic_write(jf, json.dumps(data, ensure_ascii=False, indent=1))
    inverted: dict[str, list[str]] = {}
    for p, kws in data.items():
        for k in kws:
            inverted.setdefault(k, []).append(p)
    lines = ["# 关键词索引", "", f"> 自动生成，共 {len(data)} 篇文档、{len(inverted)} 个关键词。新增或修改条目后自动更新。", "",
             "## 文档关键词", "", "| 文档 | 关键词 |", "|---|---|"]
    for p in sorted(data):
        lines.append(f"| `{p}` | {'、'.join(data[p])} |")
    lines += ["", "## 关键词倒排", "", "| 关键词 | 文档 |", "|---|---|"]
    for k in sorted(inverted, key=lambda x: (-len(inverted[x]), x)):
        lines.append(f"| {k} | {'<br>'.join('`' + p + '`' for p in sorted(inverted[k]))} |")
    _atomic_write(d / "keywords.md", "\n".join(lines) + "\n")


def _atomic_write(p: Path, text: str):
    tmp = p.with_suffix(p.suffix + f".{threading.get_ident()}.tmp")
    tmp.write_text(text, "utf-8")
    os.replace(tmp, p)


# ------------------------------------------------------------------ 索引 / 删除 / 检索

def index(space_id: str, kind: str, store_id: str, owner: str, ref_id: str, title: str, path: str, text: str,
          status_: str = "active", meta: dict | None = None, store_dir: str | None = None, old_path: str | None = None) -> dict:
    """写入一个对象（先删旧块再写新块）。记忆条目切块，其它类型整体作为一块。"""
    text = text or ""
    chunks = chunk_text(text, title) if kind == "memory" else ([text[:8000]] if text.strip() else [])
    keywords = extract_keywords(text) if kind == "memory" else []
    meta_s = json.dumps(meta or {}, ensure_ascii=False)
    if len(meta_s) > 30000:
        meta_s = json.dumps({k: v for k, v in (meta or {}).items() if k not in ("caliberSql", "caliber_sql")}, ensure_ascii=False)[:30000]
    vecs = embedding.embed(chunks) if chunks else []
    with _lock:
        c = client()
        c.delete(config.MILVUS_COLLECTION, filter=f'kind == "{_esc(kind)}" and store_id == "{_esc(store_id)}" and ref_id == "{_esc(ref_id)}"')
        if chunks:
            rows = [{"id": f"{kind}:{store_id[:40]}:{ref_id}:{i}", "space_id": space_id, "kind": kind, "store_id": store_id,
                     "owner": owner or "system", "ref_id": str(ref_id), "title": (title or "")[:1000], "path": (path or "")[:2000],
                     "chunk_index": i, "text": ch[:16000], "status": status_ or "active", "meta": meta_s, "vector": v}
                    for i, (ch, v) in enumerate(zip(chunks, vecs))]
            c.insert(config.MILVUS_COLLECTION, rows)
    if kind == "memory" and store_dir:
        try:
            if old_path and old_path != (path or title):
                update_keyword_index(store_dir, old_path, None)      # 换了库内路径：旧路径那一项去掉
            update_keyword_index(store_dir, path or title, keywords if (status_ in ("active", "candidate")) else None)
        except Exception:
            pass
    return {"chunks": len(chunks), "keywords": keywords}


def delete(kind: str, store_id: str | None = None, ref_id: str | None = None) -> dict:
    flt = f'kind == "{_esc(kind)}"'
    if store_id:
        flt += f' and store_id == "{_esc(store_id)}"'
    if ref_id:
        flt += f' and ref_id == "{_esc(ref_id)}"'
    with _lock:
        res = client().delete(config.MILVUS_COLLECTION, filter=flt)
    return {"deleted": (res or {}).get("delete_count", 0) if isinstance(res, dict) else 0}


def search_vec(space_id: str, vec: list[float], kinds: list[str] | None = None, store_ids: list[str] | None = None,
               statuses: list[str] | None = None, top_k: int = 8) -> list[dict]:
    flt = f'space_id == "{_esc(space_id)}"'
    if kinds:
        flt += " and " + _in("kind", kinds)
    if statuses:
        flt += " and " + _in("status", statuses)
    if store_ids:
        # 记忆库筛选只约束 memory 类型，指标/表/Skill 不受影响
        flt += f' and (kind != "memory" or {_in("store_id", store_ids)})'
    with _lock:
        res = client().search(config.MILVUS_COLLECTION, data=[vec], filter=flt, limit=max(1, min(int(top_k), 50)),
                              output_fields=OUTPUT_FIELDS, search_params={"metric_type": "COSINE"})
    out = []
    for hit in (res[0] if res else []):
        ent = hit.get("entity") or {}
        try:
            meta = json.loads(ent.get("meta") or "{}")
        except Exception:
            meta = {}
        out.append({"kind": ent.get("kind"), "store_id": ent.get("store_id"), "owner": ent.get("owner"), "ref_id": ent.get("ref_id"),
                    "title": ent.get("title"), "path": ent.get("path"), "chunk_index": ent.get("chunk_index"),
                    "text": strip_ctx(ent.get("text") or "") if ent.get("kind") == "memory" else (ent.get("text") or ""),
                    "status": ent.get("status"), "meta": meta, "score": round(float(hit.get("distance") or 0), 4)})
    return out


def search(space_id: str, query: str, kinds: list[str] | None = None, store_ids: list[str] | None = None,
           statuses: list[str] | None = None, top_k: int = 8) -> list[dict]:
    return search_vec(space_id, embedding.embed_query(query), kinds, store_ids, statuses, top_k)
