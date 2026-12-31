"""Differential .facepatch generator, transactional applier, and static OTA manifest manager."""

import base64
import gzip
import json
import os
import sqlite3
from typing import Any, Dict, Optional

from .schema import load_pack, sha256_file


def generate_diff_patch(old_pack: str, new_pack: str, out_path: str, compress: bool = True) -> Dict[str, Any]:
    old_meta, old_ents, old_embs = load_pack(old_pack)
    new_meta, new_ents, new_embs = load_pack(new_pack)

    from_rev = int(old_meta.get("revision", "0"))
    to_rev = int(new_meta.get("revision", "0"))

    upsert_entities = []
    for eid, ent in new_ents.items():
        prev = old_ents.get(eid)
        if prev is None or prev["content_hash"] != ent["content_hash"]:
            upsert_entities.append(
                {
                    "entity_id": ent["entity_id"],
                    "display_name": ent["display_name"],
                    "subtitle": ent["subtitle"],
                    "status_text": ent["status_text"],
                    "fields_json": ent["fields_json"],
                    "avatar_webp_b64": base64.b64encode(ent["avatar_webp"]).decode("ascii") if ent["avatar_webp"] else None,
                    "content_hash": ent["content_hash"],
                    "updated_at": ent["updated_at"],
                }
            )

    delete_entity_ids = sorted(set(old_ents.keys()) - set(new_ents.keys()))
    delete_entity_set = set(delete_entity_ids)

    upsert_embeddings = []
    for emb_id, emb in new_embs.items():
        prev = old_embs.get(emb_id)
        if prev is None or prev["source_hash"] != emb["source_hash"] or prev["vector"] != emb["vector"]:
            upsert_embeddings.append(
                {
                    "embedding_id": emb["embedding_id"],
                    "entity_id": emb["entity_id"],
                    "vector_f32_b64": base64.b64encode(emb["vector"]).decode("ascii"),
                    "quality": float(emb["quality"]),
                    "source_hash": emb["source_hash"],
                    "created_at": emb["created_at"],
                }
            )

    delete_embedding_ids = sorted(
        emb_id
        for emb_id, emb in old_embs.items()
        if emb_id not in new_embs and emb["entity_id"] not in delete_entity_set
    )

    patch = {
        "format": "facepatch/1",
        "pack_id": new_meta.get("pack_id", ""),
        "model_id": new_meta.get("model_id", ""),
        "from_revision": from_rev,
        "to_revision": to_rev,
        "built_at": new_meta.get("built_at", ""),
        "meta_updates": new_meta,
        "upsert_entities": upsert_entities,
        "delete_entity_ids": delete_entity_ids,
        "upsert_embeddings": upsert_embeddings,
        "delete_embedding_ids": delete_embedding_ids,
    }

    raw_bytes = json.dumps(patch, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    parent = os.path.dirname(os.path.abspath(out_path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    if compress:
        with gzip.open(out_path, "wb") as gz:
            gz.write(raw_bytes)
    else:
        with open(out_path, "wb") as f:
            f.write(raw_bytes)

    return patch


def apply_patch(pack_path: str, patch_path: str) -> Dict[str, Any]:
    with open(patch_path, "rb") as f:
        data = f.read()
    if data[:2] == b"\x1f\x8b":
        data = gzip.decompress(data)
    patch = json.loads(data.decode("utf-8"))
    if patch.get("format") != "facepatch/1":
        raise ValueError(f"Unsupported patch format: {patch.get('format')}")

    conn = sqlite3.connect(pack_path)
    try:
        conn.execute("PRAGMA foreign_keys=ON")
        meta = dict(conn.execute("SELECT key, value FROM pack_meta").fetchall())
        if meta.get("pack_id") != patch["pack_id"]:
            raise ValueError(f"pack_id mismatch: {meta.get('pack_id')} vs {patch['pack_id']}")
        if meta.get("model_id") != patch["model_id"]:
            raise ValueError(f"model_id mismatch: {meta.get('model_id')} vs {patch['model_id']}")
        cur_rev = int(meta.get("revision", "0"))
        if cur_rev != int(patch["from_revision"]):
            raise ValueError(f"revision mismatch: local rev={cur_rev}, patch expects {patch['from_revision']}")

        with conn:
            for eid in patch.get("delete_entity_ids", []):
                conn.execute("DELETE FROM entities WHERE entity_id = ?", (eid,))
            for emb_id in patch.get("delete_embedding_ids", []):
                conn.execute("DELETE FROM embeddings WHERE embedding_id = ?", (emb_id,))
            for ent in patch.get("upsert_entities", []):
                av = base64.b64decode(ent["avatar_webp_b64"]) if ent.get("avatar_webp_b64") else None
                conn.execute(
                    """INSERT INTO entities
                       (entity_id, display_name, subtitle, status_text, fields_json, avatar_webp, content_hash, updated_at)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                       ON CONFLICT(entity_id) DO UPDATE SET
                         display_name=excluded.display_name,
                         subtitle=excluded.subtitle,
                         status_text=excluded.status_text,
                         fields_json=excluded.fields_json,
                         avatar_webp=excluded.avatar_webp,
                         content_hash=excluded.content_hash,
                         updated_at=excluded.updated_at""",
                    (
                        ent["entity_id"],
                        ent["display_name"],
                        ent.get("subtitle"),
                        ent.get("status_text"),
                        ent["fields_json"],
                        av,
                        ent["content_hash"],
                        ent.get("updated_at"),
                    ),
                )
            for emb in patch.get("upsert_embeddings", []):
                vec = base64.b64decode(emb["vector_f32_b64"])
                conn.execute(
                    """INSERT INTO embeddings
                       (embedding_id, entity_id, vector, quality, source_hash, created_at)
                       VALUES (?, ?, ?, ?, ?, ?)
                       ON CONFLICT(embedding_id) DO UPDATE SET
                         entity_id=excluded.entity_id,
                         vector=excluded.vector,
                         quality=excluded.quality,
                         source_hash=excluded.source_hash,
                         created_at=excluded.created_at""",
                    (
                        emb["embedding_id"],
                        emb["entity_id"],
                        vec,
                        float(emb["quality"]),
                        emb["source_hash"],
                        emb.get("created_at"),
                    ),
                )
            for k, v in patch.get("meta_updates", {}).items():
                conn.execute(
                    "INSERT INTO pack_meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (k, str(v)),
                )
        conn.execute("VACUUM")
        return patch
    finally:
        conn.close()


def update_ota_manifest(manifest_path: str, full_pack_path: str, patch_path: Optional[str] = None) -> Dict[str, Any]:
    meta, ents, embs = load_pack(full_pack_path)
    existing: Dict[str, Any] = {}
    if os.path.isfile(manifest_path):
        with open(manifest_path, "r", encoding="utf-8") as f:
            existing = json.load(f)

    patches = list(existing.get("patches", []))
    if patch_path and os.path.isfile(patch_path):
        with open(patch_path, "rb") as pf:
            raw = pf.read()
        pobj = json.loads((gzip.decompress(raw) if raw[:2] == b"\x1f\x8b" else raw).decode("utf-8"))
        entry = {
            "from_revision": pobj["from_revision"],
            "to_revision": pobj["to_revision"],
            "file": os.path.basename(patch_path),
            "sha256": sha256_file(patch_path),
            "size_bytes": os.path.getsize(patch_path),
        }
        patches = [
            p
            for p in patches
            if not (p["from_revision"] == entry["from_revision"] and p["to_revision"] == entry["to_revision"])
        ]
        patches.append(entry)
        patches = patches[-30:]

    out = {
        "format": "facepack-manifest/1",
        "pack_id": meta.get("pack_id"),
        "pack_name": meta.get("pack_name"),
        "model_id": meta.get("model_id"),
        "embedding_dim": int(meta.get("embedding_dim", "512")),
        "latest_revision": int(meta.get("revision", "1")),
        "updated_at": meta.get("built_at"),
        "entity_count": len(ents),
        "embedding_count": len(embs),
        "full_pack": {
            "file": os.path.basename(full_pack_path),
            "sha256": sha256_file(full_pack_path),
            "size_bytes": os.path.getsize(full_pack_path),
        },
        "patches": patches,
    }
    parent = os.path.dirname(os.path.abspath(manifest_path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    return out
