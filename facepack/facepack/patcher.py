"""Differential .facepatch generator, transactional applier, and static OTA manifest manager."""

import base64
import gzip
import io
import json
import os
import shutil
import sqlite3
import tempfile
from typing import Any, Dict, Optional

import numpy as np

from .schema import load_pack, sha256_file

MAX_PATCH_DECOMPRESSED_BYTES = 128 * 1024 * 1024
IMMUTABLE_META_KEYS = {"pack_id", "model_id", "embedding_dim"}


def _read_patch_json(patch_path: str, max_bytes: int = MAX_PATCH_DECOMPRESSED_BYTES) -> Dict[str, Any]:
    with open(patch_path, "rb") as f:
        header = f.read(2)
        f.seek(0)
        if header == b"\x1f\x8b":
            buf = io.BytesIO()
            total = 0
            with gzip.GzipFile(fileobj=f, mode="rb") as gz:
                while True:
                    chunk = gz.read(65536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > max_bytes:
                        raise ValueError(f"Decompressed patch exceeds limit ({max_bytes} bytes)")
                    buf.write(chunk)
            raw = buf.getvalue()
        else:
            raw = f.read(max_bytes + 1)
            if len(raw) > max_bytes:
                raise ValueError(f"Patch file exceeds limit ({max_bytes} bytes)")
    return json.loads(raw.decode("utf-8"))


def generate_diff_patch(old_pack: str, new_pack: str, out_path: str, compress: bool = True) -> Dict[str, Any]:
    old_meta, old_ents, old_embs = load_pack(old_pack)
    new_meta, new_ents, new_embs = load_pack(new_pack)

    if old_meta.get("pack_id") != new_meta.get("pack_id"):
        raise ValueError(f"Cannot diff different pack_ids: {old_meta.get('pack_id')} vs {new_meta.get('pack_id')}")
    if old_meta.get("model_id") != new_meta.get("model_id"):
        raise ValueError(f"Cannot diff different model_ids: {old_meta.get('model_id')} vs {new_meta.get('model_id')}")

    from_rev = int(old_meta.get("revision", "0"))
    to_rev = int(new_meta.get("revision", "0"))
    if to_rev <= from_rev:
        raise ValueError(f"to_revision ({to_rev}) must be greater than from_revision ({from_rev})")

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
    parent = os.path.dirname(os.path.abspath(out_path)) or "."
    os.makedirs(parent, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".facepatch_", suffix=".tmp", dir=parent)
    os.close(fd)
    try:
        if compress:
            with gzip.open(tmp_path, "wb") as gz:
                gz.write(raw_bytes)
        else:
            with open(tmp_path, "wb") as f:
                f.write(raw_bytes)
        os.replace(tmp_path, out_path)
    finally:
        if os.path.isfile(tmp_path):
            os.unlink(tmp_path)

    return patch


def apply_patch(pack_path: str, patch_path: str, expected_sha256: Optional[str] = None) -> Dict[str, Any]:
    if expected_sha256 and sha256_file(patch_path).lower() != expected_sha256.lower():
        raise ValueError("Patch SHA-256 checksum mismatch")

    patch = _read_patch_json(patch_path)
    if patch.get("format") != "facepatch/1":
        raise ValueError(f"Unsupported patch format: {patch.get('format')}")

    to_rev = int(patch["to_revision"])
    from_rev = int(patch["from_revision"])
    if to_rev <= from_rev:
        raise ValueError(f"Invalid patch revision transition: {from_rev} -> {to_rev}")

    parent = os.path.dirname(os.path.abspath(pack_path)) or "."
    fd, staged_pack = tempfile.mkstemp(prefix=".apply_pack_", suffix=".tmp", dir=parent)
    os.close(fd)
    shutil.copy2(pack_path, staged_pack)

    conn = sqlite3.connect(staged_pack)
    try:
        conn.execute("PRAGMA foreign_keys=ON")
        meta = dict(conn.execute("SELECT key, value FROM pack_meta").fetchall())
        if meta.get("pack_id") != patch["pack_id"]:
            raise ValueError(f"pack_id mismatch: {meta.get('pack_id')} vs {patch['pack_id']}")
        if meta.get("model_id") != patch["model_id"]:
            raise ValueError(f"model_id mismatch: {meta.get('model_id')} vs {patch['model_id']}")
        cur_rev = int(meta.get("revision", "0"))
        if cur_rev != from_rev:
            raise ValueError(f"revision mismatch: local rev={cur_rev}, patch expects {from_rev}")

        expected_dim = int(meta.get("embedding_dim", "512"))
        expected_vec_bytes = expected_dim * 4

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
                if len(vec) != expected_vec_bytes:
                    raise ValueError(f"Embedding {emb.get('embedding_id')} has {len(vec)} bytes, expected {expected_vec_bytes}")
                arr = np.frombuffer(vec, dtype="<f4")
                if not np.all(np.isfinite(arr)) or float(np.linalg.norm(arr)) <= 1e-6:
                    raise ValueError(f"Embedding {emb.get('embedding_id')} contains non-finite or zero-norm values")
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
                if k in IMMUTABLE_META_KEYS:
                    continue
                conn.execute(
                    "INSERT INTO pack_meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (k, str(v)),
                )
            conn.execute(
                "INSERT INTO pack_meta (key, value) VALUES ('revision', ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (str(to_rev),),
            )
        conn.execute("VACUUM")
        conn.close()
        conn = None
        os.replace(staged_pack, pack_path)
        return patch
    finally:
        if conn is not None:
            conn.close()
        if os.path.isfile(staged_pack):
            os.unlink(staged_pack)


def update_ota_manifest(manifest_path: str, full_pack_path: str, patch_path: Optional[str] = None) -> Dict[str, Any]:
    meta, ents, embs = load_pack(full_pack_path)
    pack_id = meta.get("pack_id")
    latest_rev = int(meta.get("revision", "1"))

    existing: Dict[str, Any] = {}
    if os.path.isfile(manifest_path):
        with open(manifest_path, "r", encoding="utf-8") as f:
            existing = json.load(f)

    # Reset stale patches if pack_id changed; drop any patches beyond latest_revision
    if existing.get("pack_id") == pack_id:
        patches = [p for p in existing.get("patches", []) if int(p.get("to_revision", 0)) <= latest_rev]
    else:
        patches = []

    if patch_path and os.path.isfile(patch_path):
        pobj = _read_patch_json(patch_path)
        entry = {
            "from_revision": int(pobj["from_revision"]),
            "to_revision": int(pobj["to_revision"]),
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

    patches.sort(key=lambda p: (int(p["from_revision"]), int(p["to_revision"])))
    patches = patches[-30:]

    out = {
        "format": "facepack-manifest/1",
        "pack_id": pack_id,
        "pack_name": meta.get("pack_name"),
        "model_id": meta.get("model_id"),
        "embedding_dim": int(meta.get("embedding_dim", "512")),
        "latest_revision": latest_rev,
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
    parent = os.path.dirname(os.path.abspath(manifest_path)) or "."
    os.makedirs(parent, exist_ok=True)
    fd, tmp_mf = tempfile.mkstemp(prefix=".manifest_", suffix=".tmp", dir=parent)
    os.close(fd)
    try:
        with open(tmp_mf, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
        os.replace(tmp_mf, manifest_path)
    finally:
        if os.path.isfile(tmp_mf):
            os.unlink(tmp_mf)
    return out
