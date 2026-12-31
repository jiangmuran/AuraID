"""SQLite schema, hashing helpers, and universal SchemaDef inference."""

import hashlib
import os
import sqlite3
from typing import Any, Dict, List, Optional, Tuple

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS pack_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS entities (
    entity_id TEXT PRIMARY KEY,
    display_name TEXT NOT NULL,
    subtitle TEXT,
    status_text TEXT,
    fields_json TEXT NOT NULL,
    avatar_webp BLOB,
    content_hash TEXT NOT NULL,
    updated_at TEXT
);

CREATE TABLE IF NOT EXISTS embeddings (
    embedding_id TEXT PRIMARY KEY,
    entity_id TEXT NOT NULL,
    vector BLOB NOT NULL,
    quality REAL NOT NULL,
    source_hash TEXT NOT NULL,
    created_at TEXT,
    FOREIGN KEY (entity_id) REFERENCES entities(entity_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_embeddings_entity ON embeddings(entity_id);
"""

RESERVED_PHOTO_KEYS = {
    "photo", "photo_file", "photo_files", "photos", "image", "images", "avatar", "attached_file"
}


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def clean_str(val: Any) -> Optional[str]:
    if val is None:
        return None
    s = str(val).strip()
    if not s or s.lower() == "null":
        return None
    return s


def init_pack_db(path: str) -> sqlite3.Connection:
    if os.path.exists(path):
        os.unlink(path)
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    conn = sqlite3.connect(path)
    conn.execute("PRAGMA journal_mode=DELETE")
    conn.execute("PRAGMA foreign_keys=ON")
    conn.executescript(SCHEMA_SQL)
    return conn


def load_pack(path: str) -> Tuple[Dict[str, str], Dict[str, Dict[str, Any]], Dict[str, Dict[str, Any]]]:
    conn = sqlite3.connect(path)
    try:
        meta = dict(conn.execute("SELECT key, value FROM pack_meta").fetchall())
        entities: Dict[str, Dict[str, Any]] = {}
        for row in conn.execute(
            "SELECT entity_id, display_name, subtitle, status_text, fields_json, avatar_webp, content_hash, updated_at FROM entities"
        ):
            entities[row[0]] = {
                "entity_id": row[0],
                "display_name": row[1],
                "subtitle": row[2],
                "status_text": row[3],
                "fields_json": row[4],
                "avatar_webp": row[5],
                "content_hash": row[6],
                "updated_at": row[7],
            }
        embeddings: Dict[str, Dict[str, Any]] = {}
        for row in conn.execute(
            "SELECT embedding_id, entity_id, vector, quality, source_hash, created_at FROM embeddings"
        ):
            embeddings[row[0]] = {
                "embedding_id": row[0],
                "entity_id": row[1],
                "vector": row[2],
                "quality": float(row[3]),
                "source_hash": row[4],
                "created_at": row[5],
            }
        return meta, entities, embeddings
    finally:
        conn.close()


def compute_entity_hash(
    display_name: str,
    subtitle: Optional[str],
    status_text: Optional[str],
    fields_json: str,
    avatar_webp: Optional[bytes],
) -> str:
    h = hashlib.sha256()
    h.update(display_name.encode("utf-8"))
    h.update(b"\x00")
    h.update((subtitle or "").encode("utf-8"))
    h.update(b"\x00")
    h.update((status_text or "").encode("utf-8"))
    h.update(b"\x00")
    h.update(fields_json.encode("utf-8"))
    h.update(b"\x00")
    if avatar_webp:
        h.update(avatar_webp)
    return h.hexdigest()


def infer_schema_def(sample_keys: List[str], primary_key: str = "name") -> Dict[str, Any]:
    """Automatically generate a clean universal UI schema_def from any dataset's columns."""
    visible_keys = [k for k in sample_keys if k not in RESERVED_PHOTO_KEYS]
    summary = [{"key": k, "label": k.replace("_", " ").title()} for k in visible_keys[:8]]
    all_fields = [{"key": k, "label": k.replace("_", " ").title()} for k in visible_keys]
    return {
        "primary_label": primary_key if primary_key in visible_keys else (visible_keys[0] if visible_keys else "name"),
        "secondary_label": visible_keys[1] if len(visible_keys) > 1 else None,
        "highlight_fields": summary[:3],
        "summary_fields": summary,
        "sections": [
            {
                "title": "档案信息",
                "fields": all_fields,
            }
        ],
    }
